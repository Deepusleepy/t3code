// Tiny benchmark harness that runs unchanged in Hermes CLI, node and node --jitless.
declare const print: ((...a: unknown[]) => void) | undefined;
const g = globalThis as any;
export const out: (s: string) => void =
  typeof g.print === "function" ? (s) => g.print(s) : (s) => g.console.log(s);
// __hrnow is a 15-line patch to the hermes CLI host (steady_clock, ms as double); see notes.
export const timerKind: string =
  typeof g.__hrnow === "function"
    ? "__hrnow(steady_clock)"
    : g.performance && typeof g.performance.now === "function"
      ? "performance.now"
      : "Date.now";
export const now: () => number =
  typeof g.__hrnow === "function"
    ? () => g.__hrnow()
    : timerKind === "performance.now"
      ? () => g.performance.now()
      : () => Date.now();

export function stats(samples: number[]) {
  const s = [...samples].sort((a, b) => a - b);
  const q = (p: number) => s[Math.min(s.length - 1, Math.ceil(p * s.length) - 1)]!;
  return {
    n: s.length,
    median: s.length % 2 ? s[(s.length - 1) / 2]! : (s[s.length / 2 - 1]! + s[s.length / 2]!) / 2,
    p90: q(0.9),
    min: s[0]!,
    max: s[s.length - 1]!,
    mean: s.reduce((a, b) => a + b, 0) / s.length,
  };
}

export interface BenchResult {
  name: string;
  coldMs: number;
  warm: ReturnType<typeof stats>;
  extra?: Record<string, unknown>;
}

/** Times fn once cold (first call in this process), then `warmup` untimed calls, then `iters` timed calls. */
export function bench(
  name: string,
  fn: (i: number) => unknown,
  opts: { warmup?: number; iters?: number; extra?: Record<string, unknown> } = {},
): BenchResult {
  const warmup = opts.warmup ?? 5;
  const iters = opts.iters ?? 25;
  let sink: unknown;
  let t = now();
  sink = fn(0);
  const coldMs = now() - t;
  for (let i = 0; i < warmup; i++) sink = fn(i + 1);
  const samples: number[] = [];
  for (let i = 0; i < iters; i++) {
    t = now();
    sink = fn(i + 1 + warmup);
    samples.push(now() - t);
  }
  g.__sink = sink;
  const res = { name, coldMs, warm: stats(samples), extra: opts.extra };
  out("RESULT " + JSON.stringify({ ...res, timer: timerKind }));
  return res;
}
