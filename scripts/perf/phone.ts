// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-timers, effecttsgo/global-date, effecttsgo/extends-native-error -- host-side device driver: adb child processes and files, no Effect runtime.
/**
 * One Android device over adb for an unattended run: its log, its clock, its settings. A lost cable
 * throws `CableGone` from whatever was running. Settings are written down before they are changed,
 * and the device puts them back by itself when nobody has touched the heartbeat for two minutes.
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

export class CableGone extends Error {}

export interface LogLine {
  readonly atUs: number;
  readonly text: string;
}

interface Setting {
  readonly table: "system" | "global";
  readonly name: string;
  readonly wanted: string;
}

const HEARTBEAT = "/data/local/tmp/perf-heartbeat";
const RESTORE = "/data/local/tmp/perf-restore.sh";
const WATCHDOG = "/data/local/tmp/perf-watchdog.sh";
const ALONE_SECONDS = 120;

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

export class Phone {
  readonly serial: string;
  readonly pkg: string;
  readonly out: string;
  readonly lines: LogLine[] = [];
  /** Device wall clock minus this Mac's, in microseconds, and how far off that can be. */
  clock = { offsetUs: 0, errorUs: Number.POSITIVE_INFINITY };
  component = "";
  private logcat: NodeChildProcess.ChildProcess | null = null;
  private heartbeat: NodeJS.Timeout | null = null;
  private readonly ports = new Set<number>();
  private readonly journal: string;

  constructor(serial: string, pkg: string, out: string) {
    this.serial = serial;
    this.pkg = pkg;
    this.out = out;
    this.journal = NodePath.join(out, "settings-before.json");
  }

  adb(args: ReadonlyArray<string>, timeoutMs = 60_000): string {
    const result = NodeChildProcess.spawnSync("adb", ["-s", this.serial, ...args], {
      encoding: "utf8",
      timeout: timeoutMs,
      maxBuffer: 256 * 1024 * 1024,
    });
    const problem = result.stderr ?? "";
    if (/device .*(not found|offline)|no devices|error: closed|unauthorized/.test(problem))
      throw new CableGone(problem.trim());
    if (result.status !== 0 && args[0] !== "shell")
      throw new Error(`adb ${args.join(" ")}: ${problem}${result.stdout}`);
    return result.stdout ?? "";
  }

  shell(command: string, timeoutMs?: number): string {
    return this.adb(["shell", command], timeoutMs).trim();
  }

  connected(): boolean {
    const state = NodeChildProcess.spawnSync("adb", ["-s", this.serial, "get-state"], {
      encoding: "utf8",
      timeout: 5_000,
    });
    return state.stdout?.trim() === "device";
  }

  /** Ready for a case: log, ports, settings and watchdog, whatever a lost cable took away. */
  async attach(ports: ReadonlyArray<number>) {
    for (const port of ports) {
      this.ports.add(port);
      this.adb(["reverse", `tcp:${port}`, `tcp:${port}`]);
    }
    this.applySettings();
    this.shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard");
    this.followLog();
    this.heartbeat ??= setInterval(() => {
      NodeChildProcess.spawn("adb", ["-s", this.serial, "shell", `touch ${HEARTBEAT}`], {
        stdio: "ignore",
      });
    }, 20_000);
    await this.measureClock();
  }

  locked(): boolean {
    return /mDreamingLockscreen=true|isKeyguardShowing=true|mShowingLockscreen=true/.test(
      this.shell("dumpsys window"),
    );
  }

  async detach() {
    if (this.heartbeat) clearInterval(this.heartbeat);
    this.heartbeat = null;
    this.logcat?.kill();
    this.logcat = null;
    this.shell(`am force-stop ${this.pkg}`);
    this.restoreSettings();
    for (const port of this.ports) this.adb(["reverse", "--remove", `tcp:${port}`]);
  }

  private settings(): Setting[] {
    const rate = Math.max(
      ...[...this.shell("dumpsys display").matchAll(/supportedRefreshRates \[([^\]]*)\]/g)].flatMap(
        (match) => match[1]!.split(",").map(Number),
      ),
    );
    const read = (table: string, name: string) => this.shell(`settings get ${table} ${name}`);
    return [
      { table: "system", name: "screen_off_timeout", wanted: "2147483647" },
      { table: "global", name: "stay_on_while_plugged_in", wanted: "15" },
      { table: "global", name: "hide_error_dialogs", wanted: "1" },
      ...(Number.isFinite(rate)
        ? ([
            { table: "system", name: "peak_refresh_rate", wanted: String(rate) },
            { table: "system", name: "min_refresh_rate", wanted: String(rate) },
          ] as const)
        : []),
      ...(read("global", "zen_mode") === "0"
        ? ([{ table: "global", name: "zen_mode", wanted: "priority" }] as const)
        : []),
    ];
  }

  private applySettings() {
    if (!NodeFS.existsSync(this.journal)) {
      const before = this.settings().map((setting) => ({
        ...setting,
        before: this.shell(`settings get ${setting.table} ${setting.name}`),
      }));
      NodeFS.writeFileSync(this.journal, JSON.stringify(before, null, 2));
    }
    const kept = this.settingsBefore();
    const restore = [
      ...kept.map(({ table, name, before }) =>
        name === "zen_mode"
          ? "cmd notification set_dnd off"
          : before === "null"
            ? `settings delete ${table} ${name}`
            : `settings put ${table} ${name} '${before}'`,
      ),
      ...(this.shell("settings get global wifi_on") === "1" ? ["svc wifi enable"] : []),
      `rm -f ${HEARTBEAT} ${WATCHDOG} ${RESTORE}`,
    ].join("\n");
    const watchdog = [
      `while [ -f ${HEARTBEAT} ] && [ $(($(date +%s) - $(stat -c %Y ${HEARTBEAT}))) -lt ${ALONE_SECONDS} ]; do sleep 5; done`,
      `[ -f ${HEARTBEAT} ] && sh ${RESTORE}`,
    ].join("\n");
    const running = this.shell(`[ -f ${HEARTBEAT} ] && echo yes`) === "yes";
    this.shell(`cat > ${RESTORE} <<'END'\n${restore}\nEND`);
    this.shell(`cat > ${WATCHDOG} <<'END'\n${watchdog}\nEND`);
    this.shell(`touch ${HEARTBEAT}`);
    if (!running) this.shell(`setsid nohup sh ${WATCHDOG} >/dev/null 2>&1 &`);
    for (const { table, name, wanted } of kept)
      this.shell(
        name === "zen_mode"
          ? `cmd notification set_dnd ${wanted}`
          : `settings put ${table} ${name} ${wanted}`,
      );
  }

  private settingsBefore() {
    return JSON.parse(NodeFS.readFileSync(this.journal, "utf8")) as Array<
      Setting & { readonly before: string }
    >;
  }

  /** Puts every setting back and says which ones did not take. */
  restoreSettings(): string[] {
    if (!NodeFS.existsSync(this.journal)) return [];
    this.shell(`[ -f ${RESTORE} ] && sh ${RESTORE}`);
    const wrong = this.settingsBefore().flatMap(({ table, name, before }) => {
      if (this.shell(`settings get ${table} ${name}`) === before) return [];
      if (name === "zen_mode") this.shell("cmd notification set_dnd off");
      else if (before === "null") this.shell(`settings delete ${table} ${name}`);
      else this.shell(`settings put ${table} ${name} '${before}'`);
      const now = this.shell(`settings get ${table} ${name}`);
      return now === before ? [] : [`${name} is ${now}, was ${before}`];
    });
    if (wrong.length === 0) NodeFS.renameSync(this.journal, `${this.journal}.restored`);
    return wrong;
  }

  private followLog() {
    if (this.logcat && this.logcat.exitCode === null) return;
    const logcat = NodeChildProcess.spawn(
      "adb",
      [
        "-s",
        this.serial,
        "logcat",
        "-T",
        "1",
        "-v",
        "epoch",
        "-v",
        "usec",
        "-b",
        "main,system,events",
        "T3Perf:I",
        "ActivityTaskManager:I",
        "am_freeze:I",
        "am_unfreeze:I",
        "am_kill:I",
        "am_proc_died:I",
        "am_anr:I",
        "am_crash:I",
        "AndroidRuntime:E",
        "*:S",
      ],
      { stdio: ["ignore", "pipe", "ignore"] },
    );
    this.logcat = logcat;
    let pending = "";
    logcat.stdout!.on("data", (chunk: Buffer) => {
      pending += chunk.toString("utf8");
      const lines = pending.split("\n");
      pending = lines.pop() ?? "";
      const kept = lines.filter(
        (line) =>
          line.includes("T3Perf") || line.includes(this.pkg) || line.includes("AndroidRuntime"),
      );
      if (kept.length)
        NodeFS.appendFileSync(NodePath.join(this.out, "log.txt"), `${kept.join("\n")}\n`);
      for (const line of kept) {
        const match = /^\s*(\d+)\.(\d{6})\s+(.*)$/.exec(line);
        if (match)
          this.lines.push({ atUs: Number(match[1]) * 1e6 + Number(match[2]), text: match[3]! });
      }
    });
    logcat.once("exit", () => {
      if (this.logcat === logcat) this.logcat = null;
    });
  }

  async waitFor(pattern: RegExp, from: number, timeoutMs: number): Promise<LogLine | null> {
    const deadline = Date.now() + timeoutMs;
    let index = from;
    for (;;) {
      for (; index < this.lines.length; index++)
        if (pattern.test(this.lines[index]!.text)) return this.lines[index]!;
      if (Date.now() > deadline) return null;
      if (!this.logcat && !this.connected()) throw new CableGone("the log stopped");
      await sleep(20);
    }
  }

  /** One shell answers every probe, so a probe costs a USB round trip and no process start. */
  private async measureClock() {
    const shell = NodeChildProcess.spawn(
      "adb",
      ["-s", this.serial, "shell", "while read line; do echo $EPOCHREALTIME; done"],
      { stdio: ["pipe", "pipe", "ignore"] },
    );
    const now = () => (performance.timeOrigin + performance.now()) * 1000;
    let best = { offsetUs: 0, errorUs: Number.POSITIVE_INFINITY };
    for (let probe = 0; probe < 30; probe++) {
      const sent = now();
      const answer = await Promise.race([
        new Promise<string>((resolve) => {
          shell.stdout.once("data", (chunk: Buffer) => resolve(chunk.toString()));
          shell.stdin.write("\n");
        }),
        sleep(3_000).then(() => ""),
      ]);
      const received = now();
      const errorUs = (received - sent) / 2;
      const device = Number(answer.trim()) * 1e6;
      if (device > 0 && errorUs < best.errorUs)
        best = { offsetUs: Math.round(device - (sent + errorUs)), errorUs: Math.round(errorUs) };
    }
    shell.kill();
    if (best.errorUs === Number.POSITIVE_INFINITY)
      throw new Error("the device never told its time");
    this.clock = best;
  }

  launch(): string {
    return this.shell(`am start -W -n ${this.component}`);
  }

  open(link: string): string {
    return this.shell(
      `am start -W -a android.intent.action.VIEW -d '${link.replaceAll("'", "%27")}' ${this.pkg}`,
    );
  }

  stop() {
    this.shell(`am force-stop ${this.pkg}`);
  }

  home() {
    this.shell("input keyevent KEYCODE_HOME");
  }

  back() {
    this.shell("input keyevent KEYCODE_BACK");
  }

  findComponent() {
    this.component =
      this.shell(
        `cmd package resolve-activity --brief -c android.intent.category.LAUNCHER ${this.pkg}`,
      )
        .split("\n")
        .at(-1)
        ?.trim() ?? "";
    if (!this.component.includes("/")) throw new Error(`${this.pkg} is not installed`);
  }

  /** Where [text] is on the screen, from the accessibility tree. */
  find(text: string): { readonly x: number; readonly y: number } | null {
    this.shell("uiautomator dump /data/local/tmp/perf-ui.xml >/dev/null 2>&1");
    const tree = this.shell("cat /data/local/tmp/perf-ui.xml; rm -f /data/local/tmp/perf-ui.xml");
    for (const [node] of tree.matchAll(/<node\s[^>]+>/g)) {
      const named = [...node.matchAll(/(?:text|content-desc|hint)="([^"]*)"/g)].some((match) =>
        match[1]!.includes(text),
      );
      const box = /bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/.exec(node)?.slice(1).map(Number);
      if (named && box && box[2]! > box[0]! && box[3]! > box[1]!)
        return {
          x: Math.round((box[0]! + box[2]!) / 2),
          y: Math.round((box[1]! + box[3]!) / 2),
        };
    }
    return null;
  }

  size(): { readonly width: number; readonly height: number } {
    const [, width, height] = /(\d+)x(\d+)\s*$/.exec(this.shell("wm size"))!;
    return { width: Number(width), height: Number(height) };
  }
}
