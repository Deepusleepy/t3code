import * as NodeAssert from "node:assert/strict";
import * as NodeTest from "node:test";

import { listTimeToCurrent, markName, skippedFrames, threadTimeToCurrent } from "./current.ts";
import { report, spread, verdict } from "./phone-hour-report.ts";

let frame = 0;
const line = (atMs: number, text: string) => ({
  atUs: atMs * 1000,
  text: `77 78 I T3Perf  : ${text}`,
});
const drew = (atMs: number, status: string, texts: ReadonlyArray<string>) => {
  frame += 1;
  const what = `frame=${frame} thread=t revision=${frame} status=${status} rows=2`;
  const held = texts
    .map((text) => `${markName(text[0]!)}:${text.length}:${markName(text)}`)
    .join(",");
  return [
    line(atMs, `thread_drawn ${what}`),
    line(atMs + 9, `thread_rows ${what} messages=${held}`),
  ];
};
/** A message is named by the first letter of its text. */
const onHost = (texts: ReadonlyArray<string>) =>
  texts.map((text) => ({
    id: text[0]!,
    length: text.length,
    digest: markName(text),
    stands: true,
  }));
const HOST = ["a one", "b two", "c three", "d four"];
const judge = (lines: ReturnType<typeof drew>, visibleMs = 100) =>
  threadTimeToCurrent(lines, "t", {
    startUs: 100_000,
    visibleUs: visibleMs * 1000,
    endUs: 1_000_000,
    atStart: onHost(HOST),
    atEnd: onHost(HOST),
  });

NodeTest.test("marks name strings the way Java hashes them", () => {
  NodeAssert.equal(markName("hello"), "5e918d2");
  NodeAssert.equal(markName("polygenelubricants"), "80000000");
});

NodeTest.test(
  "the clock stops at the first current frame that is exactly what the host has",
  () => {
    const time = judge([
      ...drew(120, "Syncing", HOST.slice(0, 2)),
      ...drew(150, "Syncing", HOST),
      ...drew(180, "Current", HOST.slice(2)),
    ]);
    NodeAssert.deepEqual(time, {
      ok: true,
      currentMs: 80,
      wronglyCurrentMs: 0,
      checked: 2,
      skippedFrames: 0,
    });
  },
);

const WRONG: ReadonlyArray<readonly [string, ReadonlyArray<string>]> = [
  ["old order", ["a one", "c three", "b two", "d four"]],
  ["one missing in between", ["a one", "b two", "d four"]],
  ["the newest one missing", ["a one", "b two", "c three"]],
  ["the same length but other text", ["a one", "b two", "c three", "d four".replace("u", "a")]],
  ["cut short", ["a one", "b two", "c three", "d fo"]],
  ["one the host does not have", [...HOST, "x ghost"]],
  ["one twice", ["a one", "b two", "c three", "c three", "d four"]],
  ["only half of the last turn", ["d four"]],
  ["nothing", []],
];
for (const [name, texts] of WRONG)
  NodeTest.test(`${name} neither stops the clock nor passes at the end`, () => {
    const late = judge([...drew(120, "Current", texts), ...drew(400, "Current", HOST)]);
    NodeAssert.equal(late.currentMs, 300);
    NodeAssert.equal(late.wronglyCurrentMs, 280);
    const end = judge([...drew(120, "Current", HOST), ...drew(200, "Current", texts)]);
    NodeAssert.equal(end.ok, false);
    NodeAssert.equal(judge(drew(120, "Current", texts)).ok, false);
  });

NodeTest.test("a stale screen carried over counts from when the app was on screen again", () => {
  const time = judge(
    [...drew(20, "Current", HOST.slice(0, 2)), ...drew(400, "Current", HOST)],
    150,
  );
  NodeAssert.equal(time.currentMs, 300);
  NodeAssert.equal(time.wronglyCurrentMs, 250);
});

NodeTest.test("a screen that was right before the clock started measures nothing", () => {
  NodeAssert.equal(judge(drew(20, "Current", HOST)).ok, false);
});

NodeTest.test(
  "a frame without its record is counted, and hides how long a screen was wrong",
  () => {
    const [first, second, third] = [
      drew(120, "Current", HOST.slice(0, 2)),
      drew(200, "Current", HOST),
      drew(300, "Current", HOST),
    ];
    const hole = [...first, ...third];
    NodeAssert.equal(skippedFrames(hole), 1);
    NodeAssert.equal(judge(hole).wronglyCurrentMs, null);
    NodeAssert.equal(skippedFrames([...first, second[0]!]), 1);
    NodeAssert.equal(skippedFrames([...first, ...second, ...third]), 0);
  },
);

const listed = (atMs: number, rows: ReadonlyArray<readonly [string, string]>) => {
  frame += 1;
  const what = `frame=${frame} revision=${frame} rows=${rows.length}`;
  const held = rows.map(([id, title]) => `${markName(id)}:${markName(title)}:Idle`).join(",");
  return [line(atMs, `list_drawn ${what}`), line(atMs + 5, `list_rows ${what} threads=${held}`)];
};
const RIGHT = [
  ["x", "X"],
  ["y", "Changed"],
  ["old", "Old"],
] as const;
const LISTS: ReadonlyArray<readonly [string, ReadonlyArray<readonly [string, string]>]> = [
  ["a changed thread below", [RIGHT[0], RIGHT[2], RIGHT[1]]],
  ["the old title", [RIGHT[0], ["y", "Y"], RIGHT[2]]],
  ["another wrong title", [RIGHT[0], RIGHT[1], ["old", "Older"]]],
  ["a changed thread missing", [RIGHT[1], RIGHT[2]]],
  ["a thread twice", [RIGHT[0], RIGHT[1], RIGHT[0]]],
  ["too few rows", [RIGHT[0]]],
];
for (const [name, rows] of LISTS)
  NodeTest.test(`a list with ${name} neither stops the clock nor passes at the end`, () => {
    const truth = {
      changed: ["x", "y"],
      renamed: { id: "y", title: "Changed" },
      titles: new Map<string, string>(RIGHT),
    };
    const late = listTimeToCurrent([...listed(110, rows), ...listed(170, RIGHT)], 100_000, truth);
    NodeAssert.equal(late.ok, true);
    NodeAssert.equal(late.currentMs, 70);
    NodeAssert.equal(late.checked, 3);
    NodeAssert.equal(late.wronglyCurrentMs, null);
    const end = listTimeToCurrent([...listed(110, RIGHT), ...listed(170, rows)], 100_000, truth);
    NodeAssert.equal(end.ok, false);
  });

const PLAN = { cases: [{ name: "return_5s", reps: 2 }] };
const result = (rep: number, ok: boolean) => ({
  case: "return_5s",
  rep,
  ok,
  currentMs: 40,
  wronglyCurrentMs: null,
  ...(ok ? {} : { reason: "never right" }),
});
NodeTest.test("a run is all correct only when every planned result is there and right", () => {
  NodeAssert.equal(verdict(PLAN, [result(1, true), result(2, true)]).complete, true);
  for (const wrong of [[], [result(1, true)], [result(1, true), result(2, false)]]) {
    NodeAssert.equal(verdict(PLAN, wrong).complete, false);
    NodeAssert.doesNotMatch(report(PLAN, wrong), /all are correct/);
  }
  NodeAssert.match(report(PLAN, [result(1, true), result(2, true)]), /not measured/);
});

NodeTest.test("a few samples are shown as they are, and an even number has a middle", () => {
  NodeAssert.equal(spread([]), "-");
  NodeAssert.equal(spread([null]), "-", "a missing time is not a zero");
  NodeAssert.equal(spread([40, 90]), "40 and 90 (n=2)");
  NodeAssert.equal(spread([1, 9, 3, 5]), "4, worst 9 (n=4)");
});
