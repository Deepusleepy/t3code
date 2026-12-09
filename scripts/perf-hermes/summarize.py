#!/usr/bin/env python3
"""Summarize raw RESULT/BOOT/STARTUP lines from results/*.txt (or any files given) as tables.

Usage: summarize.py [files...]   (default: results/threadCache.txt markdown.txt boot.txt startup.txt)
Each input line is '<json {engine,label}> <payload>'. Multi-run lines (BOOT/STARTUP, one per
process) are aggregated per engine/label prefix into median/p90/min/max over runs; the first run
is reported separately as 'first'.
"""
import json, math, os, sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
files = sys.argv[1:] or [os.path.join(HERE, "results", f) for f in ("threadCache.txt", "markdown.txt", "boot.txt", "startup.txt")]


def stats(xs):
    s = sorted(xs)
    n = len(s)
    q = lambda p: s[min(n - 1, max(0, math.ceil(p * n) - 1))]
    med = s[(n - 1) // 2] if n % 2 else (s[n // 2 - 1] + s[n // 2]) / 2
    return dict(n=n, median=med, p90=q(0.9), min=s[0], max=s[-1])


def f(x):
    return "-" if x is None else ("%.3f" % x if abs(x) < 1 else "%.1f" % x if abs(x) >= 100 else "%.2f" % x)


multi = defaultdict(lambda: defaultdict(list))  # (kind, engine, group) -> key -> [values in run order]
for path in files:
    if not os.path.exists(path):
        continue
    print("\n## " + os.path.basename(path))
    for line in open(path):
        i = line.find("} ")
        if not line.startswith("{") or i < 0:
            continue
        try:
            hdr = json.loads(line[: i + 1])
        except Exception:
            continue
        body = line[i + 2 :].strip()
        eng, label = hdr["engine"], hdr["label"]
        if body.startswith("RESULT "):
            r = json.loads(body[7:])
            if "warm" in r:
                w = r["warm"]
                print(f"| {eng} | {r['name']} | cold {f(r['coldMs'])} | median {f(w['median'])} | p90 {f(w['p90'])} | min {f(w['min'])} | max {f(w['max'])} | n {w['n']} |")
            else:
                st = r["streamTotalMs"]
                print(f"| {eng} | {r['name']} | stream total: cold {f(r['coldStreamTotalMs'])} median {f(st['median'])} p90 {f(st['p90'])} min {f(st['min'])} max {f(st['max'])} (n {st['n']}, {r['updates']} updates) | maxSingleUpdate median {f(r['maxSingleUpdateMs']['median'])} | updates>16.6ms median {r['updatesOver16_6ms']['median']} | equalsRef {r.get('finalOutputEqualsReference')} |")
                for k, v in r["perUpdate"].items():
                    w = v["warm"]
                    print(f"|   | per-update @{k} | cold {f(v['coldMs'])} | median {f(w['median'])} | p90 {f(w['p90'])} | min {f(w['min'])} | max {f(w['max'])} |")
        elif body.startswith("BOOT ") or body.startswith("STARTUP "):
            kind, js = body.split(" ", 1)
            r = json.loads(js)
            group = label.rsplit("/run", 1)[0] if "/run" in label else ""
            for k, v in r.items():
                if isinstance(v, (int, float)) and not isinstance(v, bool):
                    multi[(kind, eng, group)][k].append(v)
                elif k in ("error", "appKeys", "consoleErrorCount"):
                    multi[(kind, eng, group)]["_" + k].append(v)

for (kind, eng, group), d in multi.items():
    print(f"\n## {kind} {eng} {group}")
    for k, vs in d.items():
        if k.startswith("_"):
            uniq = []
            for v in vs:
                if v not in uniq:
                    uniq.append(v)
            print(f"| {k[1:]} | {json.dumps(uniq)[:300]} |")
            continue
        st = stats(vs[1:]) if len(vs) > 1 else stats(vs)
        print(f"| {k} | first {f(vs[0])} | rest: median {f(st['median'])} p90 {f(st['p90'])} min {f(st['min'])} max {f(st['max'])} n {st['n']} |")
