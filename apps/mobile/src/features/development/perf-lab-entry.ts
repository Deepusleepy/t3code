// Perf lab (scripts/perf): logcat markers for the Android benchmark. Production bundles inline the
// unset flag, so Metro folds this away; only the perf workflow builds with EXPO_PUBLIC_T3_PERF_LAB=1.
// Each marker is one console.log line ("T3PERF <event> <detail>") that RN writes to logcat under
// the ReactNativeJS tag; the harness reads logcat's own timestamps, so no clock is read here.
if (process.env.EXPO_PUBLIC_T3_PERF_LAB === "1") {
  const noop = () => {};
  const mark = (event: string, detail: string) => console.log(`T3PERF ${event} ${detail}`);
  (globalThis as { __t3PerfProbe?: object }).__t3PerfProbe ??= {
    touchStart: noop,
    touchEnd: noop,
    menuAction: noop,
    key: noop,
    // ThreadFeed's PerfContentMark: the first commit with timeline rows for a thread (layout effect).
    contentShown: (thread: string) => mark("thread-rows", thread),
    // HomeScreen's PerfHomeMark: the first commit whose list holds a thread row (layout effect).
    homeShown: () => mark("home-rows", "-"),
  };
}
