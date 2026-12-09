# Android perf lab results

```
{
  "runner": "Linux 7.0.0-1020-azure x86_64, 4 vCPU, 15 GB RAM",
  "runId": "48234929908",
  "sha": "b6740c9cee9a6c59925299ddee3c5e5aad3c96f7",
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
| Cold start TTID (am start -W TotalTime) [ms] | 4141 / 4361 / 3718–4500 (12) | 2594 / 2861 / 2393–2947 (12) | 4265 / 4512 / 3814–4830 (12) |
| Cold start to Home rows (START -> home-rows marker) [ms] | 2961 / 3164 / 2604–3233 (12) | 2783 / 2966 / 2525–3091 (12) | 3219 / 3352 / 2917–3662 (12) |
| Process start to Home rows [ms] | 2902 / 3069 / 2575–3183 (12) | 2744 / 2925 / 2475–3064 (12) | 3169 / 3333 / 2840–3639 (12) |

## Thread open, process alive (in-app thread-rows marker; fires before the draw, see notes)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| short thread (4 msgs): first open after launch [ms] | 3291 / 3755 / 2691–3755 (5) | 122 / 608 / 101–608 (5) | 2714 / 3239 / 2637–3239 (5) |
| 400-msg thread: first open after launch [ms] | 3456 / 3662 / 2586–3662 (5) | 144 / 408 / 123–408 (5) | 3797 / 4130 / 3350–4130 (5) |
| 3,000-msg thread: first open after launch [ms] | 3169 / 3970 / 2776–3970 (5) | 139 / 394 / 103–394 (5) | 3580 / 3742 / 3328–3742 (5) |
| 20 KB markdown reply: first open after launch [ms] | 3967 / 4366 / 3619–4366 (5) | 123 / 259 / 118–259 (5) | 4149 / 4596 / 3650–4596 (5) |
| short thread (4 msgs): reopen (cached) [ms] | — | 21 / 23 / 17–23 (6) | 1093 / 1451 / 822–1451 (6) |
| 400-msg thread: reopen (cached) [ms] | — | 23 / 30 / 20–30 (6) | 1349 / 1795 / 1185–1795 (6) |
| 3,000-msg thread: reopen (cached) [ms] | — | 21 / 24 / 19–24 (6) | 1218 / 2473 / 882–2473 (6) |
| 20 KB markdown reply: reopen (cached) [ms] | — | 21 / 32 / 17–32 (6) | 2556 / 2885 / 1725–2885 (6) |

- mobile: short thread (4 msgs): reopen (cached): 6 of 6 samples had no value
- mobile: 400-msg thread: reopen (cached): 6 of 6 samples had no value
- mobile: 3,000-msg thread: reopen (cached): 6 of 6 samples had no value
- mobile: 20 KB markdown reply: reopen (cached): 6 of 6 samples had no value

## Thread open after process death (in-app marker / TTID)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| short thread (4 msgs): link -> thread-rows marker [ms] | 5124 / 5741 / 3330–5741 (6) | 2816 / 3263 / 2698–3263 (6) | 5075 / 5734 / 3795–5734 (6) |
| 400-msg thread: link -> thread-rows marker [ms] | 4327 / 5745 / 3377–5745 (6) | 3038 / 3241 / 2861–3241 (6) | 6378 / 7754 / 5168–7754 (6) |
| 3,000-msg thread: link -> thread-rows marker [ms] | 4630 / 6563 / 3308–6563 (6) | 3052 / 3365 / 2983–3365 (6) | 6369 / 6838 / 6034–6838 (6) |
| 20 KB markdown reply: link -> thread-rows marker [ms] | 5916 / 7015 / 5424–7015 (6) | 3030 / 3160 / 2785–3160 (6) | 7343 / 8150 / 6531–8150 (6) |
| short thread (4 msgs): TTID [ms] | 3445 / 3721 / 3216–3721 (6) | 1771 / 2168 / 1637–2168 (6) | 3207 / 3891 / 2466–3891 (6) |
| 400-msg thread: TTID [ms] | 3603 / 3968 / 3125–3968 (6) | 1999 / 2040 / 1808–2040 (6) | 3646 / 4100 / 2614–4100 (6) |
| 3,000-msg thread: TTID [ms] | 3578 / 3790 / 3249–3790 (6) | 1944 / 2065 / 1801–2065 (6) | 3935 / 4297 / 3005–4297 (6) |
| 20 KB markdown reply: TTID [ms] | 3586 / 4466 / 3350–4466 (6) | 1858 / 2132 / 1660–2132 (6) | 3392 / 4166 / 2911–4166 (6) |

## Jank: scrolling 3,000-msg thread

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| Janky frames [%] | 0.0 / 0.0 / 0.0–0.0 (5) | 99.2 / 100.0 / 97.4–100.0 (5) | 99.2 / 99.6 / 98.8–99.6 (5) |
| Frame time p50 [ms] | 4950 / 4950 / 4950–4950 (5) | 125 / 129 / 121–129 (5) | 125 / 125 / 121–125 (5) |
| Frame time p90 [ms] | 4950 / 4950 / 4950–4950 (5) | 150 / 200 / 150–200 (5) | 150 / 200 / 150–200 (5) |
| Frame time p99 [ms] | 4950 / 4950 / 4950–4950 (5) | 350 / 450 / 300–450 (5) | 250 / 300 / 250–300 (5) |
| Frames rendered | 0 / 0 / 0–0 (5) | 117 / 121 / 116–121 (5) | 251 / 263 / 249–263 (5) |
| framestats: frames | 0 / 0 / 0–0 (5) | 117 / 121 / 116–121 (5) | 251 / 263 / 249–263 (5) |
| framestats: frames per second of wall time [fps] | 0.0 / 0.0 / 0.0–0.0 (5) | 6.9 / 7.0 / 6.8–7.0 (5) | 11.7 / 12.0 / 11.5–12.0 (5) |
| framestats: frames past deadline [%] | — | 99.2 / 100.0 / 98.3–100.0 (5) | 99.6 / 100.0 / 99.6–100.0 (5) |
| framestats: frames whose UI-thread part > 16.7 ms [%] | — | 54.7 / 57.9 / 54.3–57.9 (5) | 65.3 / 66.2 / 62.2–66.2 (5) |
| framestats: frame total p50 [ms] | — | 201 / 202 / 189–202 (5) | 185 / 185 / 175–185 (5) |
| framestats: frame total p90 [ms] | — | 304 / 317 / 271–317 (5) | 235 / 239 / 234–239 (5) |
| framestats: frame total p99 [ms] | — | 457 / 667 / 426–667 (5) | 384 / 654 / 337–654 (5) |
| framestats: UI-thread part p50 [ms] | — | 43 / 46 / 41–46 (5) | 48 / 49 / 41–49 (5) |
| framestats: UI-thread part p90 [ms] | — | 95 / 101 / 83–101 (5) | 107 / 122 / 97–122 (5) |
| framestats: UI-thread part p99 [ms] | — | 166 / 180 / 143–180 (5) | 164 / 186 / 156–186 (5) |
| framestats: RenderThread part p50 [ms] | — | 10 / 12 / 9–12 (5) | 12 / 13 / 11–13 (5) |
| framestats: RenderThread part p90 [ms] | — | 33 / 35 / 31–35 (5) | 25 / 26 / 24–26 (5) |
| framestats: swap+GPU part p50 [ms] | — | 67 / 69 / 62–69 (5) | 63 / 64 / 62–64 (5) |
| framestats: swap+GPU part p90 [ms] | — | 90 / 96 / 85–96 (5) | 79 / 80 / 77–80 (5) |

- mobile: framestats: frames past deadline: 5 of 5 samples had no value
- mobile: framestats: frames whose UI-thread part > 16.7 ms: 5 of 5 samples had no value
- mobile: framestats: frame total p50: 5 of 5 samples had no value
- mobile: framestats: frame total p90: 5 of 5 samples had no value
- mobile: framestats: frame total p99: 5 of 5 samples had no value
- mobile: framestats: UI-thread part p50: 5 of 5 samples had no value
- mobile: framestats: UI-thread part p90: 5 of 5 samples had no value
- mobile: framestats: UI-thread part p99: 5 of 5 samples had no value
- mobile: framestats: RenderThread part p50: 5 of 5 samples had no value
- mobile: framestats: RenderThread part p90: 5 of 5 samples had no value
- mobile: framestats: swap+GPU part p50: 5 of 5 samples had no value
- mobile: framestats: swap+GPU part p90: 5 of 5 samples had no value

## Jank: streaming 20 KB reply

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| Janky frames [%] | 99.5 / 100.0 / 99.0–100.0 (5) | 98.7 / 100.0 / 94.0–100.0 (5) | 96.4 / 97.7 / 95.1–97.7 (5) |
| Frame time p50 [ms] | 150 / 150 / 129–150 (5) | 57 / 61 / 57–61 (5) | 113 / 125 / 105–125 (5) |
| Frame time p90 [ms] | 300 / 300 / 250–300 (5) | 101 / 109 / 93–109 (5) | 150 / 150 / 150–150 (5) |
| Frame time p99 [ms] | 450 / 550 / 450–550 (5) | 300 / 350 / 300–350 (5) | 300 / 450 / 250–450 (5) |
| Frames rendered | 192 / 205 / 189–205 (5) | 148 / 151 / 143–151 (5) | 304 / 308 / 299–308 (5) |
| Stream wall time (server) [ms] | 22832 / 23673 / 22480–23673 (5) | 23044 / 23345 / 22643–23345 (5) | 23154 / 23277 / 22713–23277 (5) |
| framestats: frames | 195 / 206 / 189–206 (5) | 148 / 151 / 143–151 (5) | 306 / 313 / 297–313 (5) |
| framestats: frames per second of wall time [fps] | 8.0 / 8.2 / 7.6–8.2 (5) | 6.0 / 6.2 / 5.8–6.2 (5) | 12.3 / 12.6 / 12.2–12.6 (5) |
| framestats: frames past deadline [%] | 99.5 / 100.0 / 98.5–100.0 (5) | 99.3 / 100.0 / 98.7–100.0 (5) | 96.8 / 98.0 / 96.1–98.0 (5) |
| framestats: frames whose UI-thread part > 16.7 ms [%] | 58.7 / 68.4 / 54.7–68.4 (5) | 11.7 / 12.6 / 10.0–12.6 (5) | 65.7 / 75.4 / 62.8–75.4 (5) |
| framestats: frame total p50 [ms] | 206 / 218 / 186–218 (5) | 73 / 74 / 72–74 (5) | 168 / 185 / 154–185 (5) |
| framestats: frame total p90 [ms] | 353 / 384 / 338–384 (5) | 138 / 151 / 133–151 (5) | 241 / 254 / 234–254 (5) |
| framestats: frame total p99 [ms] | 497 / 586 / 474–586 (5) | 357 / 433 / 352–433 (5) | 401 / 526 / 317–526 (5) |
| framestats: UI-thread part p50 [ms] | 49 / 57 / 27–57 (5) | 3 / 3 / 2–3 (5) | 42 / 55 / 40–55 (5) |
| framestats: UI-thread part p90 [ms] | 180 / 195 / 155–195 (5) | 22 / 22 / 11–22 (5) | 98 / 102 / 89–102 (5) |
| framestats: UI-thread part p99 [ms] | 423 / 511 / 399–511 (5) | 186 / 259 / 170–259 (5) | 220 / 295 / 210–295 (5) |
| framestats: RenderThread part p50 [ms] | 13 / 15 / 11–15 (5) | 4 / 5 / 3–5 (5) | 12 / 12 / 10–12 (5) |
| framestats: RenderThread part p90 [ms] | 54 / 66 / 43–66 (5) | 15 / 21 / 13–21 (5) | 28 / 32 / 27–32 (5) |
| framestats: swap+GPU part p50 [ms] | 71 / 72 / 69–72 (5) | 51 / 52 / 50–52 (5) | 59 / 62 / 56–62 (5) |
| framestats: swap+GPU part p90 [ms] | 97 / 102 / 95–102 (5) | 71 / 76 / 69–76 (5) | 81 / 86 / 78–86 (5) |

## Resume

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| After 10 s in background: launcher TotalTime [ms] | 1083 / 1179 / 722–1179 (5) | 689 / 764 / 396–764 (5) | 847 / 1114 / 687–1114 (5) |
| After am kill: launcher TotalTime [ms] | 3703 / 3906 / 3612–3906 (5) | 1530 / 1888 / 1505–1888 (5) | 3472 / 3933 / 3257–3933 (5) |
| After am kill: START -> same thread's rows [ms] | — | — | 5896 / 6595 / 3989–6595 (5) |
| After am kill: START -> Home rows [ms] | 2642 / 2753 / 2522–2753 (5) | 1673 / 2038 / 1663–2038 (5) | — |

- mobile: After am kill: START -> same thread's rows: 5 of 5 samples had no value
- nitro: After am kill: START -> same thread's rows: 5 of 5 samples had no value
- mobile-variant: After am kill: START -> Home rows: 5 of 5 samples had no value

## Visually complete (screen captures, START -> content band stable)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| cold start -> Home visually complete [ms] | 6937 / 7293 / 1015–7293 (5) | 5505 / 5645 / 5164–5645 (5) | 5923 / 7939 / 865–7939 (5) |
| cold start: home-rows marker in the same runs [ms] | 3358 / 3640 / 3032–3640 (5) | 2267 / 2378 / 2136–2378 (5) | 3052 / 3052 / 3052–3052 (1) |
| short thread: first open after launch, visually complete [ms] | 2718 / 2718 / 2718–2718 (1) | 1800 / 1800 / 1800–1800 (1) | 3012 / 3012 / 3012–3012 (1) |
| short thread: reopen (cached), visually complete [ms] | 2588 / 2920 / 1973–2920 (5) | 778 / 1068 / 627–1068 (5) | 2559 / 2907 / 2431–2907 (5) |
| short thread: reopen (cached), marker in the same runs [ms] | 1416 / 1892 / 920–1892 (5) | 29 / 54 / 23–54 (5) | 1518 / 2241 / 1185–2241 (5) |
| 400-msg thread: first open after launch, visually complete [ms] | 3221 / 3221 / 3221–3221 (1) | 1518 / 1518 / 1518–1518 (1) | 3700 / 3700 / 3700–3700 (1) |
| 400-msg thread: reopen (cached), visually complete [ms] | 2989 / 3400 / 1918–3400 (5) | 656 / 1056 / 627–1056 (5) | 2648 / 3093 / 1593–3093 (5) |
| 400-msg thread: reopen (cached), marker in the same runs [ms] | 2800 / 2951 / 1480–2951 (5) | 35 / 87 / 30–87 (5) | 2314 / 2839 / 1413–2839 (5) |
| 3,000-msg thread: first open after launch, visually complete [ms] | 3194 / 3194 / 3194–3194 (1) | 1420 / 1420 / 1420–1420 (1) | 4231 / 4231 / 4231–4231 (1) |
| 3,000-msg thread: reopen (cached), visually complete [ms] | 3490 / 4032 / 2702–4032 (5) | 661 / 996 / 592–996 (5) | 2338 / 2558 / 1610–2558 (5) |
| 3,000-msg thread: reopen (cached), marker in the same runs [ms] | 3125 / 3881 / 2234–3881 (5) | 32 / 56 / 26–56 (5) | 1588 / 2523 / 1325–2523 (5) |
| 20 KB markdown reply: first open after launch, visually complete [ms] | 2577 / 2577 / 2577–2577 (1) | 1926 / 1926 / 1926–1926 (1) | 2839 / 2839 / 2839–2839 (1) |
| 20 KB markdown reply: reopen (cached), visually complete [ms] | 3146 / 4131 / 1101–4131 (5) | 706 / 805 / 508–805 (5) | 3490 / 4140 / 3110–4140 (5) |
| 20 KB markdown reply: reopen (cached), marker in the same runs [ms] | 3145 / 4025 / 2684–4025 (5) | 33 / 61 / 25–61 (5) | 3137 / 3555 / 2910–3555 (5) |
| 400-msg thread: link after process death, visually complete [ms] | 8231 / 9252 / 7577–9252 (5) | 4525 / 5580 / 4252–5580 (5) | 6749 / 7378 / 966–7378 (5) |
| 400-msg thread: link after process death, marker in the same runs [ms] | 6922 / 8680 / 4395–8680 (5) | 3378 / 3615 / 3304–3615 (5) | 6517 / 8692 / 6398–8692 (5) |
| 20 KB markdown reply: link after process death, visually complete [ms] | 1242 / 1392 / 953–1392 (5) | 5255 / 5447 / 5091–5447 (5) | 631 / 9561 / 415–9561 (5) |
| 20 KB markdown reply: link after process death, marker in the same runs [ms] | 8512 / 9726 / 5123–9726 (5) | 3565 / 3780 / 3458–3780 (5) | 7456 / 8525 / 7383–8525 (5) |
| capture interval (resolution), cold-start runs [ms] | 241 / 277 / 218–277 (5) | 170 / 179 / 156–179 (5) | 332 / 456 / 220–456 (5) |
| capture interval (resolution), cached 400-msg runs [ms] | 362 / 477 / 161–477 (5) | 149 / 152 / 147–152 (5) | 200 / 359 / 179–359 (5) |

- mobile-variant: cold start: home-rows marker in the same runs: 4 of 5 samples had no value

## Memory

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| PSS on Home after cold start [MB] | 294.8 / 298.8 / 286.1–305.4 (12) | 152.5 / 152.7 / 151.8–152.8 (12) | 293.2 / 304.1 / 283.8–306.1 (12) |
| PSS after scroll test [MB] | 267.0 / 267.0 / 267.0–267.0 (1) | 158.6 / 158.6 / 158.6–158.6 (1) | 275.3 / 275.3 / 275.3–275.3 (1) |
| PSS after stream test [MB] | 482.5 / 482.5 / 482.5–482.5 (1) | 202.8 / 202.8 / 202.8–202.8 (1) | 461.4 / 461.4 / 461.4–461.4 (1) |

## Framestats pooled over all repetitions

Per-frame times from `dumpsys gfxinfo framestats` (Flags = 0 frames only). total = IntendedVsync->FrameCompleted; UI = IntendedVsync->SyncQueued (main thread, including the wait for it); RT = SyncStart->SwapBuffers; deadline = FrameDeadline (or 16.7 ms).

| App | Scenario | frames | past deadline % | UI > 16.7 ms % | total p50 / p90 / p99 [ms] | UI p50 / p90 / p99 [ms] | RT p50 / p90 [ms] |
| --- | --- | --- | --- | --- | --- | --- | --- |
| mobile | scroll | 0 | — | — | — / — / — | — / — / — | — / — |
| mobile | stream | 979 | 99.5 | 60.5 | 205.8 / 355.5 / 500.1 | 49.5 / 181.3 / 421.0 | 12.7 / 56.1 |
| nitro | scroll | 588 | 99.3 | 55.4 | 200.5 / 300.4 / 666.8 | 42.7 / 91.0 / 180.3 | 10.2 / 32.7 |
| nitro | stream | 737 | 99.5 | 11.3 | 72.8 / 138.1 / 356.6 | 2.7 / 20.1 / 186.2 | 3.8 / 17.7 |
| mobile-variant | scroll | 1271 | 99.8 | 64.8 | 184.2 / 235.0 / 401.9 | 46.6 / 107.1 / 173.2 | 11.9 / 25.2 |
| mobile-variant | stream | 1534 | 96.9 | 67.1 | 168.9 / 250.2 / 391.4 | 46.0 / 96.6 / 220.0 | 11.9 / 28.2 |

## Other observations

- mobile: APK 107.6 MB; after am kill the launcher reopened the same thread 0/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times.
- nitro: APK 75.0 MB; after am kill the launcher reopened the same thread 0/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times.
- mobile-variant: APK 107.7 MB; after am kill the launcher reopened the same thread 5/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times.

- mobile warm-up cold start (excluded): [{"label":"warmup","totalTime":4280,"waitTime":4287,"launchState":"COLD","homeContentMs":3039,"homeContentFromProcMs":2955,"homeSeen":true}]
- nitro warm-up cold start (excluded): [{"label":"warmup","totalTime":2740,"waitTime":2743,"launchState":"COLD","homeContentMs":2954,"homeContentFromProcMs":2854,"homeSeen":true}]
- mobile-variant warm-up cold start (excluded): [{"label":"warmup","totalTime":4042,"waitTime":4044,"launchState":"COLD","homeContentMs":2986,"homeContentFromProcMs":2920,"homeSeen":true}]
