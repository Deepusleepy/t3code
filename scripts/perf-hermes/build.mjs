// esbuild driver. Usage: node build.mjs <entry.ts> <out.js> [node|hermes]
// Resolves workspace packages through apps/mobile's and client-runtime's node_modules, like the app.
import { build } from "../../node_modules/.pnpm/esbuild@0.28.2/node_modules/esbuild/lib/main.js";
import path from "node:path";
import { fileURLToPath } from "node:url";
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const [entry, outfile, target = "hermes"] = process.argv.slice(2);
await build({
  entryPoints: [entry],
  outfile,
  bundle: true,
  minify: target === "hermes",
  platform: target === "node" ? "node" : "neutral",
  format: target === "node" ? "esm" : "iife",
  // Hermes V1 parses ES2020-ish syntax; keep classes/generators/async native.
  target: target === "node" ? "node22" : "es2019",
  mainFields: ["react-native", "module", "main"],
  conditions: target === "node" ? ["import", "node"] : ["react-native", "import", "default"],
  nodePaths: [
    path.join(root, "apps/mobile/node_modules"),
    path.join(root, "packages/client-runtime/node_modules"),
    path.join(root, "packages/shared/node_modules"),
    path.join(root, "node_modules"),
  ],
  define: { "process.env.NODE_ENV": '"production"' },
  logLevel: "warning",
  legalComments: "none",
});
