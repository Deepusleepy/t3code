// Reference only: md4c (the enriched-markdown fork's own C++ parser, its web WASM build) in node/V8.
// Native md4c on a phone is NOT measured; this is md4c compiled to WASM, plus the web build's
// AST -> JSON serialization and our JSON.parse, so it overstates the parser itself.
import path from "node:path";
import fs from "node:fs";
import { pathToFileURL } from "node:url";
const [wasmJs, mdFile] = process.argv.slice(2);
const md = fs.readFileSync(mdFile, "utf8");
const create = (await import(pathToFileURL(path.resolve(wasmJs)).href)).default;
const mod = await create();
const parse = mod.cwrap("parseMarkdown", "string", Array(11).fill("number").map((_, i) => (i === 0 ? "string" : "number")));
const run = (text) => JSON.parse(parse(text, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1));
const now = () => performance.now();
const CHUNK = 50;
const stream = () => {
  const times = [];
  for (let end = CHUNK; ; end += CHUNK) {
    const text = md.slice(0, Math.min(end, md.length));
    const t = now();
    run(text);
    times.push(now() - t);
    if (end >= md.length) break;
  }
  return times;
};
const stats = (xs) => {
  const s = [...xs].sort((a, b) => a - b);
  return { n: s.length, median: s[Math.floor(s.length / 2)], p90: s[Math.ceil(0.9 * s.length) - 1], min: s[0], max: s[s.length - 1] };
};
const around = (times, target) => {
  const xs = times.filter((_, i) => Math.abs(Math.min((i + 1) * CHUNK, md.length) - target) <= 250);
  return xs.reduce((a, b) => a + b, 0) / xs.length;
};
const sum = (xs) => xs.reduce((a, b) => a + b, 0);
const cold = stream();
stream();
const passes = Array.from({ length: 20 }, stream);
const res = { name: "md4cWasm.parseAndJson", engine: process.execArgv.join(" ") || "node", coldStreamTotalMs: sum(cold), streamTotalMs: stats(passes.map(sum)), perUpdate: {} };
for (const t of [2000, 10000, 20000]) res.perUpdate[`${t / 1000}KB`] = { coldMs: around(cold, t), warm: stats(passes.map((p) => around(p, t))) };
console.log("RESULT " + JSON.stringify(res));
