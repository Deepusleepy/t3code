// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-date, effecttsgo/global-random, effecttsgo/global-timers -- host-side capture driver: adb, a TCP tunnel and files, no Effect runtime.
/**
 * Screen capture through scrcpy-server for phones whose `screenrecord` cannot write anywhere
 * (OnePlus Android 16 confines it to an SELinux domain with no writable path). The server runs
 * as the shell user, and each frame header carries MediaCodec's presentationTimeUs, which is the
 * device's CLOCK_MONOTONIC. Timestamps are converted to realtime so they line up with logcat.
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodeNet from "node:net";

const REMOTE_JAR = "/data/local/tmp/perf-scrcpy-server.jar";
const PACKET_FLAG_SESSION = 1n << 63n;
const PACKET_FLAG_CONFIG = 1n << 62n;
const PTS_MASK = (1n << 61n) - 1n;

export interface ScrcpyOptions {
  readonly serial: string;
  readonly serverJar: string;
  readonly version: string;
  readonly maxSize: number;
  readonly bitRate: number;
  readonly port: number;
}

export interface ScrcpyRecording {
  readonly h264Path: string;
  readonly realtimeUs: ReadonlyArray<number>;
}

const adbArgs = (serial: string, args: ReadonlyArray<string>) => [
  ...(serial ? ["-s", serial] : []),
  ...args,
];

function adbSync(serial: string, args: ReadonlyArray<string>) {
  const result = NodeChildProcess.spawnSync("adb", adbArgs(serial, args), { encoding: "utf8" });
  if (result.status !== 0)
    throw new Error(`adb ${args.join(" ")} failed: ${result.stderr}${result.stdout}`);
  return result.stdout;
}

export function pushServer(options: ScrcpyOptions) {
  adbSync(options.serial, ["push", options.serverJar, REMOTE_JAR]);
}

/** realtime minus monotonic on the device, in microseconds, read from one log entry in both clocks. */
export function realtimeMinusMonotonicUs(serial: string): number {
  const tag = `perfclk${process.pid}${Date.now() % 100000}`;
  adbSync(serial, ["shell", "log", "-t", tag, "mark"]);
  const read = (format: string) => {
    const line = adbSync(serial, ["logcat", "-d", "-v", format, "-v", "usec", "-s", `${tag}:I`])
      .split("\n")
      .find((text) => text.includes(tag));
    const match = line && /^\s*(\d+)\.(\d+)/.exec(line);
    if (!match) throw new Error(`no ${format} clock mark in logcat`);
    return Number(match[1]) * 1e6 + Number(match[2]!.padEnd(6, "0").slice(0, 6));
  };
  return read("epoch") - read("monotonic");
}

export class ScrcpyRecorder {
  private readonly server: NodeChildProcess.ChildProcess;
  private readonly socket: NodeNet.Socket;
  private readonly out: NodeFS.WriteStream;
  private readonly monotonicUs: number[] = [];
  private pending = Buffer.alloc(0);
  private stage: "dummy" | "codec" | "header" | "body" = "dummy";
  private bodyLeft = 0;
  private bodyIsFrame = false;
  private firstFrame: () => void = () => {};
  readonly firstFrameSeen: Promise<void>;
  private readonly closed: Promise<void>;

  private readonly options: ScrcpyOptions;
  private readonly h264Path: string;

  private constructor(
    options: ScrcpyOptions,
    h264Path: string,
    server: NodeChildProcess.ChildProcess,
    socket: NodeNet.Socket,
  ) {
    this.options = options;
    this.h264Path = h264Path;
    this.server = server;
    this.socket = socket;
    this.out = NodeFS.createWriteStream(h264Path);
    this.firstFrameSeen = new Promise((resolve) => (this.firstFrame = resolve));
    this.closed = new Promise((resolve) => socket.on("close", () => resolve()));
    socket.on("data", (chunk: Buffer) => this.consume(chunk));
    socket.on("error", () => {});
  }

  static async start(options: ScrcpyOptions, h264Path: string): Promise<ScrcpyRecorder> {
    const scid = (0x10000000 + Math.floor(Math.random() * 0x6fffffff)).toString(16);
    const socketName = `scrcpy_${scid}`;
    adbSync(options.serial, ["forward", `tcp:${options.port}`, `localabstract:${socketName}`]);
    const server = NodeChildProcess.spawn(
      "adb",
      adbArgs(options.serial, [
        "shell",
        `CLASSPATH=${REMOTE_JAR}`,
        "app_process",
        "/",
        "com.genymobile.scrcpy.Server",
        options.version,
        `scid=${scid}`,
        "log_level=warn",
        "tunnel_forward=true",
        "audio=false",
        "control=false",
        "cleanup=false",
        "power_on=false",
        "video_codec=h264",
        `max_size=${options.maxSize}`,
        `video_bit_rate=${options.bitRate}`,
        "send_device_meta=false",
        "send_dummy_byte=true",
        "send_stream_meta=true",
        "send_frame_meta=true",
      ]),
      { stdio: ["ignore", "ignore", "pipe"] },
    );
    let serverLog = "";
    server.stderr!.on("data", (chunk: Buffer) => (serverLog += chunk.toString()));
    const deadline = Date.now() + 10_000;
    while (Date.now() < deadline) {
      const socket = await new Promise<NodeNet.Socket | null>((resolve) => {
        const candidate = NodeNet.connect(options.port, "127.0.0.1");
        const fail = () => {
          candidate.destroy();
          resolve(null);
        };
        candidate.once("error", fail);
        candidate.once("close", fail);
        candidate.once("data", (chunk: Buffer) => {
          candidate.removeListener("close", fail);
          candidate.pause();
          candidate.unshift(chunk);
          resolve(candidate);
        });
      });
      if (socket) {
        const recorder = new ScrcpyRecorder(options, h264Path, server, socket);
        socket.resume();
        return recorder;
      }
      if (server.exitCode !== null) break;
      await new Promise((resolve) => setTimeout(resolve, 100));
    }
    server.kill();
    adbSync(options.serial, ["forward", "--remove", `tcp:${options.port}`]);
    throw new Error(`scrcpy-server did not start: ${serverLog.trim()}`);
  }

  private consume(chunk: Buffer) {
    this.pending = Buffer.concat([this.pending, chunk]);
    for (;;) {
      if (this.stage === "dummy") {
        if (this.pending.length < 1) return;
        this.pending = this.pending.subarray(1);
        this.stage = "codec";
      } else if (this.stage === "codec") {
        if (this.pending.length < 4) return;
        this.pending = this.pending.subarray(4);
        this.stage = "header";
      } else if (this.stage === "header") {
        if (this.pending.length < 12) return;
        const ptsAndFlags = this.pending.readBigUInt64BE(0);
        const size = this.pending.readUInt32BE(8);
        this.pending = this.pending.subarray(12);
        if ((ptsAndFlags & PACKET_FLAG_SESSION) !== 0n) continue;
        this.bodyIsFrame = (ptsAndFlags & PACKET_FLAG_CONFIG) === 0n;
        if (this.bodyIsFrame) {
          this.monotonicUs.push(Number(ptsAndFlags & PTS_MASK));
          if (this.monotonicUs.length === 1) this.firstFrame();
        }
        this.bodyLeft = size;
        this.stage = "body";
      } else {
        if (this.pending.length === 0) return;
        const take = Math.min(this.bodyLeft, this.pending.length);
        this.out.write(this.pending.subarray(0, take));
        this.pending = this.pending.subarray(take);
        this.bodyLeft -= take;
        if (this.bodyLeft === 0) this.stage = "header";
      }
    }
  }

  async stop(): Promise<ScrcpyRecording> {
    this.socket.destroy();
    await this.closed;
    this.server.kill();
    try {
      adbSync(this.options.serial, ["forward", "--remove", `tcp:${this.options.port}`]);
    } catch {}
    await new Promise<void>((resolve) => this.out.end(resolve));
    const offset = realtimeMinusMonotonicUs(this.options.serial);
    return { h264Path: this.h264Path, realtimeUs: this.monotonicUs.map((us) => us + offset) };
  }

  /** Remuxes the raw stream into an MP4 so ffmpeg can seek it; frame order is preserved. */
  static toMp4(h264Path: string, mp4Path: string) {
    const result = NodeChildProcess.spawnSync(
      "ffmpeg",
      ["-v", "error", "-y", "-f", "h264", "-i", h264Path, "-c", "copy", mp4Path],
      { encoding: "utf8" },
    );
    if (result.status !== 0) throw new Error(`ffmpeg remux failed: ${result.stderr}`);
    NodeFS.rmSync(h264Path, { force: true });
  }
}
