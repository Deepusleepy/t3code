import argparse
import glob
import json
import math
import os
import re
import shutil
import statistics as st
import subprocess
import sys
import tempfile
import time
import urllib.parse
import zipfile
from pathlib import Path

COLS = (
    "fp live rx tx decoded tcp rpcs streams acks configRpcs configTx configRx "
    "flagTx visits sqlReads sqlWrites sqlTxns sqlMs draftReads draftWrites alloc "
    "configDecoded rxHeaders fpCpu liveCpu probeUs gcCount gcMs probeSpread"
).split()

GATED_SCENARIOS = [
    "S1_cold_start_noop",
    "S2_cold_start_delta10",
    "S3_cold_start_snapshot",
    "S4a_open_heavy_touch80ms",
    "S4b_open_heavy_instant",
    "S5_open_cached_untouched",
    "S6_open_stale_replay",
    "S7_open_stale_snapshot",
    "S8_load_older_history",
    "S9_bg_6s_fg_resume",
    "S10_tap_top_after_600ms",
]
GATED_SET = set(GATED_SCENARIOS)
PROFILES = ["wifi-lan", "wifi-lan+host", "wan-relay+host"]
T95 = {1: 6.314, 2: 2.920, 3: 2.353, 4: 2.132, 5: 2.015, 6: 1.943, 7: 1.895, 8: 1.860, 9: 1.833}

INIT_GRADLE = """
gradle.projectsEvaluated {
  def core = rootProject.findProject(':core')
  if (core != null) {
    def cp = core.tasks.named('jvmTest').get().classpath
    def outFile = new File(core.layout.buildDirectory.asFile.get(), 'bench-classpath.txt')
    core.tasks.register('exportBenchClasspath') {
      dependsOn 'jvmTestClasses'
      doLast {
        outFile.parentFile.mkdirs()
        outFile.text = cp.files.collect { it.absolutePath }.join('\\n')
      }
    }
  }
}
"""

RUNNER_JAVA = """
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;

public final class BenchRunner {
  private static volatile long sink = 0L;

  private static double cpuProbeUs() {
    long t0 = System.nanoTime();
    long x = 123456789L;
    for (int i = 0; i < 200_000; i++) x = x * 6364136223846793005L + 1442695040888963407L;
    sink ^= x;
    return (System.nanoTime() - t0) / 1_000.0;
  }

  private static double steadyProbeUs() {
    cpuProbeUs();
    return cpuProbeUs();
  }

  private static double[] threePoolProbe(ExecutorService ioPool) throws Exception {
    double m = steadyProbeUs();
    double d = ForkJoinPool.commonPool().submit(BenchRunner::steadyProbeUs).get();
    double io = ioPool.submit(BenchRunner::steadyProbeUs).get();
    double max = Math.max(m, Math.max(d, io));
    double min = Math.max(1.0, Math.min(m, Math.min(d, io)));
    return new double[] { max, max / min, m, d, io };
  }

  public static void main(String[] args) throws Exception {
    String logPath = args[0];
    PrintStream ctrl = System.out;
    PrintStream log = new PrintStream(new FileOutputStream(new File(logPath), true), true, "UTF-8");
    System.setOut(log);
    System.setErr(log);
    ExecutorService ioPool = Executors.newSingleThreadExecutor(r -> new Thread(r, "bench-probe-io"));
    try {
      for (int i = 0; i < 20; i++) threePoolProbe(ioPool);
      Class<?> cls = Class.forName("dev.deepu.fast.core.bench.SyncBenchmarkTest");
      ctrl.println("READY");
      BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
      String line;
      while ((line = in.readLine()) != null) {
        line = line.trim();
        if (line.equals("QUIT")) break;
        if (!line.startsWith("RUN ")) continue;
        String[] parts = line.split(" ");
        String probeOut = parts[1];
        String skipWarmup = parts.length > 2 ? parts[2] : "false";
        System.setProperty("fast.benchSkipWarmup", skipWarmup);
        try {
          double[] before = threePoolProbe(ioPool);
          Object instance = cls.getDeclaredConstructor().newInstance();
          cls.getMethod("measureSyncEndToEnd").invoke(instance);
          double[] after = threePoolProbe(ioPool);
          double combinedMax = Math.max(before[0], after[0]);
          double combinedMin = Math.max(
              1.0,
              Math.min(
                  Math.min(before[2], Math.min(before[3], before[4])),
                  Math.min(after[2], Math.min(after[3], after[4]))));
          try (FileWriter fw = new FileWriter(new File(probeOut))) {
            fw.write(String.format(
                "{\\"beforeUs\\":%.3f,\\"beforeSpread\\":%.4f,\\"afterUs\\":%.3f,\\"afterSpread\\":%.4f,\\"maxUs\\":%.3f,\\"spread\\":%.4f}\\n",
                before[0], before[1], after[0], after[1], combinedMax, combinedMax / combinedMin));
          }
          log.flush();
          ctrl.println("OK");
        } catch (Throwable t) {
          t.printStackTrace(log);
          log.flush();
          ctrl.println("ERR " + t.getClass().getName() + ": " + t.getMessage());
        }
      }
    } finally {
      ioPool.shutdownNow();
      log.close();
    }
  }
}
"""


PACER_C = """
#include <pthread/qos.h>
#include <signal.h>
#include <stdint.h>
#include <unistd.h>
static volatile sig_atomic_t stop = 0;
static void on_sig(int sig) { (void)sig; stop = 1; }
int main(void) {
  pid_t parent = getppid();
  signal(SIGTERM, on_sig);
  signal(SIGINT, on_sig);
  pthread_set_qos_class_self_np(QOS_CLASS_USER_INTERACTIVE, 0);
  uint64_t x = 1;
  while (!stop) {
    for (int i = 0; i < 4000000; i++) x = x * 6364136223846793005ULL + 1442695040888963407ULL;
    if (getppid() != parent) break;
  }
  return (int)(x & 1);
}
"""


def compile_pacer(cache_dir: Path) -> Path | None:
    if sys.platform != "darwin" or shutil.which("cc") is None:
        return None
    pacer_dir = cache_dir / "runner-classes"
    pacer_dir.mkdir(parents=True, exist_ok=True)
    src = pacer_dir / "pcore_pacer.c"
    exe = pacer_dir / "pcore_pacer"
    if not exe.is_file() or not src.is_file() or src.read_text() != PACER_C:
        src.write_text(PACER_C)
        subprocess.check_call(["cc", "-O2", str(src), "-o", str(exe)])
    return exe


def start_pacer(mode: str, cache_dir: Path) -> subprocess.Popen | None:
    if mode == "off":
        return None
    exe = compile_pacer(cache_dir)
    if exe is None:
        if mode == "on":
            raise RuntimeError("pcore pacer requires macOS with cc")
        return None
    proc = subprocess.Popen([str(exe)], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(0.15)
    return proc


def stop_pacer(proc: subprocess.Popen | None) -> None:
    if proc is None:
        return
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)


def java_bin(tool: str) -> str:
    home = os.environ.get("JAVA_HOME", "/opt/homebrew/opt/openjdk@17")
    p = Path(home) / "bin" / tool
    return str(p) if p.exists() else tool


def repo_root() -> Path:
    script = Path(__file__).resolve()
    out = subprocess.check_output(["git", "-C", str(script.parent), "rev-parse", "--show-toplevel"], text=True).strip()
    return Path(out)


def wrap_manifest_header(name: str, value: str) -> str:
    line = f"{name}: {value}"
    chunks = []
    while len(line.encode("utf-8")) > 70:
        cut = 70
        while len(line[:cut].encode("utf-8")) > 70:
            cut -= 1
        chunks.append(line[:cut])
        line = " " + line[cut:]
    chunks.append(line)
    return "\r\n".join(chunks) + "\r\n"


def pack_bench_jar(worktree_root: Path, cp_file: Path, dest_jar: Path, commit_sha: str) -> None:
    entries = [line.strip() for line in cp_file.read_text().splitlines() if line.strip()]
    wt_prefix = str(worktree_root.resolve()) + os.sep
    dest_jar.parent.mkdir(parents=True, exist_ok=True)
    tmp_jar = dest_jar.with_suffix(".jar.tmp")
    seen = set()
    external_urls = []
    has_old_client = False

    def add_bytes(zf: zipfile.ZipFile, arcname: str, data: bytes) -> None:
        nonlocal has_old_client
        if arcname in seen or arcname == "META-INF/MANIFEST.MF":
            return
        if arcname.startswith("META-INF/") and arcname.endswith((".SF", ".DSA", ".RSA")):
            return
        if arcname == "dev/deepu/fast/core/bench/OldBenchClient.class":
            has_old_client = True
        seen.add(arcname)
        zf.writestr(arcname, data)

    with zipfile.ZipFile(tmp_jar, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for raw in entries:
            p = Path(raw).resolve()
            if not p.exists():
                continue
            is_local = str(p).startswith(wt_prefix)
            if p.is_dir():
                for root, _, files in os.walk(p):
                    for fn in sorted(files):
                        fp = Path(root) / fn
                        rel = fp.relative_to(p).as_posix()
                        add_bytes(zf, rel, fp.read_bytes())
            elif is_local and p.suffix == ".jar":
                with zipfile.ZipFile(p, "r") as sub:
                    for info in sub.infolist():
                        if info.is_dir():
                            continue
                        add_bytes(zf, info.filename, sub.read(info.filename))
            elif p.suffix == ".jar":
                external_urls.append("file://" + urllib.parse.quote(str(p)))

        meta = f"commit={commit_sha}\nhasOldClient={'true' if has_old_client else 'false'}\n"
        zf.writestr("META-INF/BENCH-META.properties", meta)
        manifest = "Manifest-Version: 1.0\r\n"
        if external_urls:
            manifest += wrap_manifest_header("Class-Path", " ".join(external_urls))
        manifest += "\r\n"
        zf.writestr("META-INF/MANIFEST.MF", manifest.encode("utf-8"))

    tmp_jar.replace(dest_jar)


def jar_meta(jar_path: Path) -> dict:
    out = {}
    with zipfile.ZipFile(jar_path, "r") as zf:
        if "META-INF/BENCH-META.properties" in zf.namelist():
            for line in zf.read("META-INF/BENCH-META.properties").decode("utf-8").splitlines():
                if "=" in line:
                    k, v = line.split("=", 1)
                    out[k.strip()] = v.strip()
        if "hasOldClient" not in out:
            out["hasOldClient"] = "true" if "dev/deepu/fast/core/bench/OldBenchClient.class" in zf.namelist() else "false"
    return out


def build_from_worktree(wt_root: Path, dest_jar: Path, commit_sha: str, lock_path: str) -> Path:
    android_dir = wt_root / "apps" / "android-native"
    with tempfile.NamedTemporaryFile("w", suffix=".gradle", delete=False) as tf:
        tf.write(INIT_GRADLE)
        init_path = Path(tf.name)
    try:
        cmd = ["lockf", "-k", lock_path, "./gradlew", "-q", "--no-configuration-cache", "--init-script", str(init_path), "-PcoreOnly", ":core:exportBenchClasspath"]
        env = {**os.environ, "JAVA_HOME": os.environ.get("JAVA_HOME", "/opt/homebrew/opt/openjdk@17")}
        print(f"== building bench artifact {commit_sha[:10]} in {wt_root.name}", file=sys.stderr, flush=True)
        subprocess.check_call(cmd, cwd=str(android_dir), env=env)
        cp_file = android_dir / "core" / "build" / "bench-classpath.txt"
        pack_bench_jar(wt_root, cp_file, dest_jar, commit_sha)
        return dest_jar
    finally:
        init_path.unlink(missing_ok=True)


def resolve_artifact(spec: str, root: Path, cache_dir: Path, lock_path: str) -> tuple[Path, bool]:
    p = Path(spec)
    if p.is_file() and p.suffix == ".jar":
        return p.resolve(), False
    if p.is_dir() and (p / "bench.jar").is_file():
        return (p / "bench.jar").resolve(), False
    if spec in (".", "WORKTREE"):
        sha = subprocess.check_output(["git", "-C", str(root), "rev-parse", "HEAD"], text=True).strip()
        dest = cache_dir / f"worktree-{sha[:10]}-{os.getpid()}.jar"
        return build_from_worktree(root, dest, f"{sha}-worktree", lock_path), True

    full_sha = subprocess.check_output(["git", "-C", str(root), "rev-parse", "--verify", f"{spec}^{{commit}}"], text=True).strip()
    cached = cache_dir / f"{full_sha}.jar"
    if cached.is_file():
        print(f"== reusing cached bench artifact {cached.name}", file=sys.stderr, flush=True)
        return cached, False

    sibling = root.parent / f"t3code-bench-{full_sha[:10]}-{os.getpid()}"
    subprocess.check_call(["git", "-C", str(root), "worktree", "add", "--detach", str(sibling), full_sha], stdout=sys.stderr)
    try:
        src_lp = root / "apps" / "android-native" / "local.properties"
        dst_lp = sibling / "apps" / "android-native" / "local.properties"
        if src_lp.is_file() and not dst_lp.exists():
            shutil.copy2(src_lp, dst_lp)
        return build_from_worktree(sibling, cached, full_sha, lock_path), False
    finally:
        subprocess.run(["git", "-C", str(root), "worktree", "remove", "--force", str(sibling)], check=False, stdout=sys.stderr)
        if sibling.exists():
            shutil.rmtree(sibling, ignore_errors=True)
            subprocess.run(["git", "-C", str(root), "worktree", "prune"], check=False, stdout=sys.stderr)


def compile_runner(runner_dir: Path) -> Path:
    runner_dir.mkdir(parents=True, exist_ok=True)
    src = runner_dir / "BenchRunner.java"
    src.write_text(RUNNER_JAVA)
    subprocess.check_call([java_bin("javac"), "-d", str(runner_dir), str(src)])
    return runner_dir


class BenchWorker:
    def __init__(self, tag: str, jar_path: Path, runner_dir: Path, side: str, workdir: Path, log_path: Path):
        self.tag = tag
        self.jar_path = jar_path
        self.side = side
        self.workdir = workdir
        self.log_path = log_path
        workdir.mkdir(parents=True, exist_ok=True)
        cp = f"{jar_path}{os.pathsep}{runner_dir}"
        cmd = [
            java_bin("java"),
            "-Xmx2g",
            f"-Dfast.syncBench={side}",
            "-Dfast.benchRounds=1",
            "-cp",
            cp,
            "BenchRunner",
            str(log_path),
        ]
        self.proc = subprocess.Popen(cmd, cwd=str(workdir), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        ready = self.proc.stdout.readline().strip()
        if ready != "READY":
            err = self.proc.stderr.read()
            raise RuntimeError(f"worker {tag} failed to start (got {ready!r}): {err}")

    def run_attempt(self, probe_json: Path, skip_warmup: bool) -> tuple[Path, dict]:
        bench_dir = self.workdir / "build" / "bench"
        if bench_dir.is_dir():
            for stale in bench_dir.glob("sync-*.txt"):
                stale.unlink(missing_ok=True)
        self.proc.stdin.write(f"RUN {probe_json} {'true' if skip_warmup else 'false'}\n")
        self.proc.stdin.flush()
        resp = self.proc.stdout.readline().strip()
        if resp != "OK":
            tail = "\n".join(self.log_path.read_text().splitlines()[-40:]) if self.log_path.is_file() else ""
            raise RuntimeError(f"bench half failed (tag={self.tag}, side={self.side}, resp={resp!r}):\n{tail}")
        candidates = [bench_dir / f"sync-{self.side}-1.txt", bench_dir / "sync-new-1.txt", bench_dir / "sync-old-1.txt"]
        out_txt = next((c for c in candidates if c.is_file()), None)
        if out_txt is None:
            raise RuntimeError(f"no sync-*-1.txt produced in {bench_dir}")
        return out_txt, json.loads(probe_json.read_text())

    def close(self) -> None:
        if self.proc.poll() is None:
            try:
                self.proc.stdin.write("QUIT\n")
                self.proc.stdin.flush()
                self.proc.wait(timeout=10)
            except Exception:
                self.proc.kill()


def parse_raw_file(path: Path) -> dict[tuple[str, str], dict]:
    rows = {}
    for line in path.read_text().splitlines():
        if not line.startswith("raw\t"):
            continue
        f = line.split("\t")
        prof, name = f[2], f[3]
        raw_vals = [float(x) if x else None for x in f[4:]]
        vals = {k: (raw_vals[i] if i < len(raw_vals) else None) for i, k in enumerate(COLS)}
        rows[(prof, name)] = vals
    return rows


def paired_noise_bound(diffs: list[float]) -> float:
    n = len(diffs)
    if n < 2:
        return 0.0
    sd = sorted(diffs)
    delta = st.median(sd)
    mad = st.median([abs(x - delta) for x in sd])
    sigma = 1.4826 * mad if mad > 0 else st.stdev(sd)
    se = 1.2533 * sigma / math.sqrt(n)
    return T95.get(n - 1, 1.645) * se


def pair_probe_check(
    ro: dict,
    rn: dict,
    rp_ref: dict | None,
    rp_cand: dict | None,
    ratio_max: float,
    spread_max: float,
) -> tuple[bool, float, str]:
    po, pn = ro.get("probeUs"), rn.get("probeUs")
    so, sn = ro.get("probeSpread"), rn.get("probeSpread")

    ref_u = po if po is not None else (rp_ref["maxUs"] if rp_ref else None)
    cand_u = pn if pn is not None else (rp_cand["maxUs"] if rp_cand else None)
    ref_s = so if so is not None else (rp_ref["spread"] if rp_ref else 1.0)
    cand_s = sn if sn is not None else (rp_cand["spread"] if rp_cand else 1.0)
    if ref_u is None or cand_u is None:
        return True, 1.0, "no-probe"
    ratio = max(ref_u, cand_u) / max(1.0, min(ref_u, cand_u))
    ok = ref_s <= spread_max and cand_s <= spread_max and ratio <= ratio_max
    if so is None and rp_ref is not None and rp_ref["spread"] > spread_max:
        ok = False
    if sn is None and rp_cand is not None and rp_cand["spread"] > spread_max:
        ok = False
    return ok, ratio, f"{ref_u:.0f}x{ref_s:.2f}/{cand_u:.0f}x{cand_s:.2f}={ratio:.2f}x"


def evaluate_dir(
    out_dir: Path,
    gate_mode: str,
    probe_ratio_max: float,
    probe_spread_max: float,
    min_matched: int,
) -> tuple[bool, str, dict[tuple[str, str], int]]:
    ref_files = sorted(glob.glob(str(out_dir / "sync-old-*.txt")), key=lambda p: int(re.search(r"-(\d+)\.txt$", p).group(1)))
    cand_files = sorted(glob.glob(str(out_dir / "sync-new-*.txt")), key=lambda p: int(re.search(r"-(\d+)\.txt$", p).group(1)))
    if not ref_files or not cand_files or len(ref_files) != len(cand_files):
        return False, f"RESULT: FAIL\nmissing or unbalanced pair files: ref={len(ref_files)} cand={len(cand_files)}\n", {}

    attempts = len(ref_files)
    ref_runs = [parse_raw_file(Path(p)) for p in ref_files]
    cand_runs = [parse_raw_file(Path(p)) for p in cand_files]
    ref_probes = []
    cand_probes = []
    for idx in range(1, attempts + 1):
        rp = out_dir / f"probe-ref-{idx}.json"
        cp = out_dir / f"probe-cand-{idx}.json"
        ref_probes.append(json.loads(rp.read_text()) if rp.is_file() else None)
        cand_probes.append(json.loads(cp.read_text()) if cp.is_file() else None)

    keys = []
    seen_keys = set()
    for rr in ref_runs:
        for k in rr:
            if k not in seen_keys:
                seen_keys.add(k)
                keys.append(k)

    med = lambda xs: st.median(xs)
    fails, lines, flags, probe_notes = [], [], [], []
    matched_counts: dict[tuple[str, str], int] = {}
    row1b_summary = ""

    for prof, name in keys:
        pairs = []
        for idx in range(attempts):
            ro = ref_runs[idx].get((prof, name))
            rn = cand_runs[idx].get((prof, name))
            if ro is not None and rn is not None:
                pairs.append((idx + 1, ro, rn, ref_probes[idx], cand_probes[idx]))
        if not pairs:
            continue

        o = [p[1] for p in pairs]
        n = [p[2] for p in pairs]
        matched_pairs, rejected = [], []
        for a_idx, ro, rn, rpr, rpc in pairs:
            ok_p, _, desc = pair_probe_check(ro, rn, rpr, rpc, probe_ratio_max, probe_spread_max)
            if ok_p:
                matched_pairs.append((ro, rn, rpr, rpc))
            else:
                rejected.append(f"a{a_idx}({desc})")
        matched_o = [m[0] for m in matched_pairs]
        matched_n = [m[1] for m in matched_pairs]
        matched_counts[(prof, name)] = len(matched_o)
        if rejected:
            probe_notes.append(f"probe  {prof:16} {name:26} matched {len(matched_o)}/{len(pairs)}; rejected: {', '.join(rejected)}")

        is_gated = name in GATED_SET
        if len(matched_o) < min_matched:
            if is_gated or name == "S11_stream_20kb":
                fails.append(f"{prof} {name} probe: insufficient probe-matched pairs {len(matched_o)}/{len(pairs)} (need >= {min_matched})")
            active_pairs = [(p[1], p[2], p[3], p[4]) for p in pairs]
        else:
            active_pairs = matched_pairs
        ot = [m[0] for m in active_pairs]
        nt = [m[1] for m in active_pairs]

        get = lambda rs, k: [r[k] for r in rs if r.get(k) is not None]
        row = []

        def time_gate(k: str) -> None:
            ov, nv = get(ot, k), get(nt, k)
            if not ov or not nv or len(ov) != len(nv):
                return
            om, nm = med(ov), med(nv)
            diffs = [nv[i] - ov[i] for i in range(len(ov))]
            delta = med(diffs)
            allowed_margin = max(0.05 * om, paired_noise_bound(diffs))
            ok = delta <= allowed_margin
            row.append(f"{k} {om:.2f}/{nm:.2f} (d={delta:+.2f}<=+{allowed_margin:.2f}){'' if ok else ' FAIL'}")
            if not ok and is_gated:
                fails.append(f"{prof} {name} {k}: ref {om:.2f} cand {nm:.2f} delta {delta:+.2f} allowed +{allowed_margin:.2f}")

        def count(k: str, allowance: float = 0.0) -> None:
            om, nm = med(get(o, k)), med(get(n, k))
            ok = nm <= om + allowance
            row.append(f"{k} {om:g}/{nm:g}{'' if ok else ' FAIL'}")
            if not ok and is_gated:
                fails.append(f"{prof} {name} {k}: ref {om:g} cand {nm:g} allowance {allowance:g}")

        for k in ("fp", "live", "sqlMs"):
            time_gate(k)
        for ck in ("fpCpu", "liveCpu"):
            ov, nv = get(ot, ck), get(nt, ck)
            if ov and nv:
                row.append(f"{ck} {med(ov):.2f}/{med(nv):.2f}")
        po = [m[0]["probeUs"] if m[0].get("probeUs") is not None else (m[2]["maxUs"] if m[2] else 0.0) for m in active_pairs]
        pn = [m[1]["probeUs"] if m[1].get("probeUs") is not None else (m[3]["maxUs"] if m[3] else 0.0) for m in active_pairs]
        if po and pn:
            row.append(f"pairs {len(matched_o)}/{len(pairs)} probe {med(po):.0f}/{med(pn):.0f}us")

        def exact(k: str, label: str, minus: list[str]) -> None:
            om = med(get(o, k))
            nm = med([r[k] - sum((r.get(m) or 0.0) for m in minus) for r in n])
            ok = nm <= om
            row.append(f"{label} {om:g}/{nm:g}{'' if ok else ' FAIL'}")
            if not ok and is_gated:
                fails.append(f"{prof} {name} {label}: ref {om:g} cand {nm:g}")

        count("tcp")
        if gate_mode == "old-vs-new":
            exact("rpcs", "rpcs-config", ["configRpcs"])
        else:
            count("rpcs")
        count("streams")
        if gate_mode == "base-vs-head" and name in ("S6_open_stale_replay", "S7_open_stale_snapshot"):
            om, nm = med(get(o, "sqlWrites")), med(get(n, "sqlWrites"))
            ok = nm <= max(om, 5.0)
            row.append(f"sqlWrites {om:g}/{nm:g}{'' if ok else ' FAIL'}")
            if not ok:
                fails.append(f"{prof} {name} sqlWrites: ref {om:g} cand {nm:g} (row 5 max 5)")
            om_t, nm_t = med(get(o, "sqlTxns")), med(get(n, "sqlTxns"))
            ok_t = nm_t <= max(om_t, 5.0)
            row.append(f"sqlTxns {om_t:g}/{nm_t:g}{'' if ok_t else ' FAIL'}")
            if not ok_t:
                fails.append(f"{prof} {name} sqlTxns: ref {om_t:g} cand {nm_t:g}")
        else:
            count("sqlWrites")
            count("sqlTxns")

        if gate_mode == "old-vs-new":
            if name.startswith(("S1_cold", "S5")):
                exact("tx", "tx-config-flags", ["configTx", "flagTx"])
                exact("rx", "rx-config", ["configRx"])
                exact("decoded", "decoded-config", ["configDecoded"])
            elif name.startswith("S6"):
                flag_runs = [r["flagTx"] or 0.0 for r in n]
                gate_o = med([r["decoded"] + r["rxHeaders"] + r["tx"] for r in o])
                gate_n = med([r["decoded"] + r["rxHeaders"] + r["tx"] - f for r, f in zip(n, flag_runs)])
                ok = gate_n <= gate_o
                row.append(f"decoded+headers+tx-flags {gate_o:g}/{gate_n:g}{'' if ok else ' FAIL'}")
                row.append(
                    f"wire-flags (printed, call 36) {med([r['rx'] + r['tx'] for r in o]):g}/{med([r['rx'] + r['tx'] - f for r, f in zip(n, flag_runs)]):g}"
                )
                if not ok:
                    fails.append(f"{prof} {name} decoded+headers+tx-flags: ref {gate_o:g} cand {gate_n:g}")
                flags.append(f"flags  {prof:16} {name:26} measured flag tx per cand run {[int(f) for f in flag_runs]}, subtracted (call 33)")
            elif name.startswith("S10"):
                flag_runs = [r["flagTx"] or 0.0 for r in n]
                wire_o = med([r["rx"] + r["tx"] for r in o])
                wire_n = med([r["rx"] + r["tx"] - f for r, f in zip(n, flag_runs)])
                ok = wire_n <= wire_o
                row.append(f"wire-flags {wire_o:g}/{wire_n:g}{'' if ok else ' FAIL'}")
                if not ok and is_gated:
                    fails.append(f"{prof} {name} wire-flags: ref {wire_o:g} cand {wire_n:g}")
                if any(flag_runs):
                    flags.append(f"flags  {prof:16} {name:26} measured flag tx per cand run {[int(f) for f in flag_runs]}, subtracted (call 33)")
                count("decoded")
            else:
                flag_runs = [r["flagTx"] or 0.0 for r in n]
                wire_o = med([r["rx"] + r["tx"] for r in o])
                wire_n = med([r["rx"] + r["tx"] for r in n])
                ok = wire_n <= wire_o
                row.append(f"wire {wire_o:g}/{wire_n:g}{'' if ok else ' FAIL'}")
                if not ok and is_gated:
                    fails.append(f"{prof} {name} wire: ref {wire_o:g} cand {wire_n:g}")
                if any(flag_runs):
                    flags.append(f"flags  {prof:16} {name:26} measured flag tx per cand run {[int(f) for f in flag_runs]}, NOT subtracted (calls 31, 33)")
                count("decoded")
        else:
            wire_o = med([r["rx"] + r["tx"] for r in o])
            wire_n = med([r["rx"] + r["tx"] for r in n])
            ok = wire_n <= wire_o * 1.01 + 16
            row.append(f"wire {wire_o:g}/{wire_n:g}{'' if ok else ' FAIL'}")
            if not ok and is_gated:
                fails.append(f"{prof} {name} wire: ref {wire_o:g} cand {wire_n:g}")
            count("decoded")

        if name.startswith("S9") and prof == "wifi-lan":
            lv, tc, al = med(get(nt, "live")), med(get(n, "tcp")), med(get(n, "alloc"))
            ok = lv <= 65 and tc == 0 and al <= 1
            row.append(f"S9 budget live {lv:.1f} tcp {tc:g} alloc {al:.2f}MB{'' if ok else ' FAIL'}")
            if not ok:
                fails.append(f"S9 budget: live {lv} tcp {tc} alloc {al}")

        if name == "S11_stream_20kb" and prof == "wifi-lan":
            ov, nv = get(ot, "live"), get(nt, "live")
            om, nm = med(ov), med(nv)
            diffs = [nv[i] - ov[i] for i in range(len(ov))]
            delta = med(diffs)
            margin = max(0.05 * om, paired_noise_bound(diffs))
            rx_o, rx_n = med(get(o, "rx")), med(get(n, "rx"))
            tx_o, tx_n = med(get(o, "tx")), med(get(n, "tx"))
            rx_ok = rx_n <= rx_o if gate_mode == "old-vs-new" else rx_n <= rx_o * 1.01 + 16
            ok_1b = delta <= margin and rx_ok
            row1b_summary = (
                f"row 1b paired ({len(matched_o)}/{len(pairs)} matched): ref med {om:.3f} ms cand med {nm:.3f} ms "
                f"delta {delta:+.3f} ms allowed +{margin:.3f} ms; host bytes ref {rx_o:g} cand {rx_n:g}; client bytes ref {tx_o:g} cand {tx_n:g}"
                f"{'' if ok_1b else ' FAIL'}"
            )
            if not ok_1b:
                fails.append(row1b_summary)

        row.append(f"alloc {med(get(o, 'alloc')):.2f}/{med(get(n, 'alloc')):.2f}MB visits {med(get(o, 'visits')):g}/{med(get(n, 'visits')):g}")
        lines.append(f"{'gated ' if is_gated else 'report'} {prof:16} {name:26} " + "; ".join(row))

    missing_gated = [(p, s) for p in PROFILES for s in GATED_SCENARIOS if (p, s) not in matched_counts]
    if missing_gated:
        fails.append(f"missing gated cells: {missing_gated}")

    out_parts = [
        f"paired commit-vs-commit gate ({attempts} attempts, mode={gate_mode}, probe_ratio<={probe_ratio_max}, probe_spread<={probe_spread_max}, min_matched>={min_matched})",
        "\n".join(lines),
    ]
    if row1b_summary:
        out_parts.append("\n" + row1b_summary)
    if probe_notes:
        out_parts.append("\n" + "\n".join(probe_notes))
    if flags:
        out_parts.append("\n" + "\n".join(flags))
    out_parts.append("\nRESULT: " + ("PASS" if not fails else "FAIL"))
    if fails:
        out_parts.append("\n".join(fails))
    return (not fails), "\n".join(out_parts) + "\n", matched_counts


def main() -> int:
    ap = argparse.ArgumentParser(description="Commit-vs-commit paired Row 6 + Row 1b timing gate")
    ap.add_argument("specs", nargs="*", help="<ref> <cand> (git commit/ref, WORKTREE, or .jar)")
    ap.add_argument("--build-only", help="Build bench artifact jar for a commit/ref and print its path")
    ap.add_argument("--evaluate-only", help="Re-evaluate an existing output directory without running benchmarks")
    ap.add_argument("--ref-side", choices=["auto", "old", "new"], default="auto")
    ap.add_argument("--cand-side", choices=["old", "new"], default="new")
    ap.add_argument("--mode", choices=["auto", "old-vs-new", "base-vs-head"], default="auto")
    ap.add_argument("--rounds", type=int, default=5)
    ap.add_argument("--max-attempts", type=int, default=0)
    ap.add_argument("--probe-ratio", type=float, default=1.25)
    ap.add_argument("--probe-spread", type=float, default=1.35)
    ap.add_argument("--min-matched", type=int, default=3)
    ap.add_argument("--pacer", choices=["auto", "on", "off"], default="auto")
    ap.add_argument("--out", help="Output directory for raw logs and verdict")
    ap.add_argument("--cache", help="Artifact cache directory")
    args = ap.parse_args()

    root = repo_root()
    lock_path = os.environ.get("HEAVY_LOCK", "/Users/deepu/Developer/Sandbox/Scratchpad/android-native-2026-12-15/heavy.lock")
    cache_dir = Path(args.cache) if args.cache else Path(tempfile.gettempdir()) / "t3code-paired-bench-cache"
    cache_dir.mkdir(parents=True, exist_ok=True)

    if args.build_only:
        jar, _ = resolve_artifact(args.build_only, root, cache_dir, lock_path)
        print(str(jar))
        return 0

    if args.evaluate_only:
        mode = "old-vs-new" if args.mode == "auto" else args.mode
        ok, report, _ = evaluate_dir(Path(args.evaluate_only), mode, args.probe_ratio, args.probe_spread, args.min_matched)
        print(report, end="")
        return 0 if ok else 1

    if len(args.specs) == 0:
        ref_spec, cand_spec = "c203e243f0", "HEAD"
    elif len(args.specs) == 1:
        ref_spec, cand_spec = args.specs[0], "HEAD"
    elif len(args.specs) == 2:
        ref_spec, cand_spec = args.specs[0], args.specs[1]
    else:
        ap.error("expected [<ref> [<cand>]]")

    temp_jars: list[Path] = []
    ref_jar, ref_tmp = resolve_artifact(ref_spec, root, cache_dir, lock_path)
    if ref_tmp:
        temp_jars.append(ref_jar)
    cand_jar, cand_tmp = resolve_artifact(cand_spec, root, cache_dir, lock_path)
    if cand_tmp:
        temp_jars.append(cand_jar)
    try:
        ref_meta = jar_meta(ref_jar)
        cand_meta = jar_meta(cand_jar)

        ref_side = args.ref_side
        if ref_side == "auto":
            ref_side = "old" if ref_meta.get("hasOldClient") == "true" else "new"
        cand_side = args.cand_side
        gate_mode = args.mode
        if gate_mode == "auto":
            gate_mode = "old-vs-new" if ref_side == "old" else "base-vs-head"

        out_dir = Path(args.out) if args.out else Path(tempfile.mkdtemp(prefix="paired-bench-"))
        out_dir.mkdir(parents=True, exist_ok=True)
        for stale in list(out_dir.glob("sync-*.txt")) + list(out_dir.glob("probe-*.json")) + list(out_dir.glob("worker-*.log")):
            stale.unlink(missing_ok=True)

        runner_dir = compile_runner(cache_dir / "runner-classes")
        max_attempts = args.max_attempts if args.max_attempts > 0 else args.rounds + 4

        print(
            f"== paired-bench ref={ref_spec} ({ref_side}, {ref_jar.name}) vs cand={cand_spec} ({cand_side}, {cand_jar.name}) "
            f"mode={gate_mode} rounds={args.rounds} max_attempts={max_attempts} out={out_dir}",
            flush=True,
        )

        pacer = start_pacer(args.pacer, cache_dir)
        try:
            with tempfile.TemporaryDirectory(prefix="paired-session-") as td:
                ref_worker = BenchWorker("ref", ref_jar, runner_dir, ref_side, Path(td) / "ref", out_dir / "worker-ref.log")
                cand_worker = BenchWorker("cand", cand_jar, runner_dir, cand_side, Path(td) / "cand", out_dir / "worker-cand.log")
                try:
                    for attempt in range(1, max_attempts + 1):
                        order = [ref_worker, cand_worker]
                        if attempt % 2 == 0:
                            order.reverse()
                        for worker in order:
                            probe_p = out_dir / f"probe-{worker.tag}-{attempt}.json"
                            txt, probe = worker.run_attempt(probe_p, skip_warmup=(attempt > 1))
                            dest_name = f"sync-old-{attempt}.txt" if worker.tag == "ref" else f"sync-new-{attempt}.txt"
                            shutil.copy2(txt, out_dir / dest_name)
                            print(
                                f"== attempt {attempt}/{max_attempts} {worker.tag}({worker.side}) done: runner probe max={probe['maxUs']:.0f}us spread={probe['spread']:.2f}x",
                                flush=True,
                            )

                        _, _, matched = evaluate_dir(out_dir, gate_mode, args.probe_ratio, args.probe_spread, args.min_matched)
                        gated_counts = [matched.get((p, s), 0) for p in PROFILES for s in GATED_SCENARIOS]
                        stream_count = matched.get(("wifi-lan", "S11_stream_20kb"), 0)
                        min_g = min(gated_counts) if gated_counts else 0
                        print(f"== attempt {attempt}/{max_attempts} matched: min_gated={min_g}/{args.rounds} stream={stream_count}/{args.rounds}", flush=True)
                        if min_g >= args.rounds and stream_count >= args.rounds:
                            break
                finally:
                    ref_worker.close()
                    cand_worker.close()
        finally:
            stop_pacer(pacer)

        ok, report, _ = evaluate_dir(out_dir, gate_mode, args.probe_ratio, args.probe_spread, args.min_matched)
        (out_dir / "verdict.txt").write_text(report)
        print(report, end="")
        return 0 if ok else 1
    finally:
        for tj in temp_jars:
            tj.unlink(missing_ok=True)


if __name__ == "__main__":
    sys.exit(main())
