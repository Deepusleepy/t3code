// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-timers, effecttsgo/global-date, effecttsgo/extends-native-error -- host-side device driver: adb child processes and files, no Effect runtime.
/**
 * One Android device someone uses every day, driven over adb for one app only and only while that
 * app is in front. The device puts its settings back itself once it was alone for two minutes.
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";
import * as NodeTimersPromises from "node:timers/promises";

export class CableGone extends Error {}
export class NotInFront extends Error {}

export interface LogLine {
  readonly atUs: number;
  readonly text: string;
}

export interface Box {
  readonly left: number;
  readonly top: number;
  readonly right: number;
  readonly bottom: number;
}

const SETTINGS = {
  awake: {
    read: "settings get global stay_on_while_plugged_in",
    valid: /^(null|\d+)$/,
    write: (value: string) =>
      value === "null"
        ? "settings delete global stay_on_while_plugged_in"
        : `settings put global stay_on_while_plugged_in ${value}`,
  },
  doNotDisturb: {
    read: "settings get global zen_mode",
    valid: /^[0-3]$/,
    write: (value: string) =>
      `cmd notification set_dnd ${["off", "priority", "none", "alarms"][Number(value)]}`,
  },
  wifi: {
    read: "settings get global wifi_on",
    valid: /^[0-3]$/,
    write: (value: string) => `svc wifi ${value === "0" ? "disable" : "enable"}`,
  },
} as const;
export type SettingName = keyof typeof SETTINGS;

export interface Changed {
  readonly name: SettingName;
  readonly before: string;
  readonly wanted: string;
}
interface Journal {
  readonly serial: string;
  readonly run: string;
  readonly changed: ReadonlyArray<Changed>;
}

/** Whether a setting found at [now] is still the one a run left, and may be put back. */
export const isOurs = (now: string, change: Changed) => now === change.wanted;

const ALONE_SECONDS = 120;
const ADB_LIMIT_MS = 30_000;
const LOST = /device .*(not found|offline)|no devices|error: closed|unauthorized/;

/** Prints what has the focus, or nothing while it moves from one window to another. */
const FRONT = `front() { for i in 1 2 3 4 5 6 7 8 9 10; do f=$(dumpsys window displays | grep mCurrentFocus | grep -v =null | head -1); [ -n "$f" ] && break; sleep 0.1; done; case "$(dumpsys telephony.registry | grep mCallState=)" in *mCallState=[12]*) f=call;; esac; }; front`;

export class Phone {
  readonly serial: string;
  readonly pkg: string;
  readonly lines: LogLine[] = [];
  /** Device wall clock minus this Mac's, in microseconds, and how far off that can be. */
  clock = { offsetUs: 0, errorUs: Number.POSITIVE_INFINITY };
  component = "";
  private launcher = "";
  private changed: Changed[] = [];
  private logcat: NodeChildProcess.ChildProcess | null = null;
  private heartbeat: NodeJS.Timeout | null = null;
  private watchdogPid = "";
  private readonly ports = new Set<number>();
  private readonly out: string;
  private readonly run: string;
  private readonly say: (text: string) => void;
  private readonly stop: AbortSignal;
  private closing = false;

  constructor(options: {
    readonly serial: string;
    readonly pkg: string;
    readonly out: string;
    readonly run: string;
    readonly say: (text: string) => void;
    readonly stop: AbortSignal;
  }) {
    this.serial = options.serial;
    this.pkg = options.pkg;
    this.out = options.out;
    this.run = options.run;
    this.say = options.say;
    this.stop = options.stop;
  }

  private get journal() {
    return NodePath.join(this.out, "settings-before.json");
  }
  private get onDevice() {
    return `/data/local/tmp/perf-${this.run}`;
  }

  async adb(args: ReadonlyArray<string>, limitMs = ADB_LIMIT_MS): Promise<string> {
    if (!this.closing) this.stop.throwIfAborted();
    return new Promise((resolve, reject) => {
      NodeChildProcess.execFile(
        "adb",
        ["-s", this.serial, ...args],
        {
          encoding: "utf8",
          timeout: limitMs,
          maxBuffer: 64 * 1024 * 1024,
          ...(this.closing ? {} : { signal: this.stop }),
        },
        (error, stdout, stderr) => {
          if (LOST.test(stderr)) reject(new CableGone(stderr.trim()));
          else if (!this.closing && this.stop.aborted) reject(this.stop.reason);
          else if (error?.killed)
            void this.connected().then((connected) =>
              reject(
                connected
                  ? new Error(
                      `no answer in ${limitMs / 1000} s: adb ${args.join(" ").slice(0, 80)}`,
                    )
                  : new CableGone("adb stopped answering"),
              ),
            );
          else if (error?.signal) reject(new Error(`adb was ended by ${error.signal}`));
          else if (error && args[0] !== "shell")
            reject(new Error(`adb ${args[0]}: ${stderr}${stdout}`.trim()));
          else resolve(stdout.trim());
        },
      );
    });
  }

  shell(command: string, limitMs?: number): Promise<string> {
    return this.adb(["shell", command], limitMs);
  }

  connected(): Promise<boolean> {
    return new Promise((resolve) => {
      NodeChildProcess.execFile(
        "adb",
        ["-s", this.serial, "get-state"],
        { encoding: "utf8", timeout: 5_000 },
        (error, stdout) => resolve(!error && stdout.trim() === "device"),
      );
    });
  }

  sleep(ms: number) {
    return NodeTimersPromises.setTimeout(ms, undefined, { signal: this.stop });
  }

  /** Everything a lost cable takes away is set up here, at the start and again after each loss. */
  async attach(ports: ReadonlyArray<number>) {
    const mapped = await this.adb(["reverse", "--list"]);
    for (const port of ports) {
      if (this.ports.has(port)) continue;
      if (new RegExp(`tcp:${port}\\b`).test(mapped))
        throw new Error(
          `port ${port} of the phone is already in use by someone else; if a killed run left it, remove it with: adb -s ${this.serial} reverse --remove tcp:${port}`,
        );
    }
    for (const port of ports) {
      await this.adb(["reverse", `tcp:${port}`, `tcp:${port}`]);
      this.ports.add(port);
    }
    await this.settleLeftover();
    for (const change of this.changed) await this.restore(change);
    this.changed = [];
    await this.watchOver();
    await this.change("awake", "15");
    if ((await this.read("doNotDisturb")) === "0") await this.change("doNotDisturb", "1");
    if (this.logcat) await this.followLog();
    await this.matchClocks();
  }

  /** Waits until the phone is unlocked and shows its home screen or the app. */
  async ready(limitMs: number) {
    this.launcher = (
      await this.shell(
        "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tail -1",
      )
    ).split("/")[0]!;
    if (!this.launcher.includes(".")) throw new Error("the home screen app is unknown");
    const deadline = Date.now() + limitMs;
    for (let told = false; !(await this.isFront(true)); told = true) {
      if (!told) this.say("waiting: unlock the phone and go to its home screen");
      if (Date.now() > deadline) throw new NotInFront("the phone was not on its home screen");
      await this.sleep(2_000);
    }
  }

  private isFrontIn(orHome: boolean) {
    const allowed = [this.pkg, ...(orHome ? [this.launcher] : [])];
    return `case "$f" in ${allowed.map((pkg) => `*" ${pkg}/"*`).join("|")})`;
  }

  async isFront(orHome = false) {
    const seen = await this.shell(
      `${FRONT}; ${this.isFrontIn(orHome)} echo yes;; *) echo no;; esac`,
    );
    if (seen !== "yes" && seen !== "no") throw new CableGone("the phone's answer was cut off");
    return seen === "yes";
  }

  /** Runs [command] only if the app is in front, or [orHome] the home screen. The check and the command are one. */
  private async inFront(command: string, orHome = false, limitMs?: number): Promise<string> {
    const answer = await this.shell(
      `${FRONT}; ${this.isFrontIn(orHome)} ${command}; echo; echo SENT;; *) echo AWAY;; esac`,
      limitMs,
    );
    if (!/(SENT|AWAY)$/.test(answer)) throw new CableGone("the phone's answer was cut off");
    if (answer.endsWith("AWAY"))
      throw new NotInFront("something else came to the front, so nothing was touched");
    return answer.slice(0, -"SENT".length).trim();
  }

  async mustBeInFront() {
    if (!(await this.isFront())) throw new NotInFront("the app is not in front any more");
  }

  private async read(name: SettingName): Promise<string> {
    const value = await this.shell(SETTINGS[name].read);
    if (!SETTINGS[name].valid.test(value))
      throw new Error(`could not read the setting ${name}, so nothing was changed`);
    return value;
  }

  private async write(name: SettingName, value: string) {
    await this.shell(SETTINGS[name].write(value));
    for (let attempt = 0; attempt < 20; attempt++) {
      if ((await this.read(name)) === value) return;
      await NodeTimersPromises.setTimeout(100);
    }
    throw new Error(`the setting ${name} did not take`);
  }

  private async note(changed: Changed[]) {
    this.changed = changed;
    const journal: Journal = { serial: this.serial, run: this.run, changed };
    if (changed.length) NodeFS.writeFileSync(this.journal, JSON.stringify(journal, null, 2));
    else NodeFS.rmSync(this.journal, { force: true });
    const restore = changed.map(
      ({ name, before, wanted }) =>
        `[ "$(${SETTINGS[name].read})" = "${wanted}" ] && ${SETTINGS[name].write(before)}`,
    );
    await this.shell(`cat > ${this.onDevice}.restore <<'END'\n${restore.join("\n")}\nEND`);
  }

  async change(name: SettingName, wanted: string) {
    if (this.changed.some((change) => change.name === name)) return;
    const before = await this.read(name);
    if (before === wanted) return;
    await this.note([...this.changed, { name, before, wanted }]);
    await this.write(name, wanted);
  }

  /** Puts one setting back, unless someone has given it another value since. */
  async putBack(name: SettingName) {
    const change = this.changed.find((each) => each.name === name);
    if (!change) return;
    await this.restore(change);
    await this.note(this.changed.filter((each) => each !== change));
  }

  private async restore(change: Changed) {
    const now = await this.read(change.name);
    if (now === change.before) return;
    if (isOurs(now, change)) await this.write(change.name, change.before);
    else
      this.say(
        `SETTING LEFT ALONE: ${change.name} is ${now}; it was ${change.before} before the run and ${change.wanted} during it`,
      );
  }

  /** A run that was killed left its journal: what is still as that run set it goes back first. */
  private async settleLeftover() {
    if (this.changed.length || !NodeFS.existsSync(this.journal)) return;
    const left = JSON.parse(NodeFS.readFileSync(this.journal, "utf8")) as Journal;
    if (left.serial !== this.serial)
      throw new Error(`${this.journal} belongs to another phone (${left.serial}); nothing done`);
    for (const change of left.changed) await this.restore(change);
    await this.shell(`rm -f /data/local/tmp/perf-${left.run}.*`);
    NodeFS.rmSync(this.journal);
  }

  /** The device puts the settings back alone when nobody has touched the heartbeat for two minutes. */
  private async watchOver() {
    const { onDevice } = this;
    await this.note(this.changed);
    await this.shell(`touch ${onDevice}.alive`);
    const alive = this.watchdogPid && (await this.shell(`kill -0 ${this.watchdogPid} && echo yes`));
    if (alive !== "yes") {
      const watch = [
        `echo $$ > ${onDevice}.pid`,
        `while [ -f ${onDevice}.alive ] && [ $(($(date +%s) - $(stat -c %Y ${onDevice}.alive))) -lt ${ALONE_SECONDS} ]; do sleep 5; done`,
        `[ -f ${onDevice}.alive ] && sh ${onDevice}.restore`,
        `rm -f ${onDevice}.*`,
      ].join("\n");
      await this.shell(`rm -f ${onDevice}.pid; cat > ${onDevice}.watch <<'END'\n${watch}\nEND`);
      this.watchdogPid = await this.shell(
        `setsid nohup sh ${onDevice}.watch >/dev/null 2>&1 & while [ ! -s ${onDevice}.pid ]; do sleep 0.1; done; cat ${onDevice}.pid`,
      );
    }
    this.heartbeat ??= setInterval(() => {
      void this.shell(`touch ${onDevice}.alive`).catch(() => {});
    }, 15_000);
  }

  /** Follows the marks of the app as it is installed now; an app installed again has a new log owner. */
  async followLog() {
    this.logcat?.kill();
    const uid = /uid:(\d+)/.exec(await this.shell(`pm list packages -U ${this.pkg}`))?.[1];
    if (!uid) throw new Error(`${this.pkg} is not installed`);
    const sinceUs = Number(await this.shell("echo $EPOCHREALTIME")) * 1e6;
    const logcat = NodeChildProcess.spawn(
      "adb",
      ["-s", this.serial, "logcat", "-b", "main", `--uid=${uid}`].concat([
        "-T",
        "1",
        "-v",
        "epoch",
        "-v",
        "usec",
        "T3Perf:I",
        "*:S",
      ]),
      { stdio: ["ignore", "pipe", "ignore"] },
    );
    this.logcat = logcat;
    let pending = "";
    logcat.stdout.on("data", (chunk: Buffer) => {
      const lines = (pending + chunk.toString("utf8")).split("\n");
      pending = lines.pop() ?? "";
      const marks = lines.filter((line) => /\sT3Perf\s*:/.test(line));
      if (marks.length)
        NodeFS.appendFileSync(NodePath.join(this.out, "marks.txt"), `${marks.join("\n")}\n`);
      for (const line of marks) {
        const match = /^\s*(\d+)\.(\d{6})\s+(.*)$/.exec(line);
        const atUs = Number(match?.[1]) * 1e6 + Number(match?.[2]);
        if (atUs >= sinceUs) this.lines.push({ atUs, text: match![3]! });
      }
    });
  }

  /** The log ends with the cable, also when it was out for a moment only. */
  mustHaveLog() {
    if (this.logEnded()) throw new CableGone("the log stopped");
  }

  logEnded() {
    return !!this.logcat && (this.logcat.exitCode !== null || this.logcat.signalCode !== null);
  }

  async waitFor(pattern: RegExp, from: number, limitMs: number): Promise<LogLine | null> {
    const deadline = Date.now() + limitMs;
    let index = from;
    for (;;) {
      for (; index < this.lines.length; index++)
        if (pattern.test(this.lines[index]!.text)) return this.lines[index]!;
      if (Date.now() > deadline) return null;
      this.mustHaveLog();
      await this.sleep(20);
    }
  }

  /** One shell answers every probe, so a probe costs a USB round trip and no process start. */
  async matchClocks() {
    const shell = NodeChildProcess.spawn(
      "adb",
      ["-s", this.serial, "shell", "while read line; do echo $EPOCHREALTIME; done"],
      { stdio: ["pipe", "pipe", "ignore"] },
    );
    shell.stdin.on("error", () => {});
    try {
      const before = Date.now();
      while (Date.now() === before) continue;
      const wallUs = (Date.now() - performance.now()) * 1000;
      const now = () => wallUs + performance.now() * 1000;
      let best = { offsetUs: 0, errorUs: Number.POSITIVE_INFINITY };
      for (let probe = 0; probe < 30; probe++) {
        const sent = now();
        const answer = await Promise.race([
          new Promise<string>((resolve) => {
            shell.stdout.once("data", (chunk: Buffer) => resolve(chunk.toString()));
            shell.stdin.write("\n");
          }),
          this.sleep(3_000).then(() => ""),
        ]);
        const errorUs = (now() - sent) / 2;
        const device = Number(answer.trim()) * 1e6;
        if (!answer) break;
        if (device > 0 && errorUs < best.errorUs)
          best = { offsetUs: Math.round(device - (sent + errorUs)), errorUs: Math.round(errorUs) };
      }
      if (best.errorUs === Number.POSITIVE_INFINITY)
        throw new CableGone("the phone never told its time");
      const movedUs =
        this.clock.errorUs === Number.POSITIVE_INFINITY ? 0 : best.offsetUs - this.clock.offsetUs;
      this.clock = best;
      return Math.abs(movedUs) / 1000;
    } finally {
      shell.kill();
    }
  }

  /** This Mac's time as the phone would tell it. */
  timeOf(epochMs: number) {
    return epochMs * 1000 + this.clock.offsetUs;
  }

  /** Starts the app the way a tap on its icon does. The clock is read just before, so a time is never too short. */
  async launch(intent = `-n ${this.component}`) {
    const answer = await this.inFront(
      `s=$EPOCHREALTIME; cmd activity start-activity -W ${intent}; echo "from=$s"`,
      true,
    );
    const from = Number(/from=(\d+\.\d+)/.exec(answer)?.[1]) * 1e6;
    if (!(from > 0) || /Error/.test(answer)) throw new Error("the app did not start");
    return { startUs: from, totalMs: Number(/TotalTime:\s*(\d+)/.exec(answer)?.[1] ?? Number.NaN) };
  }

  open(link: string) {
    return this.launch(
      `-a android.intent.action.VIEW -d '${link.replaceAll("'", "%27")}' ${this.pkg}`,
    );
  }

  forceStop() {
    return this.shell(`am force-stop ${this.pkg}`);
  }

  async home() {
    await this.inFront("input keyevent KEYCODE_HOME");
    if (!(await this.isFront(true))) throw new NotInFront("Home led somewhere else");
  }

  async back() {
    await this.inFront("input keyevent KEYCODE_BACK");
    await this.mustBeInFront();
  }

  async findComponent() {
    const component = (
      await this.shell(
        `cmd package resolve-activity --brief -c android.intent.category.LAUNCHER ${this.pkg} | tail -1`,
      )
    ).trim();
    if (!component.startsWith(`${this.pkg}/`)) throw new Error(`${this.pkg} is not installed`);
    this.component = component;
  }

  /** What the app shows, from the accessibility tree. It is read into memory and never written down. */
  async nodes(): Promise<
    ReadonlyArray<{ readonly text: string; readonly scrolls: boolean; readonly box: Box }>
  > {
    const tree = await this.inFront("uiautomator dump /dev/stdout | cat");
    return [...tree.matchAll(/<node\s[^>]+>/g)].flatMap(([node]) => {
      const box = /bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/.exec(node)?.slice(1).map(Number);
      if (!node.includes(`package="${this.pkg}"`) || !box) return [];
      const [left, top, right, bottom] = box as [number, number, number, number];
      if (right <= left || bottom <= top) return [];
      return [
        {
          text: [...node.matchAll(/(?:text|content-desc)="([^"]*)"/g)]
            .map((match) => match[1])
            .join(" "),
          scrolls: node.includes('scrollable="true"'),
          box: { left, top, right, bottom },
        },
      ];
    });
  }

  /** Taps the node that says [text]. When there is none, nothing is tapped. */
  async tapOn(text: string) {
    const node = (await this.nodes()).find((each) => each.text.includes(text));
    if (!node) throw new Error(`"${text}" is not on the screen`);
    const { left, top, right, bottom } = node.box;
    await this.inFront(
      `input tap ${Math.round((left + right) / 2)} ${Math.round((top + bottom) / 2)}`,
    );
  }

  async swipe(box: Box, from: number, to: number) {
    const x = Math.round((box.left + box.right) / 2);
    const y = (share: number) => Math.round(box.top + (box.bottom - box.top) * share);
    await this.inFront(`input swipe ${x} ${y(from)} ${x} ${y(to)} 90`);
  }

  /** Undoes all this object did to the phone. Every step runs whatever the ones before it did. */
  async release(last: () => Promise<void>): Promise<string[]> {
    this.closing = true;
    if (this.heartbeat) clearInterval(this.heartbeat);
    this.logcat?.kill();
    if (!(await this.connected()))
      return [
        "the phone is gone. It puts its own settings back within two minutes, but the measuring build may still be on it; connect it and run the same command again",
      ];
    const problems: string[] = [];
    const step = async (what: string, act: () => Promise<unknown>) => {
      try {
        await act();
      } catch (error) {
        problems.push(`${what}: ${error instanceof Error ? error.message : String(error)}`);
      }
    };
    for (const { name } of this.changed) await step(name, () => this.putBack(name));
    await step("the app", last);
    for (const port of this.ports)
      await step(`port ${port}`, () => this.adb(["reverse", "--remove", `tcp:${port}`]));
    if (this.watchdogPid && !this.changed.length)
      await step("watchdog", () =>
        this.shell(
          `rm -f ${this.onDevice}.*; kill ${this.watchdogPid}; while kill -0 ${this.watchdogPid} 2>/dev/null; do sleep 0.2; done`,
        ),
      );
    return problems;
  }
}
