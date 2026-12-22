#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-console -- host-side report: files in, markdown out.
/** Turns a phone-hour folder into `report.md`: new cases first, then the ones an earlier run also has. */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

import { arg } from "./env.ts";

type Result = Record<string, unknown> & {
  readonly case: string;
  readonly rep: number;
  readonly ok: boolean;
  readonly reason?: string;
};

const NAMES: Record<string, string> = {
  tap_changed_thread: "Tap a thread that changed",
  return_5s: "Back after 5 s",
  return_5s_dead_socket: "Back after 5 s, connection died",
  return_15s: "Back after 15 s",
  return_1min: "Back after 1 min",
  return_5min: "Back after 5 min",
  return_15s_5min_of_work: "Back after 15 s, 5 min of work waiting",
  return_15s_1h_of_work: "Back after 15 s, 1 h of work waiting (10 threads)",
  return_to_list_10_changed: "Back to the list, 10 threads changed",
  host_restarted: "Host restarted, 8 s down, from the moment it was back",
  network_changed: "Wi-Fi off for 4 s and the connection dead, from Wi-Fi back",
  cold_after_a_day_list: "Cold start after a day of work, list (100 threads changed)",
  cold_after_a_day_thread: "Then opening the busiest thread",
  return_with_a_slow_host: "Back after 15 s with a second, slow host",
};

const median = (values: number[]) => {
  const sorted = [...values].sort((left, right) => left - right);
  return sorted[Math.floor((sorted.length - 1) / 2)];
};
const whole = (value: unknown) => (typeof value === "number" ? String(Math.round(value)) : "-");
const row = (cells: ReadonlyArray<unknown>) => `| ${cells.join(" | ")} |`;
const table = (header: ReadonlyArray<string>, rows: ReadonlyArray<ReadonlyArray<unknown>>) =>
  [row(header), row(header.map((_, index) => (index ? "---:" : "---"))), ...rows.map(row)].join(
    "\n",
  );

/** First column to the cell under [column], for every table row of a results file. */
function cellsUnder(markdown: string, column: string): Map<string, string> {
  const cells = new Map<string, string>();
  let at = -1;
  for (const line of markdown.split("\n")) {
    if (!line.startsWith("|")) at = -1;
    else {
      const parts = line
        .split("|")
        .slice(1, -1)
        .map((part) => part.trim());
      if (at < 0) at = parts.indexOf(column);
      else if (at > 0 && !/^-+/.test(parts[0]!) && !cells.has(parts[0]!))
        cells.set(parts[0]!, parts[at]!);
    }
  }
  return cells;
}

const frameRows = (markdown: string) =>
  markdown
    .split("\n")
    .filter((line) => /^\| \w+ \| native \|/.test(line))
    .map((line) =>
      line
        .split("|")
        .slice(1, -1)
        .map((part) => part.trim()),
    );

function traceFacts(directory: string, traceProcessor: string): string | null {
  if (!traceProcessor || !NodeFS.existsSync(directory)) return null;
  const files = NodeFS.readdirSync(directory).filter((name) => name.endsWith(".pftrace"));
  if (!files.length) return null;
  const query = NodePath.join(import.meta.dirname, "trace-facts.sql");
  const rows = files.flatMap((name) =>
    NodeChildProcess.execFileSync(
      traceProcessor,
      ["query", "--no-agent", "-f", query, NodePath.join(directory, name)],
      { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] },
    )
      .trim()
      .split("\n")
      .slice(1)
      .map((line) => [
        NodePath.basename(name, ".pftrace"),
        ...line.match(/"[^"]*"|[^,]+/g)!.map((cell) =>
          cell
            .replaceAll('"', "")
            .replace("[NULL]", "-")
            .replace(/^-?\d+\.\d+$/, (number) => Number(number).toFixed(2)),
        ),
      ]),
  );
  return table(["Trace", "What", "Name", "Count", "Worst ms", "Median ms", "Total ms"], rows);
}

function report(dir: string, earlier: string, traceProcessor: string): string {
  const results = NodeFS.readFileSync(NodePath.join(dir, "cases.jsonl"), "utf8")
    .split("\n")
    .filter(Boolean)
    .map((line) => JSON.parse(line) as Result);
  const named = (name: string) => results.filter((result) => result.case === name);
  const one = (name: string) => named(name)[0];
  const parts = [
    `# Phone hour\n\n\`\`\`json\n${NodeFS.readFileSync(NodePath.join(dir, "device.json"), "utf8").trim()}\n\`\`\``,
  ];

  const failed = results.filter((result) => !result.ok);
  parts.push(
    `## Failures\n\n${failed.length ? failed.map((each) => `- ${each.case} #${each.rep}: ${each.reason?.split("\n")[0]}`).join("\n") : "None. Every screen ended with exactly what the host has."}`,
  );

  parts.push(
    `## Time to current\n\nFrom the tap or the return to the first drawn frame that holds everything the host had.\n\n${table(
      [
        "Case",
        "Host events",
        "Median ms",
        "Worst ms",
        "Said current too early, worst ms",
        "Frozen",
        "Connection lost while away",
        "Right / tried",
      ],
      Object.entries(NAMES).flatMap(([name, title]) => {
        const reps = named(name);
        if (!reps.length) return [];
        const times = reps.flatMap((rep) =>
          rep.ok && typeof rep.currentMs === "number" ? [rep.currentMs] : [],
        );
        const count = (field: string) =>
          field in reps[0]! ? `${reps.filter((rep) => rep[field]).length}/${reps.length}` : "-";
        return [
          [
            title,
            whole(
              median(reps.flatMap((rep) => (typeof rep.events === "number" ? [rep.events] : []))),
            ),
            whole(median(times)),
            whole(times.length ? Math.max(...times) : undefined),
            whole(Math.max(...reps.map((rep) => Number(rep.wronglyCurrentMs ?? 0)))),
            count("frozen"),
            count("socketClosedWhileAway"),
            `${times.length}/${reps.length}`,
          ],
        ];
      }),
    )}`,
  );
  const taps = named("tap_changed_thread").flatMap((rep) =>
    typeof rep.firstPixelsMs === "number" ? [rep.firstPixelsMs] : [],
  );
  if (taps.length)
    parts.push(
      `The tapped thread drew what the phone already had after a median of ${whole(median(taps))} ms, before it was current.`,
    );
  const push = one("host_event_to_screen");
  if (push)
    parts.push(
      `Host to screen with the thread open: median ${whole(push.medianMs)} ms, p90 ${whole(push.p90Ms)} ms, worst ${whole(push.worstMs)} ms over ${push.steps} steps. ${push.unseen} steps were replaced before they were drawn. The two clocks agree to ${Number(push.clockErrorMs).toFixed(1)} ms.`,
    );

  const starts = ["as_installed", "cold_start_not_compiled", "cold_start_compiled"].flatMap(
    (name) => {
      const each = one(name);
      if (!each) return [];
      const system = (each.startsMs ?? each.systemMs) as number[] | undefined;
      return [
        [
          name.replaceAll("_", " "),
          each.compiled ?? each.note,
          whole(system && median(system)),
          whole(each.firstListMs && median(each.firstListMs as number[])),
        ],
      ];
    },
  );
  parts.push(
    `## Cold start\n\n${table(["Build", "Compiled as", "System launch ms", "List drawn ms"], starts)}`,
  );
  const opens = one("open_and_back");
  if (opens)
    parts.push(
      `Tap to first frame of a chat, open and Back in a row: median ${whole(opens.medianMs)} ms, p90 ${whole(opens.p90Ms)} ms, worst ${whole(opens.worstMs)} ms.`,
    );

  const flings = results.filter((result) => "totalP99" in result);
  if (flings.length)
    parts.push(
      `## Frames\n\n${table(
        [
          "Case",
          "Frames",
          "p50 / p90 / p99 ms",
          "Over 8.3 ms",
          "Over 16.7 ms",
          "Memory MB",
          "Battery °C",
        ],
        flings.map((each) => [
          each.case,
          each.frames,
          [each.totalP50, each.totalP90, each.totalP99]
            .map((value) => Number(value).toFixed(1))
            .join(" / "),
          `${((100 * Number(each.over8_3ms)) / Number(each.frames)).toFixed(1)}%`,
          `${((100 * Number(each.over16_7ms)) / Number(each.frames)).toFixed(1)}%`,
          each.memoryMb ?? "-",
          each.batteryC ?? "-",
        ]),
      )}`,
    );

  const traces = traceFacts(NodePath.join(dir, "traces"), traceProcessor);
  if (traces)
    parts.push(
      `## Traces\n\nWhere the time went, from the system traces. \`item_*\` is one list row, \`screen_compose\` a whole screen. Frames are named by what made them late.\n\n${traces}`,
    );

  const comparable = NodePath.join(dir, "comparable");
  if (NodeFS.existsSync(NodePath.join(comparable, "round-1/native/samples.jsonl"))) {
    NodeChildProcess.execFileSync("node", [
      NodePath.join(import.meta.dirname, "report.ts"),
      "--dir",
      comparable,
      "--target",
      "phone",
    ]);
    const now = NodeFS.readFileSync(NodePath.join(comparable, "results.md"), "utf8");
    const before = earlier ? NodeFS.readFileSync(earlier, "utf8") : "";
    const [was, is] = [cellsUnder(before, "native"), cellsUnder(now, "native")];
    parts.push(
      `## Against the earlier phone run\n\nThe same script, the same recordings, the same cases. Earlier: ${NodePath.basename(earlier)}.\n\n${table(
        ["Case", "Earlier", "Now"],
        [...is].flatMap(([name, cell]) => (was.has(name) ? [[name, was.get(name), cell]] : [])),
      )}`,
      `Frames, p50/p90/p99 ms:\n\n${table(
        ["Case", "Earlier", "Now"],
        frameRows(now).flatMap((cells) => {
          const old = frameRows(before).find((each) => each[0] === cells[0]);
          return old ? [[cells[0], old[3], cells[3]]] : [];
        }),
      )}`,
    );
  }
  return `${parts.join("\n\n")}\n`;
}

const dir = NodePath.resolve(arg("dir"));
const text = report(dir, arg("earlier", ""), arg("trace-processor", ""));
NodeFS.writeFileSync(NodePath.join(dir, "report.md"), text);
console.log(text);
