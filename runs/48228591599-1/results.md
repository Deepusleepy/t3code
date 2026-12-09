# Android perf lab results

```
{
  "runner": "Linux 7.0.0-1020-azure x86_64, 4 vCPU, 15 GB RAM",
  "runId": "48228591599",
  "sha": "a65aab56a22f098b29a8c0d002ccfd6a242bdcfb",
  "emulator": "sdk_gphone64_x86_64 API 36 x86_64, Physical size: 1440x3120 Override size: 1080x2340 , Physical density: 560 Override density: 420 ",
  "gpu": "emulation / ",
  "emulatorCores": "4",
  "emulatorMemKb": "4013820",
  "refreshRate": "fps=60.000004"
}
```

Each cell: median / p90 / min–max (n). p90 is nearest-rank. Frame rows (gfxinfo and framestats) are per-repetition values (one value per scroll or stream run) aggregated across repetitions. `—` = not measured or no sample. `n` counts samples with a value; misses are listed under each table.


## Startup

| Metric | mobile | nitro |
| --- | --- | --- |
| Cold start TTID (am start -W TotalTime) [ms] | 3629 / 3795 / 3135–3806 (12) | 2335 / 2499 / 1870–2595 (12) |
| Cold start to Home rows (START -> home-rows marker) [ms] | 2849 / 3036 / 2387–3060 (12) | 2554 / 2621 / 2068–2725 (12) |
| Process start to Home rows [ms] | 2824 / 3005 / 2374–3028 (12) | 2515 / 2604 / 2041–2688 (12) |

## Thread open (process alive)

| Metric | mobile | nitro |
| --- | --- | --- |
| short thread (4 msgs): first open after launch [ms] | 2226 / 2749 / 2027–2749 (5) | 98 / 467 / 79–467 (5) |
| 400-msg thread: first open after launch [ms] | 2387 / 2803 / 2266–2803 (5) | 118 / 218 / 104–218 (5) |
| 3,000-msg thread: first open after launch [ms] | 2284 / 2573 / 1980–2573 (5) | 106 / 320 / 79–320 (5) |
| 20 KB markdown reply: first open after launch [ms] | 2665 / 2989 / 2503–2989 (5) | 105 / 170 / 76–170 (5) |
| short thread (4 msgs): reopen (cached) [ms] | 895 / 1328 / 800–1328 (6) | 17 / 25 / 15–25 (6) |
| 400-msg thread: reopen (cached) [ms] | 902 / 1426 / 805–1426 (6) | 17 / 19 / 15–19 (6) |
| 3,000-msg thread: reopen (cached) [ms] | 936 / 1528 / 799–1528 (6) | 16 / 17 / 14–17 (6) |
| 20 KB markdown reply: reopen (cached) [ms] | 1625 / 1852 / 1382–1852 (6) | 18 / 24 / 12–24 (6) |

## Thread open after process death

| Metric | mobile | nitro |
| --- | --- | --- |
| short thread (4 msgs): link -> rows [ms] | 3204 / 4289 / 2828–4289 (6) | 2649 / 2799 / 2298–2799 (6) |
| 400-msg thread: link -> rows [ms] | 3984 / 4868 / 3032–4868 (6) | 2682 / 2824 / 2351–2824 (6) |
| 3,000-msg thread: link -> rows [ms] | 3234 / 4143 / 2975–4143 (6) | 2478 / 3026 / 2437–3026 (6) |
| 20 KB markdown reply: link -> rows [ms] | 5035 / 5563 / 4769–5563 (6) | 2662 / 2827 / 2471–2827 (6) |
| short thread (4 msgs): TTID [ms] | 2795 / 3051 / 2622–3051 (6) | 1770 / 1863 / 1456–1863 (6) |
| 400-msg thread: TTID [ms] | 2902 / 3000 / 2470–3000 (6) | 1762 / 1832 / 1476–1832 (6) |
| 3,000-msg thread: TTID [ms] | 2898 / 3109 / 2809–3109 (6) | 1587 / 2087 / 1524–2087 (6) |
| 20 KB markdown reply: TTID [ms] | 3394 / 3785 / 2945–3785 (6) | 1820 / 1956 / 1594–1956 (6) |

## Jank: scrolling 3,000-msg thread

| Metric | mobile | nitro |
| --- | --- | --- |
| Janky frames [%] | 96.9 / 97.8 / 96.5–97.8 (5) | 97.1 / 100.0 / 97.0–100.0 (5) |
| Frame time p50 [ms] | 101 / 109 / 97–109 (5) | 109 / 109 / 101–109 (5) |
| Frame time p90 [ms] | 150 / 150 / 150–150 (5) | 150 / 150 / 150–150 (5) |
| Frame time p99 [ms] | 200 / 250 / 150–250 (5) | 300 / 400 / 250–400 (5) |
| Frames rendered | 276 / 289 / 259–289 (5) | 134 / 140 / 110–140 (5) |
| framestats: frames | 276 / 290 / 259–290 (5) | 134 / 140 / 110–140 (5) |
| framestats: frames per second of wall time [fps] | 13.7 / 14.4 / 13.2–14.4 (5) | 7.9 / 8.4 / 6.8–8.4 (5) |
| framestats: frames past deadline [%] | 98.2 / 99.3 / 96.6–99.3 (5) | 99.2 / 100.0 / 98.6–100.0 (5) |
| framestats: frames whose UI-thread part > 16.7 ms [%] | 62.4 / 67.0 / 61.0–67.0 (5) | 60.0 / 60.4 / 52.7–60.4 (5) |
| framestats: frame total p50 [ms] | 151 / 154 / 150–154 (5) | 169 / 172 / 156–172 (5) |
| framestats: frame total p90 [ms] | 189 / 202 / 186–202 (5) | 250 / 255 / 236–255 (5) |
| framestats: frame total p99 [ms] | 319 / 617 / 267–617 (5) | 392 / 603 / 317–603 (5) |
| framestats: UI-thread part p50 [ms] | 39 / 44 / 35–44 (5) | 37 / 38 / 23–38 (5) |
| framestats: UI-thread part p90 [ms] | 87 / 93 / 79–93 (5) | 76 / 81 / 71–81 (5) |
| framestats: UI-thread part p99 [ms] | 156 / 176 / 122–176 (5) | 139 / 191 / 132–191 (5) |
| framestats: RenderThread part p50 [ms] | 9 / 10 / 9–10 (5) | 9 / 10 / 8–10 (5) |
| framestats: RenderThread part p90 [ms] | 21 / 23 / 19–23 (5) | 26 / 27 / 24–27 (5) |
| framestats: swap+GPU part p50 [ms] | 52 / 54 / 51–54 (5) | 57 / 58 / 54–58 (5) |
| framestats: swap+GPU part p90 [ms] | 67 / 69 / 64–69 (5) | 76 / 80 / 72–80 (5) |

## Jank: streaming 20 KB reply

| Metric | mobile | nitro |
| --- | --- | --- |
| Janky frames [%] | 97.5 / 98.3 / 96.3–98.3 (5) | 98.0 / 98.1 / 94.5–98.1 (5) |
| Frame time p50 [ms] | 85 / 89 / 81–89 (5) | 48 / 53 / 48–53 (5) |
| Frame time p90 [ms] | 150 / 200 / 150–200 (5) | 85 / 93 / 81–93 (5) |
| Frame time p99 [ms] | 300 / 300 / 250–300 (5) | 200 / 250 / 150–250 (5) |
| Frames rendered | 237 / 245 / 223–245 (5) | 150 / 155 / 146–155 (5) |
| Stream wall time (server) [ms] | 23066 / 23147 / 22705–23147 (5) | 22924 / 23212 / 22630–23212 (5) |
| framestats: frames | 241 / 250 / 225–250 (5) | 150 / 155 / 146–155 (5) |
| framestats: frames per second of wall time [fps] | 9.7 / 10.1 / 9.3–10.1 (5) | 6.2 / 6.3 / 5.9–6.3 (5) |
| framestats: frames past deadline [%] | 97.1 / 97.8 / 95.9–97.8 (5) | 98.7 / 100.0 / 97.9–100.0 (5) |
| framestats: frames whose UI-thread part > 16.7 ms [%] | 48.4 / 49.4 / 45.2–49.4 (5) | 7.5 / 9.9 / 4.7–9.9 (5) |
| framestats: frame total p50 [ms] | 120 / 121 / 117–121 (5) | 56 / 67 / 55–67 (5) |
| framestats: frame total p90 [ms] | 217 / 220 / 201–220 (5) | 110 / 132 / 100–132 (5) |
| framestats: frame total p99 [ms] | 334 / 376 / 300–376 (5) | 271 / 320 / 267–320 (5) |
| framestats: UI-thread part p50 [ms] | 13 / 15 / 9–15 (5) | 2 / 2 / 1–2 (5) |
| framestats: UI-thread part p90 [ms] | 114 / 117 / 95–117 (5) | 12 / 13 / 6–13 (5) |
| framestats: UI-thread part p99 [ms] | 245 / 278 / 231–278 (5) | 132 / 153 / 114–153 (5) |
| framestats: RenderThread part p50 [ms] | 7 / 9 / 7–9 (5) | 4 / 4 / 3–4 (5) |
| framestats: RenderThread part p90 [ms] | 21 / 24 / 19–24 (5) | 13 / 20 / 11–20 (5) |
| framestats: swap+GPU part p50 [ms] | 50 / 51 / 47–51 (5) | 43 / 47 / 43–47 (5) |
| framestats: swap+GPU part p90 [ms] | 69 / 73 / 67–73 (5) | 63 / 68 / 58–68 (5) |

## Resume

| Metric | mobile | nitro |
| --- | --- | --- |
| After 10 s in background: launcher TotalTime [ms] | 725 / 1047 / 388–1047 (5) | 375 / 705 / 328–705 (5) |
| After am kill: launcher TotalTime [ms] | 2825 / 2893 / 2671–2893 (5) | 1406 / 1582 / 1315–1582 (5) |
| After am kill: START -> same thread's rows [ms] | — | — |
| After am kill: START -> Home rows [ms] | 1905 / 1931 / 1888–1931 (5) | 1536 / 1687 / 1424–1687 (5) |

- mobile: After am kill: START -> same thread's rows: 5 of 5 samples had no value
- nitro: After am kill: START -> same thread's rows: 5 of 5 samples had no value

## Memory

| Metric | mobile | nitro |
| --- | --- | --- |
| PSS on Home after cold start [MB] | 296.2 / 299.1 / 285.5–302.0 (12) | 152.5 / 152.9 / 151.7–153.2 (12) |
| PSS after scroll test [MB] | 287.4 / 287.4 / 287.4–287.4 (1) | 159.5 / 159.5 / 159.5–159.5 (1) |
| PSS after stream test [MB] | 466.8 / 466.8 / 466.8–466.8 (1) | 204.5 / 204.5 / 204.5–204.5 (1) |

## Framestats pooled over all repetitions

Per-frame times from `dumpsys gfxinfo framestats` (Flags = 0 frames only). total = IntendedVsync->FrameCompleted; UI = IntendedVsync->SyncQueued (main thread, including the wait for it); RT = SyncStart->SwapBuffers; deadline = FrameDeadline (or 16.7 ms).

| App | Scenario | frames | past deadline % | UI > 16.7 ms % | total p50 / p90 / p99 [ms] | UI p50 / p90 / p99 [ms] | RT p50 / p90 [ms] |
| --- | --- | --- | --- | --- | --- | --- | --- |
| mobile | scroll | 1379 | 98.0 | 63.7 | 151.3 / 188.6 / 316.9 | 39.1 / 88.5 / 141.6 | 9.4 / 20.7 |
| mobile | stream | 1198 | 97.0 | 48.0 | 119.6 / 216.9 / 333.5 | 11.8 / 107.7 / 243.7 | 7.6 / 21.7 |
| nitro | scroll | 650 | 99.2 | 58.8 | 168.8 / 250.2 / 485.2 | 35.0 / 77.7 / 148.4 | 9.0 / 26.1 |
| nitro | stream | 749 | 98.9 | 7.6 | 58.6 / 117.3 / 283.6 | 1.9 / 10.8 / 131.9 | 3.6 / 14.8 |

## Other observations

- mobile: APK 107.6 MB; after am kill the launcher reopened the same thread 0/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times.
- nitro: APK 75.0 MB; after am kill the launcher reopened the same thread 0/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times.

- mobile warm-up cold start (excluded): [{"label":"warmup","totalTime":3453,"waitTime":3472,"launchState":"COLD","homeContentMs":2707,"homeContentFromProcMs":2640,"homeSeen":true}]
- nitro warm-up cold start (excluded): [{"label":"warmup","totalTime":1871,"waitTime":1998,"launchState":"COLD","homeContentMs":1986,"homeContentFromProcMs":1960,"homeSeen":true}]
