// oxlint-disable effecttsgo/node-builtin-import -- host-side unit tests for the Android benchmark harness.
import * as NodeAssert from "node:assert/strict";
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodeOS from "node:os";
import * as NodePath from "node:path";
import * as NodeTest from "node:test";

import { buildDexMetadataForApk, buildStoredZip, inspectApkProfile } from "./apk-profile.ts";
import {
  evaluateContinuousGate,
  evaluatePercentGate,
  generateReport,
  type Sample,
} from "./report.ts";

NodeTest.test("apk-profile inspects DEX layout and builds a valid .dm archive", () => {
  const dir = NodeFS.mkdtempSync(NodePath.join(NodeOS.tmpdir(), "perf-apk-prof-"));
  try {
    const apkPath = NodePath.join(dir, "sample.apk");
    const fakeProf = Buffer.from("PRO\x00015\x00payload-bytes");
    const fakeProfm = Buffer.from("PRM\x00002\x00meta-bytes");
    NodeFS.writeFileSync(
      apkPath,
      buildStoredZip([
        { name: "classes.dex", data: Buffer.alloc(120_000, 1) },
        { name: "classes2.dex", data: Buffer.alloc(180_000, 2) },
        { name: "assets/dexopt/baseline.prof", data: fakeProf },
        { name: "assets/dexopt/baseline.profm", data: fakeProfm },
      ]),
    );
    const info = inspectApkProfile(apkPath);
    NodeAssert.equal(info.dexFiles.length, 2);
    NodeAssert.equal(info.startupDexBytes, 120_000);
    NodeAssert.equal(info.totalDexBytes, 300_000);
    NodeAssert.equal(info.hasBaselineProfile, true);
    NodeAssert.equal(info.baselineProfBytes, fakeProf.length);

    const dmPath = buildDexMetadataForApk(apkPath, NodePath.join(dir, "dm"));
    NodeAssert.ok(dmPath);
    NodeAssert.equal(NodePath.basename(dmPath), "sample.dm");
    const check = NodeChildProcess.spawnSync("unzip", ["-t", dmPath], { encoding: "utf8" });
    NodeAssert.equal(check.status, 0, check.stderr + check.stdout);
    NodeAssert.match(check.stdout, /primary\.prof/);
    NodeAssert.match(check.stdout, /primary\.profm/);
  } finally {
    NodeFS.rmSync(dir, { recursive: true, force: true });
  }
});

NodeTest.test("apk-profile returns null .dm when APK has no baseline profile", () => {
  const dir = NodeFS.mkdtempSync(NodePath.join(NodeOS.tmpdir(), "perf-apk-noprof-"));
  try {
    const apkPath = NodePath.join(dir, "plain.apk");
    NodeFS.writeFileSync(
      apkPath,
      buildStoredZip([{ name: "classes.dex", data: Buffer.alloc(4096) }]),
    );
    const info = inspectApkProfile(apkPath);
    NodeAssert.equal(info.hasBaselineProfile, false);
    NodeAssert.equal(buildDexMetadataForApk(apkPath, dir), null);
  } finally {
    NodeFS.rmSync(dir, { recursive: true, force: true });
  }
});

NodeTest.test(
  "continuous gate passes A/A with tiny jitter and fails loudly on real regression",
  () => {
    const aa = evaluateContinuousGate({
      row: "8",
      metric: "Reopen cached",
      unit: "ms",
      baseRounds: [24, 24, 24],
      candRounds: [25, 25, 25],
      absCap: 40,
    });
    NodeAssert.equal(aa.status, "PASS");

    const regressed = evaluateContinuousGate({
      row: "8",
      metric: "Cold start",
      unit: "ms",
      baseRounds: [200, 202, 201],
      candRounds: [215, 216, 217],
    });
    NodeAssert.equal(regressed.status, "FAIL");

    const capBreach = evaluateContinuousGate({
      row: "8",
      metric: "Reopen cached",
      unit: "ms",
      baseRounds: [39, 40, 39],
      candRounds: [41, 41, 41],
      absCap: 40,
    });
    NodeAssert.equal(capBreach.status, "FAIL");
  },
);

NodeTest.test("percent gate passes A/A and catches real frame-miss regressions", () => {
  NodeAssert.equal(
    evaluatePercentGate({
      row: "11",
      metric: "Fling >8.3 ms",
      baseRounds: [2.0, 2.1, 2.0],
      candRounds: [2.3, 2.2, 2.3],
    }).status,
    "PASS",
  );
  NodeAssert.equal(
    evaluatePercentGate({
      row: "11",
      metric: "Fling >8.3 ms",
      baseRounds: [2.0, 2.1, 2.0],
      candRounds: [3.2, 3.3, 3.1],
    }).status,
    "FAIL",
  );
});

NodeTest.test("report uses pss3000Kb fallback and prints DEX/compile/PSS breakdown tables", () => {
  const dir = NodeFS.mkdtempSync(NodePath.join(NodeOS.tmpdir(), "perf-report-"));
  try {
    for (const round of [1, 2, 3]) {
      for (const label of ["native-base", "native-candidate"]) {
        const chunk = NodePath.join(dir, `round-${round}`, label);
        NodeFS.mkdirSync(chunk, { recursive: true });
        const sample: Sample = {
          label,
          round,
          case: "cold_list",
          rep: 1,
          ok: true,
          visualCompleteMs: label === "native-base" ? 200 : 185,
          amTotalTimeMs: 140,
          reportFullyDrawnMs: 170,
        };
        NodeFS.writeFileSync(NodePath.join(chunk, "samples.jsonl"), `${JSON.stringify(sample)}\n`);
        NodeFS.writeFileSync(
          NodePath.join(chunk, "meta.json"),
          JSON.stringify({
            label,
            round,
            startedAt: "2026-12-21T00:00:00Z",
            finishedAt: "2026-12-21T00:05:00Z",
            device: { model: "OnePlus 13R" },
            verified120Hz: true,
            activeRefreshRateHz: 120,
            pssIdleKb: [32 * 1024],
            pssIdleDetail: [
              {
                totalKb: 32 * 1024,
                javaHeapKb: 5 * 1024,
                nativeHeapKb: 10 * 1024,
                codeKb: 12 * 1024,
                graphicsKb: 2 * 1024,
              },
            ],
            pss3000Kb: 35 * 1024,
            install: {
              apkBytes: 3_360_000,
              dexFiles: [
                { name: "classes.dex", bytes: 1_540_000 },
                { name: "classes2.dex", bytes: 1_680_000 },
              ],
              startupDexBytes: 1_540_000,
              totalDexBytes: 3_220_000,
              hasBaselineProfile: true,
              profileInstallMethod: "dm-install-multiple",
              compileMode: "speed-profile",
              compile: "Success",
              compileMs: 1200,
              dexopt: "arm64: [status=speed-profile] [reason=cmdline]",
            },
          }),
        );
      }
    }
    const { markdown, gateSummary } = generateReport({
      dir,
      outPath: NodePath.join(dir, "results.md"),
      baseLabel: "native-base",
      candLabel: "native-candidate",
      target: "phone",
    });
    const pss3000Row = gateSummary!.rows.find((r) => r.metric === "PSS 3,000-msg thread open");
    NodeAssert.ok(pss3000Row);
    NodeAssert.equal(pss3000Row.status, "PASS");
    NodeAssert.equal(pss3000Row.candMedian, 35);
    NodeAssert.match(markdown, /Idle PSS breakdown/);
    NodeAssert.match(markdown, /APK, DEX layout, and ART compile mode/);
    NodeAssert.match(markdown, /speed-profile/);
    NodeAssert.match(markdown, /1504 KB/);
  } finally {
    NodeFS.rmSync(dir, { recursive: true, force: true });
  }
});
