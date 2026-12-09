# Android perf lab results

```
{
  "runner": "Linux 7.0.0-1020-azure x86_64, 4 vCPU, 15 GB RAM",
  "runId": "48242589631",
  "sha": "7ce7d2ab4ec9e81124d8f64e53e00d586998bb07",
  "emulator": "sdk_gphone64_x86_64 API 36 x86_64, Physical size: 1440x3120 Override size: 1080x2340 , Physical density: 560 Override density: 420 ",
  "gpu": "emulation / ",
  "emulatorCores": "4",
  "emulatorMemKb": "4013820",
  "refreshRate": "fps=60.000004"
}
```

Each cell: median / p90 / min–max (n). p90 is nearest-rank. Frame rows (gfxinfo and framestats) are per-repetition values (one value per scroll or stream run) aggregated across repetitions. `—` = not measured or no sample. `n` counts samples with a value; misses are listed under each table.


## Startup

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| Cold start TTID (am start -W TotalTime) [ms] | 3223 / 3445 / 2914–3453 (12) | 1858 / 1971 / 1792–1994 (12) | 3267 / 3470 / 3017–3482 (12) |
| Cold start to Home rows (START -> home-rows marker) [ms] | 2499 / 2679 / 2141–2693 (12) | 1972 / 2091 / 1893–2106 (12) | 2511 / 2637 / 2350–2769 (12) |
| Process start to Home rows [ms] | 2454 / 2645 / 2114–2670 (12) | 1956 / 2060 / 1843–2073 (12) | 2481 / 2606 / 2323–2717 (12) |

## Thread open, process alive (in-app thread-rows marker; fires before the draw, see notes)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| short thread (4 msgs): first open after launch [ms] | 1915 / 2385 / 1729–2385 (5) | 102 / 437 / 79–437 (5) | 2247 / 2402 / 1933–2402 (5) |
| 400-msg thread: first open after launch [ms] | 2107 / 2641 / 1946–2641 (5) | 96 / 299 / 83–299 (5) | 2404 / 2616 / 2208–2616 (5) |
| 3,000-msg thread: first open after launch [ms] | 2337 / 2537 / 2273–2537 (5) | 116 / 201 / 83–201 (5) | 2384 / 2898 / 2059–2898 (5) |
| 20 KB markdown reply: first open after launch [ms] | 2806 / 3036 / 2568–3036 (5) | 107 / 164 / 73–164 (5) | 2680 / 2969 / 2529–2969 (5) |
| short thread (4 msgs): reopen (cached) [ms] | 701 / 1009 / 411–1009 (6) | 17 / 28 / 13–28 (6) | 740 / 881 / 500–881 (6) |
| 400-msg thread: reopen (cached) [ms] | 841 / 1378 / 612–1378 (6) | 19 / 23 / 13–23 (6) | 1001 / 1541 / 652–1541 (6) |
| 3,000-msg thread: reopen (cached) [ms] | 837 / 1605 / 618–1605 (6) | 16 / 39 / 14–39 (6) | 798 / 2008 / 767–2008 (6) |
| 20 KB markdown reply: reopen (cached) [ms] | 1653 / 2173 / 1448–2173 (6) | 19 / 32 / 14–32 (6) | 1672 / 1904 / 1430–1904 (6) |

## Thread open after process death (in-app marker / TTID)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| short thread (4 msgs): link -> thread-rows marker [ms] | 2964 / 4119 / 2749–4119 (6) | 2471 / 2615 / 1948–2615 (6) | 3756 / 4356 / 2714–4356 (6) |
| 400-msg thread: link -> thread-rows marker [ms] | 3001 / 3408 / 2733–3408 (6) | 2520 / 3257 / 2387–3257 (6) | 4569 / 5054 / 3084–5054 (6) |
| 3,000-msg thread: link -> thread-rows marker [ms] | 4335 / 5191 / 3116–5191 (6) | 2467 / 2603 / 1996–2603 (6) | 4222 / 4560 / 2503–4560 (6) |
| 20 KB markdown reply: link -> thread-rows marker [ms] | 4549 / 5345 / 3296–5345 (6) | 2438 / 2520 / 2401–2520 (6) | 4698 / 5393 / 2845–5393 (6) |
| short thread (4 msgs): TTID [ms] | 2797 / 3040 / 2584–3040 (6) | 1537 / 1710 / 1476–1710 (6) | 2713 / 3028 / 1972–3028 (6) |
| 400-msg thread: TTID [ms] | 2940 / 3181 / 2629–3181 (6) | 1586 / 2100 / 1454–2100 (6) | 2974 / 3247 / 2787–3247 (6) |
| 3,000-msg thread: TTID [ms] | 2854 / 2961 / 2735–2961 (6) | 1575 / 1694 / 1431–1694 (6) | 2803 / 3011 / 2405–3011 (6) |
| 20 KB markdown reply: TTID [ms] | 2743 / 3532 / 2601–3532 (6) | 1564 / 1602 / 1475–1602 (6) | 3401 / 3931 / 2281–3931 (6) |

## Jank: scrolling 3,000-msg thread

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| Janky frames [%] | 97.1 / 97.6 / 95.3–97.6 (5) | 97.1 / 100.0 / 94.3–100.0 (5) | 96.3 / 98.6 / 95.8–98.6 (5) |
| Frame time p50 [ms] | 97 / 105 / 97–105 (5) | 97 / 101 / 97–101 (5) | 97 / 97 / 93–97 (5) |
| Frame time p90 [ms] | 150 / 150 / 150–150 (5) | 150 / 150 / 150–150 (5) | 150 / 150 / 150–150 (5) |
| Frame time p99 [ms] | 200 / 250 / 200–250 (5) | 200 / 250 / 200–250 (5) | 200 / 200 / 150–200 (5) |
| Frames rendered | 281 / 296 / 277–296 (5) | 142 / 148 / 140–148 (5) | 288 / 294 / 268–294 (5) |
| framestats: frames | 281 / 296 / 277–296 (5) | 142 / 148 / 140–148 (5) | 288 / 294 / 268–294 (5) |
| framestats: frames per second of wall time [fps] | 14.1 / 14.7 / 14.1–14.7 (5) | 8.6 / 9.0 / 8.5–9.0 (5) | 14.5 / 14.6 / 13.9–14.6 (5) |
| framestats: frames past deadline [%] | 97.5 / 97.9 / 96.3–97.9 (5) | 97.9 / 100.0 / 95.7–100.0 (5) | 97.1 / 98.3 / 96.3–98.3 (5) |
| framestats: frames whose UI-thread part > 16.7 ms [%] | 64.3 / 68.7 / 61.7–68.7 (5) | 60.0 / 62.7 / 57.3–62.7 (5) | 63.0 / 65.6 / 58.6–65.6 (5) |
| framestats: frame total p50 [ms] | 142 / 152 / 138–152 (5) | 153 / 158 / 151–158 (5) | 140 / 143 / 137–143 (5) |
| framestats: frame total p90 [ms] | 185 / 187 / 179–187 (5) | 234 / 236 / 226–236 (5) | 185 / 187 / 183–187 (5) |
| framestats: frame total p99 [ms] | 304 / 383 / 252–383 (5) | 318 / 325 / 300–325 (5) | 267 / 570 / 235–570 (5) |
| framestats: UI-thread part p50 [ms] | 38 / 43 / 35–43 (5) | 31 / 37 / 26–37 (5) | 37 / 40 / 31–40 (5) |
| framestats: UI-thread part p90 [ms] | 80 / 91 / 80–91 (5) | 71 / 74 / 70–74 (5) | 81 / 83 / 75–83 (5) |
| framestats: UI-thread part p99 [ms] | 135 / 141 / 127–141 (5) | 121 / 137 / 101–137 (5) | 130 / 135 / 127–135 (5) |
| framestats: RenderThread part p50 [ms] | 9 / 10 / 9–10 (5) | 9 / 9 / 8–9 (5) | 9 / 9 / 9–9 (5) |
| framestats: RenderThread part p90 [ms] | 21 / 21 / 19–21 (5) | 24 / 26 / 22–26 (5) | 19 / 20 / 17–20 (5) |
| framestats: swap+GPU part p50 [ms] | 50 / 52 / 49–52 (5) | 53 / 55 / 51–55 (5) | 49 / 50 / 48–50 (5) |
| framestats: swap+GPU part p90 [ms] | 65 / 66 / 64–66 (5) | 74 / 76 / 67–76 (5) | 64 / 65 / 64–65 (5) |

## Jank: streaming 20 KB reply

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| Janky frames [%] | 97.5 / 99.2 / 95.7–99.2 (5) | 97.3 / 100.0 / 95.3–100.0 (5) | 90.7 / 92.7 / 87.0–92.7 (5) |
| Frame time p50 [ms] | 81 / 85 / 73–85 (5) | 48 / 48 / 44–48 (5) | 77 / 81 / 73–81 (5) |
| Frame time p90 [ms] | 150 / 150 / 150–150 (5) | 81 / 81 / 73–81 (5) | 125 / 133 / 117–133 (5) |
| Frame time p99 [ms] | 250 / 350 / 250–350 (5) | 200 / 250 / 200–250 (5) | 250 / 300 / 200–300 (5) |
| Frames rendered | 234 / 242 / 231–242 (5) | 150 / 153 / 149–153 (5) | 385 / 410 / 382–410 (5) |
| Stream wall time (server) [ms] | 23013 / 23577 / 22763–23577 (5) | 22938 / 23264 / 22853–23264 (5) | 23103 / 23388 / 22720–23388 (5) |
| framestats: frames | 240 / 243 / 232–243 (5) | 150 / 153 / 149–153 (5) | 385 / 415 / 384–415 (5) |
| framestats: frames per second of wall time [fps] | 9.7 / 9.8 / 9.5–9.8 (5) | 6.1 / 6.3 / 6.1–6.3 (5) | 15.7 / 16.7 / 15.4–16.7 (5) |
| framestats: frames past deadline [%] | 98.3 / 98.7 / 94.6–98.7 (5) | 98.0 / 100.0 / 97.3–100.0 (5) | 90.9 / 92.7 / 87.0–92.7 (5) |
| framestats: frames whose UI-thread part > 16.7 ms [%] | 47.4 / 48.3 / 40.8–48.3 (5) | 8.7 / 9.8 / 6.0–9.8 (5) | 56.5 / 57.7 / 54.5–57.7 (5) |
| framestats: frame total p50 [ms] | 117 / 118 / 102–118 (5) | 53 / 54 / 53–54 (5) | 108 / 117 / 106–117 (5) |
| framestats: frame total p90 [ms] | 202 / 203 / 201–203 (5) | 102 / 118 / 100–118 (5) | 169 / 170 / 167–170 (5) |
| framestats: frame total p99 [ms] | 302 / 385 / 287–385 (5) | 285 / 317 / 268–317 (5) | 302 / 362 / 256–362 (5) |
| framestats: UI-thread part p50 [ms] | 11 / 14 / 7–14 (5) | 2 / 2 / 2–2 (5) | 25 / 28 / 23–28 (5) |
| framestats: UI-thread part p90 [ms] | 98 / 106 / 95–106 (5) | 13 / 16 / 9–16 (5) | 63 / 64 / 61–64 (5) |
| framestats: UI-thread part p99 [ms] | 232 / 288 / 224–288 (5) | 125 / 144 / 106–144 (5) | 168 / 242 / 146–242 (5) |
| framestats: RenderThread part p50 [ms] | 8 / 8 / 6–8 (5) | 3 / 3 / 3–3 (5) | 8 / 10 / 7–10 (5) |
| framestats: RenderThread part p90 [ms] | 20 / 23 / 19–23 (5) | 9 / 17 / 8–17 (5) | 20 / 21 / 18–21 (5) |
| framestats: swap+GPU part p50 [ms] | 47 / 49 / 46–49 (5) | 40 / 41 / 40–41 (5) | 41 / 42 / 40–42 (5) |
| framestats: swap+GPU part p90 [ms] | 67 / 69 / 65–69 (5) | 57 / 59 / 55–59 (5) | 60 / 61 / 59–61 (5) |

## Resume

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| After 10 s in background: launcher TotalTime [ms] | 656 / 1060 / 375–1060 (5) | 219 / 697 / 114–697 (5) | 861 / 1065 / 591–1065 (5) |
| After am kill: launcher TotalTime [ms] | 2630 / 2736 / 2428–2736 (5) | 1418 / 1505 / 1267–1505 (5) | 2713 / 3043 / 2425–3043 (5) |
| After am kill: START -> same thread's rows [ms] | — | — | 4641 / 5112 / 3679–5112 (5) |
| After am kill: START -> Home rows [ms] | 1889 / 2054 / 1746–2054 (5) | 1568 / 1654 / 1365–1654 (5) | — |

- mobile: After am kill: START -> same thread's rows: 5 of 5 samples had no value
- nitro: After am kill: START -> same thread's rows: 5 of 5 samples had no value
- mobile-variant: After am kill: START -> Home rows: 5 of 5 samples had no value

## Visually complete (screen captures, START -> content band stable)

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| cold start -> Home visually complete [ms] | 5378 / 5740 / 5072–5740 (5) | 4099 / 4321 / 3866–4321 (5) | 6187 / 6817 / 4505–6817 (5) |
| cold start: home-rows marker in the same runs [ms] | 2427 / 2527 / 2362–2527 (5) | 1698 / 1751 / 1670–1751 (5) | 2273 / 2273 / 2273–2273 (1) |
| short thread: first open after launch, visually complete [ms] | 4017 / 4017 / 4017–4017 (1) | 1551 / 1551 / 1551–1551 (1) | 2167 / 2167 / 2167–2167 (1) |
| short thread: reopen (cached), visually complete [ms] | 2279 / 2450 / 2126–2450 (5) | 639 / 787 / 254–787 (5) | 2144 / 2856 / 1658–2856 (5) |
| short thread: reopen (cached), marker in the same runs [ms] | 1358 / 1446 / 788–1446 (5) | 18 / 56 / 17–56 (5) | 970 / 1741 / 584–1741 (5) |
| 400-msg thread: first open after launch, visually complete [ms] | 3059 / 3059 / 3059–3059 (1) | 1180 / 1180 / 1180–1180 (1) | 2857 / 2857 / 2857–2857 (1) |
| 400-msg thread: reopen (cached), visually complete [ms] | 1415 / 1684 / 1157–1684 (5) | 761 / 837 / 746–837 (5) | 2015 / 2682 / 1390–2682 (5) |
| 400-msg thread: reopen (cached), marker in the same runs [ms] | 1185 / 1437 / 822–1437 (5) | 19 / 36 / 17–36 (5) | 1575 / 2283 / 982–2283 (5) |
| 3,000-msg thread: first open after launch, visually complete [ms] | 3420 / 3420 / 3420–3420 (1) | 854 / 854 / 854–854 (1) | 2890 / 2890 / 2890–2890 (1) |
| 3,000-msg thread: reopen (cached), visually complete [ms] | 2029 / 2664 / 1304–2664 (5) | 773 / 785 / 437–785 (5) | 1558 / 2277 / 1337–2277 (5) |
| 3,000-msg thread: reopen (cached), marker in the same runs [ms] | 1682 / 2416 / 997–2416 (5) | 18 / 21 / 16–21 (5) | 1122 / 2120 / 872–2120 (5) |
| 20 KB markdown reply: first open after launch, visually complete [ms] | 2095 / 2095 / 2095–2095 (1) | 1544 / 1544 / 1544–1544 (1) | 2034 / 2034 / 2034–2034 (1) |
| 20 KB markdown reply: reopen (cached), visually complete [ms] | 2656 / 3203 / 2422–3203 (5) | 681 / 828 / 575–828 (5) | 2360 / 2656 / 2009–2656 (5) |
| 20 KB markdown reply: reopen (cached), marker in the same runs [ms] | 2309 / 3048 / 1908–3048 (5) | 25 / 61 / 21–61 (5) | 1883 / 2066 / 1733–2066 (5) |
| 400-msg thread: link after process death, visually complete [ms] | 5540 / 5862 / 5269–5862 (5) | 3786 / 4891 / 3443–4891 (5) | 5441 / 6134 / 4976–6134 (5) |
| 400-msg thread: link after process death, marker in the same runs [ms] | 3423 / 5215 / 2781–5215 (5) | 2870 / 2994 / 2663–2994 (5) | 5114 / 5277 / 2890–5277 (5) |
| 20 KB markdown reply: link after process death, visually complete [ms] | 7217 / 7921 / 6859–7921 (5) | 4256 / 4374 / 3888–4374 (5) | 6654 / 7418 / 6432–7418 (5) |
| 20 KB markdown reply: link after process death, marker in the same runs [ms] | 5392 / 6348 / 3394–6348 (5) | 2906 / 2961 / 2865–2961 (5) | 4953 / 6626 / 3543–6626 (5) |
| capture interval (resolution), cold-start runs [ms] | 152 / 161 / 146–161 (5) | 124 / 125 / 120–125 (5) | 179 / 198 / 151–198 (5) |
| capture interval (resolution), cached 400-msg runs [ms] | 126 / 129 / 123–129 (5) | 120 / 122 / 117–122 (5) | 130 / 283 / 121–283 (5) |

- mobile-variant: cold start: home-rows marker in the same runs: 4 of 5 samples had no value

## Memory

| Metric | mobile | nitro | mobile-variant |
| --- | --- | --- | --- |
| PSS on Home after cold start [MB] | 292.0 / 296.3 / 284.4–298.2 (12) | 152.1 / 152.9 / 151.9–153.1 (12) | 291.4 / 297.1 / 278.5–299.1 (12) |
| PSS after scroll test [MB] | 287.0 / 287.0 / 287.0–287.0 (1) | 159.1 / 159.1 / 159.1–159.1 (1) | 282.0 / 282.0 / 282.0–282.0 (1) |
| PSS after stream test [MB] | 490.4 / 490.4 / 490.4–490.4 (1) | 213.1 / 213.1 / 213.1–213.1 (1) | 440.7 / 440.7 / 440.7–440.7 (1) |

## Framestats pooled over all repetitions

Per-frame times from `dumpsys gfxinfo framestats` (Flags = 0 frames only). total = IntendedVsync->FrameCompleted; UI = IntendedVsync->SyncQueued (main thread, including the wait for it); RT = SyncStart->SwapBuffers; deadline = FrameDeadline (or 16.7 ms).

| App | Scenario | frames | past deadline % | UI > 16.7 ms % | total p50 / p90 / p99 [ms] | UI p50 / p90 / p99 [ms] | RT p50 / p90 [ms] |
| --- | --- | --- | --- | --- | --- | --- | --- |
| mobile | scroll | 1424 | 97.4 | 65.0 | 144.4 / 185.0 / 284.1 | 37.9 / 81.7 / 129.7 | 9.1 / 20.4 |
| mobile | stream | 1194 | 97.3 | 46.0 | 113.8 / 202.4 / 320.5 | 10.9 / 100.2 / 236.2 | 7.2 / 20.4 |
| nitro | scroll | 714 | 97.9 | 59.9 | 153.5 / 234.0 / 318.3 | 32.5 / 72.1 / 121.4 | 8.6 / 23.6 |
| nitro | stream | 751 | 98.3 | 8.3 | 53.0 / 101.1 / 285.3 | 1.7 / 11.3 / 124.5 | 3.3 / 10.3 |
| mobile-variant | scroll | 1419 | 97.3 | 62.8 | 140.2 / 184.6 / 257.7 | 36.8 / 80.6 / 130.0 | 9.0 / 18.9 |
| mobile-variant | stream | 1961 | 90.6 | 56.2 | 113.3 / 168.5 / 303.0 | 24.7 / 62.3 / 159.9 | 7.8 / 20.0 |

## Other observations

- mobile: APK 107.6 MB; after am kill the launcher reopened the same thread 0/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times; launcher pause timeouts (up to 500 ms added by the system) in 0/10 resume samples.
- nitro: APK 75.0 MB; after am kill the launcher reopened the same thread 0/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times; launcher pause timeouts (up to 500 ms added by the system) in 0/10 resume samples.
- mobile-variant: APK 107.7 MB; after am kill the launcher reopened the same thread 5/5 times (process confirmed dead 5/5); 10 s background resume kept the same process 5/5 times; launcher pause timeouts (up to 500 ms added by the system) in 0/10 resume samples.

- mobile warm-up cold start (excluded): [{"label":"warmup","totalTime":3181,"waitTime":3185,"launchState":"COLD","homeContentMs":2323,"homeContentFromProcMs":2270,"homeSeen":true,"focus":"com.t3tools.t3code","focusApp":true}]
- nitro warm-up cold start (excluded): [{"label":"warmup","totalTime":1682,"waitTime":1684,"launchState":"COLD","homeContentMs":1812,"homeContentFromProcMs":1766,"homeSeen":true,"focus":"com.t3tools.nitrotrial","focusApp":true}]
- mobile-variant warm-up cold start (excluded): [{"label":"warmup","totalTime":2890,"waitTime":2898,"launchState":"COLD","homeContentMs":2126,"homeContentFromProcMs":2113,"homeSeen":true,"focus":"com.t3tools.t3code","focusApp":true}]
