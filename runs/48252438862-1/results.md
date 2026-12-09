# Android perf lab results

```
{
  "runner": "Linux 7.0.0-1020-azure x86_64, 4 vCPU, 15 GB RAM",
  "runId": "48252438862",
  "sha": "4be92ff5fd20fddc14559838ceef32a4579d15b8",
  "emulator": "sdk_gphone64_x86_64 API 36 x86_64, Physical size: 1440x3120 Override size: 1080x2340 , Physical density: 560 Override density: 420 ",
  "gpu": "emulation / ",
  "emulatorCores": "4",
  "emulatorMemKb": "4013804",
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

## Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| cold start -> Home visually complete [ms] | 6648 / 7082 / 6448–7082 (5) | 5416 / 5798 / 4842–5798 (5) | 6519 / 6713 / 6515–6713 (5) |
| cold start -> Home first capture already matching the final screen [ms] | 6648 / 7082 / 6448–7082 (5) | 3676 / 3926 / 3332–3926 (5) | 6519 / 6713 / 6515–6713 (5) |
| cold start: home-rows marker in the same runs [ms] | 3181 / 3944 / 2923–3944 (5) | 2265 / 2376 / 1920–2376 (5) | 3011 / 3279 / 2894–3279 (5) |
| short thread: first open after launch, visually complete [ms] | 2905 / 2905 / 2905–2905 (1) | 2015 / 2015 / 2015–2015 (1) | 3084 / 3084 / 3084–3084 (1) |
| short thread: first open after launch, first capture already matching the final screen [ms] | 2905 / 2905 / 2905–2905 (1) | 2015 / 2015 / 2015–2015 (1) | 3084 / 3084 / 3084–3084 (1) |
| short thread: reopen (cached), visually complete [ms] | 2523 / 2908 / 2139–2908 (5) | 678 / 777 / 611–777 (5) | 2836 / 2975 / 2600–2975 (5) |
| short thread: reopen (cached), first capture already matching the final screen [ms] | 2523 / 2908 / 2139–2908 (5) | 678 / 777 / 611–777 (5) | 2836 / 2975 / 2600–2975 (5) |
| short thread: reopen (cached), marker in the same runs [ms] | 1682 / 1969 / 1375–1969 (5) | 35 / 38 / 26–38 (5) | 1915 / 1975 / 1212–1975 (5) |
| 400-msg thread: first open after launch, visually complete [ms] | 4188 / 4188 / 4188–4188 (1) | 1031 / 1031 / 1031–1031 (1) | 3918 / 3918 / 3918–3918 (1) |
| 400-msg thread: first open after launch, first capture already matching the final screen [ms] | 4188 / 4188 / 4188–4188 (1) | 1031 / 1031 / 1031–1031 (1) | 3918 / 3918 / 3918–3918 (1) |
| 400-msg thread: reopen (cached), visually complete [ms] | 2312 / 3412 / 1834–3412 (5) | 679 / 812 / 574–812 (5) | 2770 / 3009 / 1727–3009 (5) |
| 400-msg thread: reopen (cached), first capture already matching the final screen [ms] | 2312 / 3412 / 1834–3412 (5) | 679 / 812 / 574–812 (5) | 2770 / 3009 / 1727–3009 (5) |
| 400-msg thread: reopen (cached), marker in the same runs [ms] | 2153 / 2849 / 1577–2849 (5) | 41 / 61 / 36–61 (5) | 2370 / 3069 / 1299–3069 (5) |
| 3,000-msg thread: first open after launch, visually complete [ms] | 2643 / 2643 / 2643–2643 (1) | 1168 / 1168 / 1168–1168 (1) | 4212 / 4212 / 4212–4212 (1) |
| 3,000-msg thread: first open after launch, first capture already matching the final screen [ms] | 2643 / 2643 / 2643–2643 (1) | 1168 / 1168 / 1168–1168 (1) | 4212 / 4212 / 4212–4212 (1) |
| 3,000-msg thread: reopen (cached), visually complete [ms] | 1854 / 3188 / 1355–3188 (5) | 694 / 974 / 487–974 (5) | 1849 / 3206 / 1593–3206 (5) |
| 3,000-msg thread: reopen (cached), first capture already matching the final screen [ms] | 1854 / 3188 / 1355–3188 (5) | 694 / 974 / 487–974 (5) | 1849 / 3206 / 1593–3206 (5) |
| 3,000-msg thread: reopen (cached), marker in the same runs [ms] | 1301 / 3171 / 1164–3171 (5) | 37 / 39 / 24–39 (5) | 1476 / 3051 / 1073–3051 (5) |
| 20 KB markdown reply: first open after launch, visually complete [ms] | 2382 / 2382 / 2382–2382 (1) | 2052 / 2052 / 2052–2052 (1) | 2691 / 2691 / 2691–2691 (1) |
| 20 KB markdown reply: first open after launch, first capture already matching the final screen [ms] | 2382 / 2382 / 2382–2382 (1) | 2052 / 2052 / 2052–2052 (1) | 2691 / 2691 / 2691–2691 (1) |
| 20 KB markdown reply: reopen (cached), visually complete [ms] | 3206 / 3662 / 2539–3662 (5) | 830 / 1083 / 585–1083 (5) | 3537 / 3726 / 2987–3726 (5) |
| 20 KB markdown reply: reopen (cached), first capture already matching the final screen [ms] | 3206 / 3662 / 2539–3662 (5) | 830 / 1083 / 585–1083 (5) | 3537 / 3726 / 2987–3726 (5) |
| 20 KB markdown reply: reopen (cached), marker in the same runs [ms] | 2895 / 3451 / 2566–3451 (5) | 34 / 52 / 29–52 (5) | 3352 / 3564 / 2447–3564 (5) |
| 400-msg thread: link after process death, visually complete [ms] | 6901 / 7320 / 6718–7320 (5) | 4390 / 4881 / 4062–4881 (5) | 7284 / 8613 / 6547–8613 (5) |
| 400-msg thread: link after process death, first capture already matching the final screen [ms] | 6901 / 7320 / 6718–7320 (5) | 4390 / 4881 / 4062–4881 (5) | 6935 / 7391 / 6547–7391 (5) |
| 400-msg thread: link after process death, marker in the same runs [ms] | 6388 / 6729 / 3767–6729 (5) | 3579 / 3836 / 3395–3836 (5) | 6425 / 6996 / 5666–6996 (5) |
| 20 KB markdown reply: link after process death, visually complete [ms] | 8951 / 9092 / 227–9092 (5) | 5284 / 5449 / 5085–5449 (5) | 8613 / 8759 / 8293–8759 (5) |
| 20 KB markdown reply: link after process death, first capture already matching the final screen [ms] | 8951 / 9092 / 227–9092 (5) | 5284 / 5449 / 5085–5449 (5) | 8613 / 8759 / 8293–8759 (5) |
| 20 KB markdown reply: link after process death, marker in the same runs [ms] | 7951 / 9023 / 4598–9023 (5) | 3649 / 3846 / 3344–3846 (5) | 6760 / 7963 / 5739–7963 (5) |
| capture interval (resolution), cold-start runs [ms] | 244 / 295 / 217–295 (5) | 157 / 162 / 155–162 (5) | 208 / 235 / 198–235 (5) |
| capture interval (resolution), cached 400-msg runs [ms] | 231 / 300 / 151–300 (5) | 149 / 152 / 149–152 (5) | 229 / 388 / 147–388 (5) |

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
- nitro: APK 75.0 MB; after am kill the launcher reopened the same thread 0/0 times (process confirmed dead 0/0); 10 s background resume kept the same process 0/0 times; launcher pause timeouts (up to 500 ms added by the system) in 0/0 resume samples.
- mobile-variant: APK 107.7 MB; after am kill the launcher reopened the same thread 0/0 times (process confirmed dead 0/0); 10 s background resume kept the same process 0/0 times; launcher pause timeouts (up to 500 ms added by the system) in 0/0 resume samples.

- mobile warm-up cold start (excluded): [{"label":"warmup","totalTime":4470,"waitTime":4472,"launchState":"COLD","homeContentMs":3343,"homeContentFromProcMs":3310,"homeSeen":true,"focus":"com.t3tools.t3code","focusApp":true}]
- nitro warm-up cold start (excluded): [{"label":"warmup","totalTime":2729,"waitTime":2756,"launchState":"COLD","homeContentMs":2878,"homeContentFromProcMs":2805,"homeSeen":true,"focus":"com.t3tools.nitrotrial","focusApp":true}]
- mobile-variant warm-up cold start (excluded): [{"label":"warmup","totalTime":4524,"waitTime":4531,"launchState":"COLD","homeContentMs":3450,"homeContentFromProcMs":3439,"homeSeen":true,"focus":"com.t3tools.t3code","focusApp":true}]
