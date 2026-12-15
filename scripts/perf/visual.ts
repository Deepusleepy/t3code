// oxlint-disable effecttsgo/node-builtin-import -- reads screenrecord files and runs ffmpeg on the host.
/**
 * Visual completeness from an Android `screenrecord` MP4. screenrecord stores every frame's
 * presentation time in a Winscope metadata track (AOSP screenrecord.cpp, writeWinscopeMetadata),
 * so frames carry the device's own clock and line up with logcat's START line.
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";

const THUMB_W = 192;
const THUMB_H = 422;
const STATUS_BAR_ROWS = Math.round(THUMB_H * 0.05);
const PIXEL_DELTA = 20;
export const SAME_SCREEN = 0.004;
const SETTLED_TAIL_MS = 800;

interface FrameClock {
  readonly realtimeUs: ReadonlyArray<number>;
  readonly version: number;
}

/** Winscope metadata v2: magic, u32 version, i64 realtime-minus-elapsed ns, u32 count, i64 elapsed ns per frame. */
export function frameClock(mp4: Buffer): FrameClock {
  const magic = mp4.indexOf("#VV1NSC0PET1ME2#");
  if (magic < 0) throw new Error("no Winscope frame-time metadata in the recording");
  const at = magic + 16;
  const version = mp4.readUInt32LE(at);
  const realtimeMinusElapsedNs = mp4.readBigInt64LE(at + 4);
  const count = mp4.readUInt32LE(at + 12);
  const realtimeUs = Array.from({ length: count }, (_, index) =>
    Number((mp4.readBigInt64LE(at + 16 + index * 8) + realtimeMinusElapsedNs) / 1000n),
  );
  return { realtimeUs, version };
}

function decodeGray(path: string): Buffer[] {
  const result = NodeChildProcess.spawnSync(
    "ffmpeg",
    [
      "-v",
      "error",
      "-i",
      path,
      "-fps_mode",
      "passthrough",
      "-vf",
      `scale=${THUMB_W}:${THUMB_H}:flags=area,format=gray`,
      "-f",
      "rawvideo",
      "-",
    ],
    { maxBuffer: 1024 * 1024 * 1024 },
  );
  if (result.status !== 0) throw new Error(`ffmpeg: ${result.stderr?.toString()}`);
  const size = THUMB_W * THUMB_H;
  const out: Buffer[] = [];
  for (let at = 0; at + size <= result.stdout.length; at += size)
    out.push(result.stdout.subarray(at, at + size));
  return out;
}

/** Fraction of content pixels (status bar excluded) that differ by more than PIXEL_DELTA. */
export function screenDiff(a: Buffer, b: Buffer): number {
  let changed = 0;
  let sampled = 0;
  for (let row = STATUS_BAR_ROWS; row < THUMB_H; row++) {
    const base = row * THUMB_W;
    for (let x = 0; x < THUMB_W; x++) {
      sampled++;
      if (Math.abs(a[base + x]! - b[base + x]!) > PIXEL_DELTA) changed++;
    }
  }
  return changed / sampled;
}

export interface VisualResult {
  readonly settled: boolean;
  /** START to the first frame after which the screen never changes again. */
  readonly visualCompleteMs: number | null;
  /** START to the first frame that already equals the final screen. */
  readonly firstMatchMs: number | null;
  /** START to the first frame that differs from the screen before START. */
  readonly firstChangeMs: number | null;
  readonly frames: number;
  readonly clockVersion: number;
  readonly finalFrame: Buffer;
  readonly compareFinal: (reference: Buffer) => number;
  readonly timeline: ReadonlyArray<readonly [number, number]>;
}

export function analyzeRecording(
  path: string,
  startUs: number,
  windowMs: number,
  frameRealtimeUs?: ReadonlyArray<number>,
): VisualResult {
  const clock = frameRealtimeUs
    ? { realtimeUs: frameRealtimeUs, version: 0 }
    : frameClock(NodeFS.readFileSync(path));
  const decoded = decodeGray(path);
  const count = Math.min(decoded.length, clock.realtimeUs.length);
  if (count < 2) throw new Error(`only ${count} frames decoded`);
  if (
    decoded.length !== clock.realtimeUs.length &&
    Math.abs(decoded.length - clock.realtimeUs.length) > 1
  )
    throw new Error(`${decoded.length} decoded frames but ${clock.realtimeUs.length} timestamps`);
  const frames = decoded.slice(0, count);
  const times = clock.realtimeUs.slice(0, count).map((us) => (us - startUs) / 1000);
  const final = frames[count - 1]!;
  const diffs = frames.map((frame) => screenDiff(frame, final));
  const before = times.findLastIndex((t) => t < 0);
  const preStart = before >= 0 ? frames[before]! : frames[0]!;
  const firstChange = frames.findIndex(
    (frame, index) => times[index]! >= 0 && screenDiff(frame, preStart) > SAME_SCREEN,
  );
  const firstMatch = frames.findIndex(
    (_, index) => times[index]! >= 0 && diffs[index]! <= SAME_SCREEN,
  );
  let stable = count - 1;
  while (stable > 0 && diffs[stable - 1]! <= SAME_SCREEN && times[stable - 1]! >= 0) stable--;
  const visualCompleteMs = times[stable]! >= 0 ? times[stable]! : 0;
  const settled = visualCompleteMs <= windowMs - SETTLED_TAIL_MS - 800;
  return {
    settled,
    visualCompleteMs: Math.round(visualCompleteMs),
    firstMatchMs: firstMatch >= 0 ? Math.round(times[firstMatch]!) : null,
    firstChangeMs: firstChange >= 0 ? Math.round(times[firstChange]!) : null,
    frames: count,
    clockVersion: clock.version,
    finalFrame: final,
    compareFinal: (reference) => screenDiff(final, reference),
    timeline: times.map((t, index) => [Math.round(t), Number(diffs[index]!.toFixed(4))] as const),
  };
}
