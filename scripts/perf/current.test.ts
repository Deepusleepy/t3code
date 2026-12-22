import * as NodeAssert from "node:assert/strict";
import * as NodeTest from "node:test";

import {
  listFrames,
  listTimeToCurrent,
  markName,
  threadFrames,
  threadTimeToCurrent,
} from "./current.ts";

const drew = (
  atMs: number,
  revision: number,
  status: string,
  messages: Array<[string, number]>,
) => [
  {
    atUs: atMs * 1000,
    text: `1 1 I T3Perf  : thread_drawn thread=t revision=${revision} status=${status}`,
  },
  {
    atUs: atMs * 1000 + 9_000,
    text: `1 1 I T3Perf  : thread_rows thread=t revision=${revision} status=${status} rows=2 messages=${messages.map(([id, length]) => `${markName(id)}:${length}`).join(",")}`,
  },
];
const stands = (id: string, length: number) => ({ id, length, stands: true });
const judge = (lines: ReturnType<typeof drew>, end = [stands("a", 5), stands("b", 9)]) =>
  threadTimeToCurrent(threadFrames(lines, "t"), 100_000, [stands("a", 5), stands("b", 9)], end);

NodeTest.test("marks name strings the way Java hashes them", () => {
  NodeAssert.equal(markName("hello"), "5e918d2");
  NodeAssert.equal(markName("polygenelubricants"), "80000000");
});

NodeTest.test("current is the first drawn frame that holds everything the host had", () => {
  const time = judge([
    ...drew(120, 1, "Syncing", [["a", 5]]),
    ...drew(150, 2, "Syncing", [
      ["a", 5],
      ["b", 9],
    ]),
    ...drew(180, 3, "Current", [
      ["a", 5],
      ["b", 9],
    ]),
  ]);
  NodeAssert.deepEqual(time, { ok: true, currentMs: 80, wronglyCurrentMs: 0 });
});

NodeTest.test(
  "a screen that says current while it is behind is reported and never counted early",
  () => {
    const time = judge([
      ...drew(120, 1, "Current", [["a", 5]]),
      ...drew(400, 2, "Current", [
        ["a", 5],
        ["b", 9],
      ]),
    ]);
    NodeAssert.deepEqual(time, { ok: true, currentMs: 300, wronglyCurrentMs: 280 });
  },
);

NodeTest.test("a wrong or incomplete last screen fails however fast it was", () => {
  const right = drew(120, 1, "Current", [
    ["a", 5],
    ["b", 9],
  ]);
  const failed = (messages: Array<[string, number]>) =>
    judge([...right, ...drew(200, 2, "Current", messages)]).ok === false;
  NodeAssert.ok(failed([["a", 5]]), "missing");
  NodeAssert.ok(
    failed([
      ["a", 5],
      ["b", 4],
    ]),
    "cut short",
  );
  NodeAssert.ok(
    failed([
      ["a", 5],
      ["b", 9],
      ["ghost", 3],
    ]),
    "not on the host",
  );
  NodeAssert.ok(
    failed([
      ["b", 9],
      ["a", 5],
    ]),
    "out of order",
  );
  NodeAssert.equal(judge(drew(120, 1, "Current", [["a", 5]])).ok, false, "never current");
});

NodeTest.test(
  "a chat that opens with its newest turn owes no older ones, but nothing in between",
  () => {
    const host = ["a", "b", "c", "d", "e", "f"].map((id) => stands(id, 5));
    const shown = (ids: string) =>
      threadTimeToCurrent(
        threadFrames(
          drew(
            120,
            1,
            "Current",
            [...ids].map((id) => [id, 5]),
          ),
          "t",
        ),
        100_000,
        host,
        host,
      ).ok;
    NodeAssert.ok(shown("ef"));
    NodeAssert.ok(shown("cdef"));
    NodeAssert.equal(shown("cdf"), false);
    NodeAssert.equal(shown("f"), false);
    NodeAssert.equal(shown("abcd"), false);
  },
);

NodeTest.test("a list is current once every changed thread is on top with its new title", () => {
  const list = (atMs: number, revision: number, rows: Array<[string, string]>) => [
    { atUs: atMs * 1000, text: `T3Perf: list_drawn revision=${revision} rows=3` },
    {
      atUs: atMs * 1000 + 5_000,
      text: `T3Perf: list_rows revision=${revision} threads=${rows.map(([id, title]) => `${markName(id)}:${markName(title)}:Idle`).join(",")}`,
    },
  ];
  const frames = listFrames([
    ...list(110, 1, [
      ["old", "Old"],
      ["x", "X"],
      ["y", "Y"],
    ]),
    ...list(130, 2, [
      ["x", "X"],
      ["y", "Y"],
      ["old", "Old"],
    ]),
    ...list(170, 3, [
      ["x", "X"],
      ["y", "Changed"],
      ["old", "Old"],
    ]),
  ]);
  const truth = { changed: ["x", "y"], renamed: { id: "y", title: "Changed" } };
  NodeAssert.deepEqual(listTimeToCurrent(frames, 100_000, truth), {
    ok: true,
    currentMs: 70,
    wronglyCurrentMs: 0,
  });
  NodeAssert.equal(listTimeToCurrent(frames.slice(0, 2), 100_000, truth).ok, false);
});
