// Node / node --jitless reference for the startup measurement: runs startupPrelude.js unchanged
// with a hermescli shim, so loadHBC(bytes) becomes vm.runInThisContext(<minified JS bundle>).
// The JS source is the same `expo export` (production, minified, no bytecode) bundle that
// minified-js-hermesc-O compiles. Compile time is inside evalMs here (Hermes loads bytecode).
// Usage: node [--jitless] startupNode.cjs <bundle.js> <expo-config.json> [appRegistryId]
"use strict";
const fs = require("node:fs");
const vm = require("node:vm");
const path = require("node:path");
const [bundle, configPath, appRegistryId] = process.argv.slice(2);
const write = (s) => fs.writeSync(1, s + "\n");
globalThis.print = write;
// Captured before the bundle runs: RN replaces globalThis.performance during evaluation.
const { performance: perf } = require("node:perf_hooks");
const pnow = perf.now.bind(perf);
globalThis.__hrnow = () => pnow();
globalThis.__BUNDLE_PATH = bundle;
globalThis.__EXPO_CONFIG = JSON.parse(fs.readFileSync(configPath, "utf8"));
globalThis.__APPREGISTRY_ID = appRegistryId ? Number(appRegistryId) : 347;
globalThis.hermescli = {
  loadFile: (p) => fs.readFileSync(p, "utf8"),
  loadHBC: (src) => vm.runInThisContext(src, { filename: path.basename(bundle) }),
};
vm.runInThisContext(fs.readFileSync(path.join(__dirname, "startupPrelude.js"), "utf8"), { filename: "startupPrelude.js" });
process.exit(0); // timers the bundle starts would keep node alive; the measurement above is synchronous
