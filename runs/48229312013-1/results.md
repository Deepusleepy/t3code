# Android perf lab results

```
{
  "runner": "Linux 7.0.0-1018-aws x86_64, 4 vCPU, 15 GB RAM",
  "runId": "48229312013",
  "sha": "ae89fd5da5d4e71539745d48a420bb47c7af7360",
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
| Cold start TTID (am start -W TotalTime) [ms] | 3247 / 3361 / 3065–3371 (12) | 1976 / 2277 / 1834–2563 (12) | 3262 / 3486 / 3134–3511 (12) |
| Cold start to Home rows (START -> home-rows marker) [ms] | 2455 / 2606 / 2316–2622 (12) | 2160 / 2418 / 1918–2605 (12) | 2632 / 2757 / 2385–2758 (12) |
| Process start to Home rows [ms] | 2434 / 2569 / 2286–2594 (12) | 2125 / 2403 / 1865–2553 (12) | 2595 / 2704 / 2363–2721 (12) |

## Thread open (process alive)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| short thread (4 msgs): first open after launch [ms] | 1802 / 2088 / 1766–2088 (5) | 89 / 278 / 75–278 (5) | 1743 / 1956 / 1671–1956 (5) |
| 400-msg thread: first open after launch [ms] | 2234 / 2489 / 1760–2489 (5) | 110 / 353 / 103–353 (5) | 2098 / 2672 / 1777–2672 (5) |
| 3,000-msg thread: first open after launch [ms] | 2362 / 2663 / 2182–2663 (5) | 107 / 202 / 87–202 (5) | 1990 / 2373 / 1793–2373 (5) |
| 20 KB markdown reply: first open after launch [ms] | 2495 / 3052 / 1750–3052 (5) | 105 / 195 / 87–195 (5) | 2464 / 2553 / 2158–2553 (5) |
| short thread (4 msgs): reopen (cached) [ms] | — | 19 / 19 / 17–19 (6) | 922 / 1105 / 602–1105 (6) |
| 400-msg thread: reopen (cached) [ms] | — | 18 / 42 / 17–42 (6) | 1005 / 1255 / 622–1255 (6) |
| 3,000-msg thread: reopen (cached) [ms] | — | 17 / 30 / 16–30 (6) | 732 / 818 / 602–818 (6) |
| 20 KB markdown reply: reopen (cached) [ms] | — | 17 / 49 / 14–49 (6) | 1549 / 1910 / 1502–1910 (6) |

- mobile: short thread (4 msgs): reopen (cached): 6 of 6 samples had no value
- mobile: 400-msg thread: reopen (cached): 6 of 6 samples had no value
- mobile: 3,000-msg thread: reopen (cached): 6 of 6 samples had no value
- mobile: 20 KB markdown reply: reopen (cached): 6 of 6 samples had no value

## Thread open after process death

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| short thread (4 msgs): link -> rows [ms] | 3124 / 4352 / 2561–4352 (6) | 2489 / 2696 / 2304–2696 (6) | 3706 / 4027 / 2777–4027 (6) |
| 400-msg thread: link -> rows [ms] | 3037 / 4788 / 2540–4788 (6) | 2615 / 2707 / 2425–2707 (6) | 4188 / 4763 / 2553–4763 (6) |
| 3,000-msg thread: link -> rows [ms] | 4679 / 5525 / 3393–5525 (6) | 2492 / 2551 / 2368–2551 (6) | 3899 / 5310 / 3028–5310 (6) |
| 20 KB markdown reply: link -> rows [ms] | 4796 / 5072 / 4603–5072 (6) | 2372 / 2570 / 2336–2570 (6) | 5138 / 5569 / 4999–5569 (6) |
| short thread (4 msgs): TTID [ms] | 2629 / 2990 / 2568–2990 (6) | 1646 / 1838 / 1381–1838 (6) | 2644 / 2951 / 2196–2951 (6) |
| 400-msg thread: TTID [ms] | 2912 / 3034 / 2719–3034 (6) | 1763 / 1852 / 1584–1852 (6) | 2807 / 3153 / 2309–3153 (6) |
| 3,000-msg thread: TTID [ms] | 2743 / 2956 / 2540–2956 (6) | 1611 / 1667 / 1487–1667 (6) | 3069 / 3155 / 2169–3155 (6) |
| 20 KB markdown reply: TTID [ms] | 3028 / 3280 / 2569–3280 (6) | 1536 / 1749 / 1474–1749 (6) | 2896 / 3006 / 2259–3006 (6) |

## Jank: scrolling 3,000-msg thread

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| Janky frames [%] | 0.0 / 0.0 / 0.0–0.0 (5) | 98.5 / 99.3 / 97.1–99.3 (5) | 97.1 / 97.8 / 95.9–97.8 (5) |
| Frame time p50 [ms] | 4950 / 4950 / 4950–4950 (5) | 109 / 117 / 105–117 (5) | 101 / 101 / 93–101 (5) |
| Frame time p90 [ms] | 4950 / 4950 / 4950–4950 (5) | 150 / 150 / 150–150 (5) | 150 / 150 / 150–150 (5) |
| Frame time p99 [ms] | 4950 / 4950 / 4950–4950 (5) | 250 / 400 / 200–400 (5) | 200 / 200 / 200–200 (5) |
| Frames rendered | 0 / 0 / 0–0 (5) | 133 / 146 / 133–146 (5) | 278 / 288 / 270–288 (5) |
| framestats: frames | 0 / 0 / 0–0 (5) | 133 / 146 / 133–146 (5) | 278 / 289 / 270–289 (5) |
| framestats: frames per second of wall time [fps] | 0.0 / 0.0 / 0.0–0.0 (5) | 7.9 / 8.3 / 7.8–8.3 (5) | 13.9 / 14.0 / 13.3–14.0 (5) |
| framestats: frames past deadline [%] | — | 99.2 / 100.0 / 97.8–100.0 (5) | 98.1 / 98.9 / 96.5–98.9 (5) |
| framestats: frames whose UI-thread part > 16.7 ms [%] | — | 60.9 / 62.3 / 58.6–62.3 (5) | 62.2 / 63.7 / 58.9–63.7 (5) |
| framestats: frame total p50 [ms] | — | 171 / 173 / 170–173 (5) | 151 / 153 / 140–153 (5) |
| framestats: frame total p90 [ms] | — | 241 / 254 / 235–254 (5) | 188 / 188 / 185–188 (5) |
| framestats: frame total p99 [ms] | — | 504 / 554 / 334–554 (5) | 254 / 267 / 239–267 (5) |
| framestats: UI-thread part p50 [ms] | — | 35 / 41 / 34–41 (5) | 38 / 41 / 33–41 (5) |
| framestats: UI-thread part p90 [ms] | — | 79 / 86 / 77–86 (5) | 81 / 85 / 78–85 (5) |
| framestats: UI-thread part p99 [ms] | — | 143 / 171 / 118–171 (5) | 131 / 133 / 127–133 (5) |
| framestats: RenderThread part p50 [ms] | — | 10 / 10 / 8–10 (5) | 9 / 9 / 8–9 (5) |
| framestats: RenderThread part p90 [ms] | — | 27 / 27 / 24–27 (5) | 20 / 22 / 19–22 (5) |
| framestats: swap+GPU part p50 [ms] | — | 57 / 60 / 57–60 (5) | 52 / 52 / 50–52 (5) |
| framestats: swap+GPU part p90 [ms] | — | 76 / 78 / 75–78 (5) | 67 / 68 / 66–68 (5) |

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
| Janky frames [%] | 97.6 / 99.1 / 97.1–99.1 (5) | 95.9 / 98.0 / 93.9–98.0 (5) | 92.0 / 94.7 / 90.4–94.7 (5) |
| Frame time p50 [ms] | 93 / 113 / 93–113 (5) | 53 / 53 / 53–53 (5) | 77 / 85 / 77–85 (5) |
| Frame time p90 [ms] | 200 / 200 / 200–200 (5) | 85 / 89 / 81–89 (5) | 129 / 150 / 125–150 (5) |
| Frame time p99 [ms] | 350 / 400 / 350–400 (5) | 200 / 200 / 150–200 (5) | 200 / 250 / 150–250 (5) |
| Frames rendered | 218 / 223 / 206–223 (5) | 150 / 152 / 146–152 (5) | 376 / 396 / 374–396 (5) |
| Stream wall time (server) [ms] | 22995 / 23283 / 22643–23283 (5) | 22913 / 23185 / 22866–23185 (5) | 22795 / 23269 / 22464–23269 (5) |
| framestats: frames | 222 / 225 / 209–225 (5) | 150 / 152 / 146–152 (5) | 380 / 403 / 375–403 (5) |
| framestats: frames per second of wall time [fps] | 9.0 / 9.1 / 8.6–9.1 (5) | 6.1 / 6.2 / 5.9–6.2 (5) | 15.6 / 16.1 / 15.4–16.1 (5) |
| framestats: frames past deadline [%] | 97.2 / 99.1 / 96.9–99.1 (5) | 97.3 / 98.7 / 96.7–98.7 (5) | 92.8 / 95.3 / 90.8–95.3 (5) |
| framestats: frames whose UI-thread part > 16.7 ms [%] | 52.0 / 55.4 / 45.9–55.4 (5) | 10.0 / 11.5 / 8.2–11.5 (5) | 55.5 / 60.0 / 53.4–60.0 (5) |
| framestats: frame total p50 [ms] | 134 / 150 / 119–150 (5) | 63 / 64 / 57–64 (5) | 119 / 122 / 112–122 (5) |
| framestats: frame total p90 [ms] | 253 / 268 / 248–268 (5) | 108 / 124 / 100–124 (5) | 169 / 184 / 162–184 (5) |
| framestats: frame total p99 [ms] | 424 / 4412812700311 / 367–4412812700311 (5) | 275 / 286 / 236–286 (5) | 254 / 287 / 249–287 (5) |
| framestats: UI-thread part p50 [ms] | 19 / 26 / 13–26 (5) | 2 / 3 / 2–3 (5) | 26 / 29 / 21–29 (5) |
| framestats: UI-thread part p90 [ms] | 135 / 150 / 121–150 (5) | 17 / 24 / 14–24 (5) | 66 / 69 / 64–69 (5) |
| framestats: UI-thread part p99 [ms] | 339 / 372 / 304–372 (5) | 130 / 154 / 97–154 (5) | 150 / 157 / 136–157 (5) |
| framestats: RenderThread part p50 [ms] | 9 / 10 / 8–10 (5) | 3 / 4 / 3–4 (5) | 7 / 9 / 7–9 (5) |
| framestats: RenderThread part p90 [ms] | 24 / 27 / 24–27 (5) | 13 / 15 / 10–15 (5) | 21 / 22 / 19–22 (5) |
| framestats: swap+GPU part p50 [ms] | 53 / 56 / 51–56 (5) | 45 / 46 / 45–46 (5) | 42 / 44 / 41–44 (5) |
| framestats: swap+GPU part p90 [ms] | 78 / 83 / 77–83 (5) | 61 / 65 / 56–65 (5) | 62 / 65 / 60–65 (5) |

## Resume

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| After 10 s in background: launcher TotalTime [ms] | 778 / 1080 / 458–1080 (5) | 530 / 744 / 322–744 (5) | 693 / 1040 / 509–1040 (5) |
| After am kill: launcher TotalTime [ms] | 2919 / 3139 / 2780–3139 (5) | 1447 / 1650 / 1345–1650 (5) | 2684 / 2921 / 2469–2921 (5) |
| After am kill: START -> same thread's rows [ms] | — | — | 3072 / 4494 / 2698–4494 (5) |
| After am kill: START -> Home rows [ms] | 2206 / 2474 / 2106–2474 (5) | 1570 / 1788 / 1529–1788 (5) | — |

- mobile: After am kill: START -> same thread's rows: 5 of 5 samples had no value
- nitro: After am kill: START -> same thread's rows: 5 of 5 samples had no value
- mobile-variant: After am kill: START -> Home rows: 5 of 5 samples had no value

## Memory

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| PSS on Home after cold start [MB] | 290.3 / 298.5 / 281.5–298.7 (12) | 152.9 / 153.3 / 152.3–153.4 (12) | 293.4 / 300.8 / 282.6–302.8 (12) |
| PSS after scroll test [MB] | 273.4 / 273.4 / 273.4–273.4 (1) | 160.1 / 160.1 / 160.1–160.1 (1) | 286.1 / 286.1 / 286.1–286.1 (1) |
| PSS after stream test [MB] | 466.7 / 466.7 / 466.7–466.7 (1) | 204.8 / 204.8 / 204.8–204.8 (1) | 449.8 / 449.8 / 449.8–449.8 (1) |

## Framestats pooled over all repetitions

Per-frame times from `dumpsys gfxinfo framestats` (Flags = 0 frames only). total = IntendedVsync->FrameCompleted; UI = IntendedVsync->SyncQueued (main thread, including the wait for it); RT = SyncStart->SwapBuffers; deadline = FrameDeadline (or 16.7 ms).

| App | Scenario | frames | past deadline % | UI > 16.7 ms % | total p50 / p90 / p99 [ms] | UI p50 / p90 / p99 [ms] | RT p50 / p90 [ms] |
| --- | --- | --- | --- | --- | --- | --- | --- |
| mobile | scroll | 0 | — | — | — / — / — | — / — / — | — / — |
| mobile | stream | 1096 | 97.7 | 50.8 | 134.1 / 254.2 / 433.5 | 17.5 / 134.9 / 351.3 | 8.8 / 25.3 |
| nitro | scroll | 682 | 99.3 | 60.7 | 171.5 / 245.2 / 509.5 | 36.2 / 81.3 / 142.9 | 9.5 / 26.1 |
| nitro | stream | 748 | 97.6 | 10.0 | 61.6 / 113.9 / 277.1 | 2.4 / 17.6 / 129.6 | 3.3 / 13.1 |
| mobile-variant | scroll | 1397 | 97.9 | 62.1 | 150.7 / 187.3 / 253.8 | 37.7 / 81.6 / 129.5 | 8.7 / 20.5 |
| mobile-variant | stream | 1920 | 93.2 | 56.3 | 118.5 / 170.3 / 254.0 | 25.4 / 66.1 / 146.0 | 7.6 / 20.8 |

## Other observations

- mobile: APK 107.6 MB; after am kill the launcher reopened the same thread 0/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times.
- nitro: APK 75.0 MB; after am kill the launcher reopened the same thread 0/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times.
- mobile-variant: APK 107.7 MB; after am kill the launcher reopened the same thread 5/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times.

- mobile warm-up cold start (excluded): [{"label":"warmup","totalTime":3755,"waitTime":3756,"launchState":"COLD","homeContentMs":2936,"homeContentFromProcMs":2890,"homeSeen":true}]
- nitro warm-up cold start (excluded): [{"label":"warmup","totalTime":2022,"waitTime":2028,"launchState":"COLD","homeContentMs":2200,"homeContentFromProcMs":2110,"homeSeen":true}]
- mobile-variant warm-up cold start (excluded): [{"label":"warmup","totalTime":3318,"waitTime":3323,"launchState":"COLD","homeContentMs":2531,"homeContentFromProcMs":2506,"homeSeen":true}]
