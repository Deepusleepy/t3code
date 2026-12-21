// oxlint-disable effecttsgo/node-builtin-import -- host-side APK inspection and Android Dex Metadata (.dm) packaging for speed-profile installs.
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";
import * as NodeZlib from "node:zlib";

export interface DexEntry {
  readonly name: string;
  readonly bytes: number;
}

export interface ApkProfileInfo {
  readonly apkBytes: number;
  readonly dexFiles: ReadonlyArray<DexEntry>;
  readonly startupDexBytes: number;
  readonly totalDexBytes: number;
  readonly hasBaselineProfile: boolean;
  readonly baselineProfBytes: number;
  readonly baselineProfmBytes: number;
}

interface ZipEntryRecord {
  readonly name: string;
  readonly method: number;
  readonly compSize: number;
  readonly uncompSize: number;
  readonly localHeaderOffset: number;
}

function readZipEntries(buf: Buffer): ZipEntryRecord[] {
  let eocd = -1;
  const minPos = Math.max(0, buf.length - 65557);
  for (let pos = buf.length - 22; pos >= minPos; pos--) {
    if (buf.readUInt32LE(pos) === 0x06054b50) {
      eocd = pos;
      break;
    }
  }
  if (eocd < 0) throw new Error("not a valid zip/APK (missing EOCD)");
  const count = buf.readUInt16LE(eocd + 10);
  let off = buf.readUInt32LE(eocd + 16);
  const out: ZipEntryRecord[] = [];
  for (let i = 0; i < count; i++) {
    if (buf.readUInt32LE(off) !== 0x02014b50) throw new Error("corrupt zip central directory");
    const method = buf.readUInt16LE(off + 10);
    const compSize = buf.readUInt32LE(off + 20);
    const uncompSize = buf.readUInt32LE(off + 24);
    const nameLen = buf.readUInt16LE(off + 28);
    const extraLen = buf.readUInt16LE(off + 30);
    const commentLen = buf.readUInt16LE(off + 32);
    const localHeaderOffset = buf.readUInt32LE(off + 42);
    const name = buf.subarray(off + 46, off + 46 + nameLen).toString("utf8");
    out.push({ name, method, compSize, uncompSize, localHeaderOffset });
    off += 46 + nameLen + extraLen + commentLen;
  }
  return out;
}

function extractZipEntry(buf: Buffer, entry: ZipEntryRecord): Buffer {
  const lh = entry.localHeaderOffset;
  if (buf.readUInt32LE(lh) !== 0x04034b50)
    throw new Error(`corrupt local header for ${entry.name}`);
  const nameLen = buf.readUInt16LE(lh + 26);
  const extraLen = buf.readUInt16LE(lh + 28);
  const dataStart = lh + 30 + nameLen + extraLen;
  const slice = buf.subarray(dataStart, dataStart + entry.compSize);
  if (entry.method === 0) return Buffer.from(slice);
  if (entry.method === 8) return NodeZlib.inflateRawSync(slice);
  throw new Error(`unsupported zip compression method ${entry.method} for ${entry.name}`);
}

const CRC_TABLE = (() => {
  const table = new Uint32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = (c & 1) !== 0 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c >>> 0;
  }
  return table;
})();

function crc32(data: Buffer): number {
  let c = 0xffffffff;
  for (let i = 0; i < data.length; i++) c = CRC_TABLE[(c ^ data[i]!) & 0xff]! ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

export function buildStoredZip(
  files: ReadonlyArray<{ readonly name: string; readonly data: Buffer }>,
): Buffer {
  const localParts: Buffer[] = [];
  const centralParts: Buffer[] = [];
  let offset = 0;
  for (const file of files) {
    const nameBuf = Buffer.from(file.name, "utf8");
    const crc = crc32(file.data);
    const size = file.data.length;
    const local = Buffer.alloc(30 + nameBuf.length);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0, 6);
    local.writeUInt16LE(0, 8);
    local.writeUInt16LE(0, 10);
    local.writeUInt16LE(0, 12);
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(size, 18);
    local.writeUInt32LE(size, 22);
    local.writeUInt16LE(nameBuf.length, 26);
    local.writeUInt16LE(0, 28);
    nameBuf.copy(local, 30);
    localParts.push(local, file.data);

    const central = Buffer.alloc(46 + nameBuf.length);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(0, 8);
    central.writeUInt16LE(0, 10);
    central.writeUInt16LE(0, 12);
    central.writeUInt16LE(0, 14);
    central.writeUInt32LE(crc, 16);
    central.writeUInt32LE(size, 20);
    central.writeUInt32LE(size, 24);
    central.writeUInt16LE(nameBuf.length, 28);
    central.writeUInt16LE(0, 30);
    central.writeUInt16LE(0, 32);
    central.writeUInt16LE(0, 34);
    central.writeUInt16LE(0, 36);
    central.writeUInt32LE(0, 38);
    central.writeUInt32LE(offset, 42);
    nameBuf.copy(central, 46);
    centralParts.push(central);

    offset += local.length + size;
  }
  const centralDir = Buffer.concat(centralParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(files.length, 8);
  eocd.writeUInt16LE(files.length, 10);
  eocd.writeUInt32LE(centralDir.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);
  return Buffer.concat([...localParts, centralDir, eocd]);
}

export function inspectApkProfile(apkPath: string): ApkProfileInfo {
  const buf = NodeFS.readFileSync(apkPath);
  const entries = readZipEntries(buf);
  const dexFiles = entries
    .filter((entry) => /^classes\d*\.dex$/.test(entry.name))
    .sort((a, b) => {
      const na = a.name === "classes.dex" ? 1 : Number(a.name.slice(7, -4));
      const nb = b.name === "classes.dex" ? 1 : Number(b.name.slice(7, -4));
      return na - nb;
    })
    .map((entry) => ({ name: entry.name, bytes: entry.uncompSize }));
  const prof = entries.find((entry) => entry.name === "assets/dexopt/baseline.prof");
  const profm = entries.find((entry) => entry.name === "assets/dexopt/baseline.profm");
  return {
    apkBytes: buf.length,
    dexFiles,
    startupDexBytes: dexFiles[0]?.bytes ?? 0,
    totalDexBytes: dexFiles.reduce((sum, dex) => sum + dex.bytes, 0),
    hasBaselineProfile: prof !== undefined && prof.uncompSize > 0,
    baselineProfBytes: prof?.uncompSize ?? 0,
    baselineProfmBytes: profm?.uncompSize ?? 0,
  };
}

/**
 * Packages the APK's embedded baseline profile into an Android Dex Metadata (.dm) archive whose
 * basename matches `apkPath`, ready for `adb install-multiple -r -g <apk> <dm>`. Returns null
 * when the APK carries no embedded baseline profile.
 */
export function buildDexMetadataForApk(apkPath: string, outDir: string): string | null {
  const buf = NodeFS.readFileSync(apkPath);
  const entries = readZipEntries(buf);
  const prof = entries.find((entry) => entry.name === "assets/dexopt/baseline.prof");
  if (!prof || prof.uncompSize === 0) return null;
  const profm = entries.find((entry) => entry.name === "assets/dexopt/baseline.profm");
  const files: Array<{ name: string; data: Buffer }> = [
    { name: "primary.prof", data: extractZipEntry(buf, prof) },
  ];
  if (profm && profm.uncompSize > 0) {
    files.push({ name: "primary.profm", data: extractZipEntry(buf, profm) });
  }
  NodeFS.mkdirSync(outDir, { recursive: true });
  const dmName = `${NodePath.basename(apkPath, ".apk")}.dm`;
  const dmPath = NodePath.join(outDir, dmName);
  NodeFS.writeFileSync(dmPath, buildStoredZip(files));
  return dmPath;
}
