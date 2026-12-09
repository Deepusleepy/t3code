# Android perf lab results

```
{
  "runner": "Linux 7.0.0-1020-azure x86_64, 4 vCPU, 15 GB RAM",
  "runId": "48249975787",
  "sha": "f56a519b3b7a6383920111b5bfe1bf6bdac2c868",
  "emulator": "sdk_gphone64_x86_64 API 36 x86_64, Physical size: 1440x3120 Override size: 1080x2340 , Physical density: 560 Override density: 420 ",
  "gpu": "emulation / ",
  "emulatorCores": "4",
  "emulatorMemKb": "4013808",
  "refreshRate": "fps=60.000004"
}
```

Each cell: median / p90 / min–max (n). p90 is nearest-rank. Frame rows (gfxinfo and framestats) are per-repetition values (one value per scroll or stream run) aggregated across repetitions. `—` = not measured or no sample. `n` counts samples with a value; misses are listed under each table.


## Startup

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| Cold start TTID (am start -W TotalTime) [ms] | — | — | — |
| Cold start to Home rows (START -> home-rows marker) [ms] | — | — | — |
| Process start to Home rows [ms] | — | — | — |

## Thread open, process alive (in-app thread-rows marker; fires before the draw, see notes)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| short thread (4 msgs): first open after launch [ms] | — | — | — |
| 400-msg thread: first open after launch [ms] | — | — | — |
| 3,000-msg thread: first open after launch [ms] | — | — | — |
| 20 KB markdown reply: first open after launch [ms] | — | — | — |
| short thread (4 msgs): reopen (cached) [ms] | — | — | — |
| 400-msg thread: reopen (cached) [ms] | — | — | — |
| 3,000-msg thread: reopen (cached) [ms] | — | — | — |
| 20 KB markdown reply: reopen (cached) [ms] | — | — | — |

## Thread open after process death (in-app marker / TTID)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| short thread (4 msgs): link -> thread-rows marker [ms] | — | — | — |
| 400-msg thread: link -> thread-rows marker [ms] | — | — | — |
| 3,000-msg thread: link -> thread-rows marker [ms] | — | — | — |
| 20 KB markdown reply: link -> thread-rows marker [ms] | — | — | — |
| short thread (4 msgs): TTID [ms] | — | — | — |
| 400-msg thread: TTID [ms] | — | — | — |
| 3,000-msg thread: TTID [ms] | — | — | — |
| 20 KB markdown reply: TTID [ms] | — | — | — |

## Jank: scrolling 3,000-msg thread

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| Janky frames [%] | — | — | — |
| Frame time p50 [ms] | — | — | — |
| Frame time p90 [ms] | — | — | — |
| Frame time p99 [ms] | — | — | — |
| Frames rendered | — | — | — |
| framestats: frames | — | — | — |
| framestats: frames per second of wall time [fps] | — | — | — |
| framestats: frames past deadline [%] | — | — | — |
| framestats: frames whose UI-thread part > 16.7 ms [%] | — | — | — |
| framestats: frame total p50 [ms] | — | — | — |
| framestats: frame total p90 [ms] | — | — | — |
| framestats: frame total p99 [ms] | — | — | — |
| framestats: UI-thread part p50 [ms] | — | — | — |
| framestats: UI-thread part p90 [ms] | — | — | — |
| framestats: UI-thread part p99 [ms] | — | — | — |
| framestats: RenderThread part p50 [ms] | — | — | — |
| framestats: RenderThread part p90 [ms] | — | — | — |
| framestats: swap+GPU part p50 [ms] | — | — | — |
| framestats: swap+GPU part p90 [ms] | — | — | — |

## Jank: streaming 20 KB reply

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| Janky frames [%] | — | — | — |
| Frame time p50 [ms] | — | — | — |
| Frame time p90 [ms] | — | — | — |
| Frame time p99 [ms] | — | — | — |
| Frames rendered | — | — | — |
| Stream wall time (server) [ms] | — | — | — |
| framestats: frames | — | — | — |
| framestats: frames per second of wall time [fps] | — | — | — |
| framestats: frames past deadline [%] | — | — | — |
| framestats: frames whose UI-thread part > 16.7 ms [%] | — | — | — |
| framestats: frame total p50 [ms] | — | — | — |
| framestats: frame total p90 [ms] | — | — | — |
| framestats: frame total p99 [ms] | — | — | — |
| framestats: UI-thread part p50 [ms] | — | — | — |
| framestats: UI-thread part p90 [ms] | — | — | — |
| framestats: UI-thread part p99 [ms] | — | — | — |
| framestats: RenderThread part p50 [ms] | — | — | — |
| framestats: RenderThread part p90 [ms] | — | — | — |
| framestats: swap+GPU part p50 [ms] | — | — | — |
| framestats: swap+GPU part p90 [ms] | — | — | — |

## Resume

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| After 10 s in background: launcher TotalTime [ms] | — | — | — |
| After am kill: launcher TotalTime [ms] | — | — | — |
| After am kill: START -> same thread's rows [ms] | — | — | — |
| After am kill: START -> Home rows [ms] | — | — | — |

## Visually complete (screen captures, START -> content band stable)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| cold start -> Home visually complete [ms] | 6566 / 6979 / 5885–6979 (5) | 4947 / 5290 / 4888–5290 (5) | 5847 / 6133 / 5712–6133 (5) |
| cold start: home-rows marker in the same runs [ms] | 2965 / 3144 / 2674–3144 (5) | 2205 / 2297 / 2077–2297 (5) | 2713 / 2864 / 2608–2864 (5) |
| short thread: first open after launch, visually complete [ms] | — | — | — |
| short thread: reopen (cached), visually complete [ms] | — | — | — |
| short thread: reopen (cached), marker in the same runs [ms] | — | — | — |
| 400-msg thread: first open after launch, visually complete [ms] | — | — | — |
| 400-msg thread: reopen (cached), visually complete [ms] | — | — | — |
| 400-msg thread: reopen (cached), marker in the same runs [ms] | — | — | — |
| 3,000-msg thread: first open after launch, visually complete [ms] | — | — | — |
| 3,000-msg thread: reopen (cached), visually complete [ms] | — | — | — |
| 3,000-msg thread: reopen (cached), marker in the same runs [ms] | — | — | — |
| 20 KB markdown reply: first open after launch, visually complete [ms] | — | — | — |
| 20 KB markdown reply: reopen (cached), visually complete [ms] | — | — | — |
| 20 KB markdown reply: reopen (cached), marker in the same runs [ms] | — | — | — |
| 400-msg thread: link after process death, visually complete [ms] | — | — | — |
| 400-msg thread: link after process death, marker in the same runs [ms] | — | — | — |
| 20 KB markdown reply: link after process death, visually complete [ms] | — | — | — |
| 20 KB markdown reply: link after process death, marker in the same runs [ms] | — | — | — |
| capture interval (resolution), cold-start runs [ms] | 187 / 249 / 173–249 (5) | 155 / 164 / 147–164 (5) | 179 / 186 / 168–186 (5) |
| capture interval (resolution), cached 400-msg runs [ms] | — | — | — |

## Memory

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| PSS on Home after cold start [MB] | — | — | — |
| PSS after scroll test [MB] | — | — | — |
| PSS after stream test [MB] | — | — | — |

## Framestats pooled over all repetitions

Per-frame times from `dumpsys gfxinfo framestats` (Flags = 0 frames only). total = IntendedVsync->FrameCompleted; UI = IntendedVsync->SyncQueued (main thread, including the wait for it); RT = SyncStart->SwapBuffers; deadline = FrameDeadline (or 16.7 ms).

| App | Scenario | frames | past deadline % | UI > 16.7 ms % | total p50 / p90 / p99 [ms] | UI p50 / p90 / p99 [ms] | RT p50 / p90 [ms] |
| --- | --- | --- | --- | --- | --- | --- | --- |

## Other observations

- mobile: APK 107.6 MB; after am kill the launcher reopened the same thread 0/0 times (process confirmed dead 0/0); 10 s background resume kept the same process 0/0 times; launcher pause timeouts (up to 500 ms added by the system) in 0/0 resume samples.
  - note: error: ReferenceError: threadKeys is not defined
- nitro: APK 75.0 MB; after am kill the launcher reopened the same thread 0/0 times (process confirmed dead 0/0); 10 s background resume kept the same process 0/0 times; launcher pause timeouts (up to 500 ms added by the system) in 0/0 resume samples.
  - note: error: ReferenceError: threadKeys is not defined
- mobile-variant: APK 107.7 MB; after am kill the launcher reopened the same thread 0/0 times (process confirmed dead 0/0); 10 s background resume kept the same process 0/0 times; launcher pause timeouts (up to 500 ms added by the system) in 0/0 resume samples.
  - note: error: ReferenceError: threadKeys is not defined

- mobile warm-up cold start (excluded): [{"label":"warmup","totalTime":4163,"waitTime":4165,"launchState":"COLD","homeContentMs":3162,"homeContentFromProcMs":3113,"homeSeen":true,"focus":"com.t3tools.t3code","focusApp":true}]
- nitro warm-up cold start (excluded): [{"label":"warmup","totalTime":2378,"waitTime":2406,"launchState":"COLD","homeContentMs":2528,"homeContentFromProcMs":2451,"homeSeen":true,"focus":"com.t3tools.nitrotrial","focusApp":true}]
- mobile-variant warm-up cold start (excluded): [{"label":"warmup","totalTime":3868,"waitTime":3874,"launchState":"COLD","homeContentMs":2837,"homeContentFromProcMs":2765,"homeSeen":true,"focus":"com.t3tools.t3code","focusApp":true}]
