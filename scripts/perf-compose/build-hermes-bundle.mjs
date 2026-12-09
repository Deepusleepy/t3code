// Builds apps/perf-compose's headless-Hermes bundle: esbuild (minified, like a release Metro
// bundle) then hermesc -O to bytecode. Usage: node build-hermes-bundle.mjs <hermesc> <out.hbc>
import { build } from "esbuild";
import { execFileSync } from "node:child_process";
import { readFileSync, writeFileSync, statSync, mkdirSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "../..");
const [hermesc, out] = process.argv.slice(2);
const tmp = path.join(root, "apps/perf-compose/build/hermes");
mkdirSync(tmp, { recursive: true });
const js = path.join(tmp, "t3-core.js");
await build({
  entryPoints: [path.join(here, "hermes-entry.ts")],
  outfile: js,
  bundle: true,
  minify: true,
  format: "iife",
  platform: "neutral",
  target: "es2019",
  mainFields: ["react-native", "module", "main"],
  conditions: ["react-native", "import", "default"],
  nodePaths: [
    path.join(root, "packages/client-runtime/node_modules"),
    path.join(root, "packages/contracts/node_modules"),
    path.join(root, "packages/shared/node_modules"),
    path.join(root, "node_modules"),
  ],
  define: { "process.env.NODE_ENV": '"production"' },
  banner: { js: readFileSync(path.join(here, "prelude.js"), "utf8") },
  legalComments: "none",
  logLevel: "error",
});
mkdirSync(path.dirname(out), { recursive: true });
execFileSync(hermesc, ["-w", "-emit-binary", "-O", "-out", out, js], { stdio: "inherit" });
console.log(JSON.stringify({ jsBytes: statSync(js).size, hbcBytes: statSync(out).size }));
