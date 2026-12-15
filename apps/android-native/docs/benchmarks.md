# Benchmarks

Native (this app) against Nitro (`apps/mobile-nitro`) and the React Native app (`apps/mobile`), measured with the harness on the `perf/harness` branch (`scripts/perf`). Every app runs against the same seeded server and data.

## Real phone: OnePlus 13R (Android 16, 120 Hz), 2026-12-15

Native build `39c1568d`. 2 rounds, app order swapped between rounds. Medians, with tries in brackets. The React Native app was not run, because the phone has the Play Store install of the same package.

| Case | Native | Nitro | Native is |
| --- | --- | --- | --- |
| Cold start to cached thread list | 330 ms (20) | 814 ms (20) | 2.5x faster |
| Cold start, thread created while the app was dead | 324 ms (10) | never shown (0/10) | n/a |
| Open chat, first time (4 / 400 / 3,000 messages) | 73 / 60 / 63 ms | 467 / 465 / 438 ms | 6 to 8x faster |
| Reopen chat, cached (4 / 400 / 3,000 messages) | 36 / 38 / 40 ms | 436 / 438 / 439 ms | about 11x faster |
| Open chat from a link after process kill (4 / 400 / 3,000 messages) | 333 / 335 / 335 ms | 910 / 903 / 904 ms | 2.7x faster |
| System launch time, first frame | 155 ms | 462 ms | 3x faster |
| Memory, idle after cold start | 40 MB | 192 MB | 4.8x less |
| Memory, 3,000-message chat open | 55 MB | 197 MB | 3.6x less |
| Memory, streaming while flinging | 63 MB | 253 MB | 4x less |
| Fling 3,000 messages: frames over 16.7 ms | 0.1% | 5.9% | |
| Fling 3,000 messages: frames over 8.3 ms (120 Hz budget) | 17.5% | 66.6% | |
| Stream while flinging: frames over 16.7 ms | 0.4% | 2.9% | |
| Stream while flinging: frames over 8.3 ms | 23.3% | 50.8% | |
| Fling, frame time p50 / p90 / p99 | 6.7 / 8.9 / 11.6 ms | 8.8 / 15.2 / 22.2 ms | |

Notes:

- Times run from the system's ActivityTaskManager START line to the first recorded frame after which the screen stops changing.
- This phone's `screenrecord` cannot write files, so frames were captured with scrcpy-server (`--recorder scrcpy`). Capture adds about 6 ms to a launch: 151 ms without it and 157 ms with it, as a median of 8 native cold starts. Every app pays the same cost.
- An incoming phone call interrupted 2 samples of the native "after process kill, 3,000 messages" case in round 2. They are excluded. The 8 clean samples range from 330 to 338 ms.
- Nitro never shows a thread created while the app was dead on cold start. The same happened on the emulator (0/30).

## Emulator: Pixel-class AVD shaped like the OnePlus 13R, 2026-12-15

Native build `0d622359`. 3 rounds. Comparing the same app with itself (A/A) varied by 6% or less.

| Case | Native | Nitro | React Native |
| --- | --- | --- | --- |
| Cold start to cached thread list | 323 ms | 748 ms | 1.31 s |
| Cold start, thread created while the app was dead | 319 ms | failed 30/30 | 1.34 s |
| Open 3,000-message chat, first time | 48 ms | 393 ms | 902 ms |
| Reopen 3,000-message chat | 32 ms | 394 ms | 859 ms |
| Open chat after process kill | 323 ms | 792 ms | 2.08 s |
| Memory | 34 to 43 MB | 184 to 237 MB | 356 to 554 MB |

The emulator's GPU makes every app miss the 8.3 ms frame budget on every frame, so its smoothness numbers say nothing about real devices. The phone run above covers smoothness.

## Reproduce

From the harness checkout:

```sh
PERF_APK_DIR=<dir with native.apk, nitro.apk> PERF_APPS="nitro native" PERF_ROUNDS=2 \
  PERF_RECORDER=scrcpy PERF_SCRCPY_SERVER=<scrcpy-server-v5.1> scripts/perf/phone-run.sh
```

Build `native.apk` with `-PfastClient=real -PlaunchAutomation=true -PbenchBuild=true`. That build has test-only switches, so never ship it.
