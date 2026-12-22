#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-console -- host-side report: files in, markdown out.
/** Turns a phone-hour folder into `report.md`. It ends with an error while anything is missing or failed. */
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

import { arg } from "./env.ts";

export interface Result {
  readonly case: string;
  readonly rep: number;
  readonly ok: boolean;
  readonly reason?: string;
  readonly [key: string]: unknown;
}
export interface Plan {
  readonly cases: ReadonlyArray<{ readonly name: string; readonly reps: number }>;
  readonly [key: string]: unknown;
}

const NAMES: Record<string, string> = {
  tap_changed_thread: "Tap a thread that changed",
  return_5s: "Back after 5 s",
  return_5s_dead_socket: "Back after 5 s, connection dead",
  return_15s: "Back after 15 s",
  return_15s_5min_of_work: "Back after 15 s, 5 min of work waiting",
  return_15s_1h_of_work: "Back after 15 s, 1 h of work waiting (10 threads)",
  return_to_list_10_changed: "Back to the list, 10 threads changed",
  host_restarted: "Host restarted, from the moment it was back",
  network_changed: "Network changed, from the moment it was back",
  return_1min: "Back after 1 min",
  return_with_a_slow_host: "Back after 15 s with a second, slow host",
};

const numbersIn = (results: ReadonlyArray<Result>, field: string) =>
  results.flatMap((result) => (typeof result[field] === "number" ? [result[field]] : []));
const whole = (value: number) => (Number.isFinite(value) ? String(Math.round(value)) : "-");

/** Fewer than three samples have no median, so they are all shown. */
export function spread(values: ReadonlyArray<number | null>): string {
  const sorted = values.filter((value) => value !== null).sort((left, right) => left - right);
  if (!sorted.length) return "-";
  if (sorted.length < 3) return `${sorted.map(whole).join(" and ")} (n=${sorted.length})`;
  const middle = (sorted[(sorted.length - 1) >> 1]! + sorted[sorted.length >> 1]!) / 2;
  return `${whole(middle)}, worst ${whole(sorted.at(-1)!)} (n=${sorted.length})`;
}

export interface Verdict {
  readonly complete: boolean;
  readonly text: string;
}

/** "All correct" needs every planned case, each of them right. */
export function verdict(plan: Plan, results: ReadonlyArray<Result>): Verdict {
  const missing = plan.cases.flatMap(({ name, reps }) => {
    const ran = new Set(results.filter((each) => each.case === name).map((each) => each.rep)).size;
    return ran < reps ? [`- ${name}: ${reps - ran} of ${reps} did not run`] : [];
  });
  const failed = results
    .filter((each) => !each.ok)
    .map((each) => `- ${each.case} #${each.rep}: ${each.reason ?? "no reason given"}`);
  if (!missing.length && !failed.length && results.length)
    return {
      complete: true,
      text: `All ${results.length} planned results are there and all are correct.`,
    };
  return {
    complete: false,
    text: [
      `**Not complete.** ${results.length - failed.length} right, ${failed.length} failed.`,
      ...(failed.length ? [`Failed:\n\n${failed.join("\n")}`] : []),
      ...(missing.length ? [`Missing:\n\n${missing.join("\n")}`] : []),
    ].join("\n\n"),
  };
}

const row = (cells: ReadonlyArray<unknown>) => `| ${cells.join(" | ")} |`;
const table = (header: ReadonlyArray<string>, rows: ReadonlyArray<ReadonlyArray<unknown>>) =>
  [row(header), row(header.map(() => "---")), ...rows.map(row)].join("\n");

export function report(plan: Plan, results: ReadonlyArray<Result>): string {
  const named = (name: string) => results.filter((result) => result.case === name);
  const { cases, ...about } = plan;
  const planned = new Map(cases.map(({ name, reps }) => [name, reps]));
  const parts = [
    `# Phone hour\n\n${Object.entries(about)
      .map(([name, value]) => `- ${name}: ${String(value)}`)
      .join("\n")}`,
    `## Result\n\n${verdict(plan, results).text}`,
  ];

  const conditions = (each: Result) =>
    [
      typeof each.awaySeconds === "number" && `away ${each.awaySeconds} s`,
      each.socketClosedWhileAway === true && "connection closed while away",
      "via" in each &&
        `Wi-Fi off, then ${String(each.via)}, ${typeof each.withoutNetworkMs === "number" ? `gap ${each.withoutNetworkMs} ms` : "gap not known"}`,
      each.case === "host_restarted" &&
        "depends on where the app is in its retry schedule when the host is back, so it is no measure of its speed",
      typeof each.renamed === "string" && `renamed thread "${each.renamed}"`,
    ].filter(Boolean);
  parts.push(
    `## Time to current\n\nFrom the touch, the start of the app or the moment named to the first frame whose model is exactly what the host has: the same messages, order and text. "Model drawn" is when the app handed the frame to the display, not when an eye could see it. Times are ms, the median and the worst of the right runs. The network is the USB cable, so nothing here holds a real network's delay.\n\n${table(
      [
        "Case",
        "Model drawn",
        "Wrong but called current, at most",
        "Host events",
        "Checked",
        "Frames without a record, most in one try",
        "Right / planned",
        "Conditions",
      ],
      Object.entries(NAMES).flatMap(([name, title]) => {
        const all = named(name);
        if (!all.length) return [];
        const right = all.filter((each) => each.ok);
        const wrongly = numbersIn(all, "wronglyCurrentMs");
        const checked = numbersIn(right, "checked");
        return [
          [
            title,
            spread(numbersIn(right, "currentMs")),
            wrongly.length === all.length ? whole(Math.max(...wrongly)) : "not measured",
            [...new Set(numbersIn(all, "events"))].join(", "),
            checked.length
              ? `${Math.min(...checked)} ${name.includes("list") ? "rows" : "messages"}`
              : "-",
            whole(Math.max(...numbersIn(all, "skippedFrames"))),
            `${right.length}/${planned.get(name) ?? all.length}`,
            [...new Set(all.flatMap(conditions))].join("; "),
          ],
        ];
      }),
    )}\n\nIn the list every checked row must have the host's title and the changed threads must be on top. The order of the rows among themselves is not checked.\n\n"Wrong but called current" on a return is an upper bound. It counts from when Android starts the app's screen, which is before that screen can be seen.`,
  );

  const taps = numbersIn(
    named("tap_changed_thread").filter((each) => each.ok),
    "firstModelMs",
  );
  const opens = named("open_and_back").filter((each) => each.ok);
  const push = named("host_to_model").filter((each) => each.ok);
  parts.push(
    [
      `- Tap to the first model of the chat, which may be old: ${spread(taps)}`,
      `- Tap to the first model, open and Back in a row: ${spread(opens.flatMap((each) => each.firstMs as number[]))}`,
      ...push.map((each) => {
        const delays = each.delaysMs as number[];
        return `- From the time on the host's message to the first matching model drawn, chat open: ${spread(delays)}. ${delays.length} of ${String(each.messages)} messages measured${delays.length === each.messages ? "" : ", the others left no matching frame"}. The clocks agree to ${Number(each.clockErrorMs).toFixed(1)} ms.`;
      }),
    ].join("\n"),
  );

  parts.push(
    `## Cold start\n\n"As installed" is another build with his own data. It says how his app was compiled and how fast it started, and cannot be compared with the two below it.\n\n${table(
      ["Build", "Compiled as", "System launch ms", "List drawn ms"],
      ["as_installed", "cold_start_not_compiled", "cold_start_compiled"].flatMap((name) =>
        named(name).map((each) => [
          `${name.replaceAll("_", " ")}${each.ok ? "" : " (failed)"}`,
          each.compiled ?? "-",
          spread((each.systemMs as number[] | undefined) ?? []),
          each.firstListMs ? spread(each.firstListMs as number[]) : "not measured",
        ]),
      ),
    )}`,
  );

  const flings = results.filter((result) => typeof result.totalP99 === "number");
  if (flings.length)
    parts.push(
      `## Frames\n\nFrom when the system wanted a frame to when it was finished. A long frame is not a dropped one: the system's own count of missed deadlines says which came too late.\n\n${table(
        [
          "Case",
          "Frames",
          "p50 / p90 / p99 ms",
          "Missed deadline, by the system",
          "Took over 8.3 ms",
          "Memory MB",
          "Battery °C",
        ],
        flings.map((each) => {
          const share = (over: unknown) =>
            `${((100 * Number(over)) / Number(each.frames)).toFixed(1)}%`;
          return [
            `${each.case}${each.ok ? "" : " (failed)"}`,
            each.frames,
            [each.totalP50, each.totalP90, each.totalP99]
              .map((value) => Number(value).toFixed(1))
              .join(" / "),
            typeof each.deadlineMissed === "number"
              ? `${each.deadlineMissed} of ${String(each.systemFrames)}`
              : "not measured",
            share(each.over8_3ms),
            each.memoryMb ?? "-",
            each.batteryC ?? "-",
          ];
        }),
      )}`,
    );
  return `${parts.join("\n\n")}\n`;
}

if (import.meta.main) {
  const dir = NodePath.resolve(arg("dir"));
  const read = (name: string) => NodeFS.readFileSync(NodePath.join(dir, name), "utf8");
  const plan = JSON.parse(read("plan.json")) as Plan;
  const results = (NodeFS.existsSync(NodePath.join(dir, "cases.jsonl")) ? read("cases.jsonl") : "")
    .split("\n")
    .filter(Boolean)
    .map((line) => JSON.parse(line) as Result);
  const text = report(plan, results);
  NodeFS.writeFileSync(NodePath.join(dir, "report.md"), text);
  console.log(text);
  process.exitCode = verdict(plan, results).complete ? 0 : 1;
}
