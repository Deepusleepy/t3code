# Benchmarks

This document defines what each benchmark measures, which metrics gate changes, and how to reproduce every number. Device runs use the harness on the `perf/harness` branch (`scripts/perf`), where every client connects to the same seeded T3 Code server (`env.ts`) backed by a scripted provider (`fake-fx.ts`). JVM runs live in `:core` and run locally under `scripts/gates.sh` and `scripts/paired-bench.sh`.

## Device benchmarks (pending re-measurement)

Previous device tables measured the retired prototype (`39c1568d` / `0d622359`) compiled with `cmd package compile -m speed -f` (full AOT, bypassing the baseline profile) against Nitro before its Android performance pass. Those numbers are retired.

The updated harness (`perf/harness`) installs each APK's embedded baseline profile via Dex Metadata (`.dm` via `adb install-multiple`, with `ProfileInstallReceiver` fallback) and compiles with `-m speed-profile -f` to match Play Store installs. Device rows below are pending fresh 3-round alternating runs on the new core by the lead.

### Real phone: OnePlus 13R (Android 16, 120 Hz)

| Case | What it measures | Native (`speed-profile`) | Nitro |
| --- | --- | --- | --- |
| Cold start to cached thread list | `ActivityTaskManager START` to settled cached Home list (visual complete) | pending | pending |
| Cold start, thread created while dead | `START` to settled list showing a thread created while process was dead | pending | pending |
| Open chat, first time (4 / 400 / 3,000 msgs) | Deep link open of uncached thread to settled transcript (visual complete) | pending | pending |
| Reopen chat, cached (4 / 400 / 3,000 msgs) | Deep link reopen of warm cached thread (visual complete, cap 40 ms) | pending | pending |
| Open chat after process kill (4 / 400 / 3,000 msgs) | Force-stop, then deep link open to settled transcript | pending | pending |
| Connected tap (4 / 3,000 msgs) | `perfmark touch_down` to `subscribeThread` on wire and to visual complete | pending | pending |
| Stale 3,000-msg reopen to current | Cached thread mutated offline, reopened until server sentinel appears (cap 280 ms) | pending | pending |
| System launch time (`am start -W`) | First frame time reported by ActivityManager (cap 165 ms) | pending | pending |
| `reportFullyDrawn` | System `Fully drawn` duration from launch (cap 200 ms) | pending | pending |
| Memory, idle after cold start (+3 s) | Median `dumpsys meminfo` TOTAL PSS and Java/Native/Code/Graphics breakdown (cap 48 MB) | pending | pending |
| Memory, 3,000-msg chat open | Median TOTAL PSS with 3,000-message thread open (cap 60 MB) | pending | pending |
| Memory, streaming 20 KB while flinging | Median TOTAL PSS sampled during active stream and fling (cap 70 MB) | pending | pending |
| Fling 3,000 messages: frames > 8.3 ms / > 16.7 ms | `dumpsys gfxinfo framestats` per-frame `FrameCompleted - IntendedVsync` | pending | pending |
| Fling 5-20 KB rich markdown replies: > 8.3 ms / > 16.7 ms | Same per-frame budget on long formatted assistant replies | pending | pending |
| Stream 20 KB while flinging: > 8.3 ms / > 16.7 ms | Same per-frame budget while streaming 24 chars every 25 ms | pending | pending |
| Fling frame time p50 / p90 / p99 | Per-frame total, UI thread, and RenderThread+GPU percentiles | pending | pending |

### Emulator: Pixel-class AVD (API 36)

The emulator measures cold start, first/cached/killed/stale opens, connected taps, idle PSS, and 3,000-message open PSS in 3 alternating rounds (`ab-run.sh --target emulator`). Smoothness (`>8.3 ms`) is phone-only because emulated GLES misses 8.3 ms on every frame.

| Case | Native (`speed-profile`) |
| --- | --- |
| Cold start to cached list / live data | pending |
| First / cached / killed open (4, 400, 3,000 msgs) | pending |
| Connected tap (4, 3,000 msgs) | pending |
| Stale 3,000-msg reopen | pending |
| Idle PSS / 3,000-msg PSS | pending |

## Shipping APK, DEX layout, and ART profiles

Measured on `:app:assembleRelease -PfastClient=real` with `dexLayoutOptimization = true`, split startup and baseline profiles (`startup-prof.txt` + `baseline-prof.txt`), and R8 shrinking (`EmojiCompat` disabled at compile time to match manifest removal of `EmojiCompatInitializer`).

| Artifact metric | Before (`be08afb421`) | Current (`fix/bench`) |
| --- | ---: | ---: |
| Hot startup `classes.dex` | 2,987,380 B (3,631 classes, single DEX) | 1,545,800 B (1,443 classes, -48.3%) |
| Cold `classes2.dex` | n/a | 1,682,200 B (2,315 classes) |
| Total shipping APK | 3,123,945 B (2.98 MB) | 3,369,763 B (3.21 MB; +246 KB dual-DEX pool overhead) |
| Startup profile (`startup-prof.txt`) | missing | 14,778 rules (0 dead) |
| Baseline profile (`baseline-prof.txt`) | 23,253 rules | 23,253 rules (0 dead) |
| `EmojiCompat` strings in startup `classes.dex` | 7 | 0 |

## JVM core and paired sync benchmarks

The JVM suite uses two separate fakes by design:

- `fakehost` (`FakeHost` / `FakeWorld`) runs in-memory on a deterministic virtual clock for unit tests, race tests, and heap retention (`RetentionBenchTest`).
- `SeededT3Server` + `TcpShapingProxy` run real loopback TCP, RFC 6455 WebSocket framing, `permessage-deflate`, HTTP history, and calibrated network/host latency for `SyncBenchmarkTest` and `scripts/paired-bench.sh`.

### Core pipeline and retention (`-PcoreOnly -Pbench=true :core:jvmTest`)

| Row | Benchmark | What it measures | Gate vs report | Current head |
| --- | --- | --- | --- | --- |
| Row 1 | `CoreTokenPerfTest` | End-to-end live 11-char token through router, `ThreadOwner`, and `ThreadPresenter` on a 3,000-row thread | Gates on 0 store writes, 0 mid-stream derives, 1 final derive, and catastrophe bounds (100/150 µs, 4,096 B/token) | burst p50 4.7 µs, paced p50 4.3 µs, 3,776 B/token |
| Row 2 | `CoreTokenPerfTest` | Credit-2 backpressure with 120 Hz frame reporter on rich 20 KB reply and 16 KB open code fence | Gates on 1 derive before final, 0 errors/faults | 221 patches (rich), 181 patches (fence) |
| Row 3 | `PresenterBenchTest` | Incremental decode + reduce + present of one tool item appended to 3,000 rows | Reports p50/p90/min and allocation; gates row key equivalence vs cold present | p50 302.6 µs, alloc 107.4 KB |
| Row 4 | `PresenterBenchTest` | Cold present of 3,000 rows plus default 16-row markdown window | Reports p50/p90/min and allocation; gates exact window parse coverage | p50 2,098.3 µs, alloc 2,830.6 KB |
| Row 7 | `RetentionBenchTest` | Live JVM heap delta across 2 hosts and 6 threads of 3,000 rich rows (1 foreground, 5 retained) after 3 forced GCs | Gates on reported <= 16 MB, markdown <= 864 KB, measured within 1.25x + 2 MB of reported, 0 overflows | 11.93 MB measured (12.10 MB reported, 157 KB markdown) |
| Codec | `CodecPerfTest` | Raw `FrameSlicer` + `ThreadStreamCodec` + `ThreadReducer` throughput on heavy snapshots and 3,000-row deltas | Report-only microbenchmark | see `-Pbench=true` output |
| Budgets | `DecodeBudgetTest`, `BlobFormatPerfTest` | Snapshot decode allocation <= 4 B per JSON byte; binary blob decode faster than JSON | Gated in `-Pbench=true` (excluded from default unit test run to avoid JIT version flakes) | pass |

### Paired sync and stream gate (`scripts/paired-bench.sh`)

Compares two commits (or `WORKTREE` against a base commit) in alternating worker runs across 3 network profiles (`wifi-lan`, `wifi-lan+host`, `wan-relay+host`) covering 12 gated sync scenarios (`S1_cold_start_noop`, `S1_aged`, `S2` through `S10`) plus `S11_stream_20kb` (row 1b paced streaming).

- **Transport parity:** `BenchClient` uses `OkHttpTransport.noDelay()` (matching production `Platform.kt`).
- **Network model:** the shaped proxy charges a new connection its handshake. The local kernel completes a connect at once, so what the client sends before its first answer waits one round trip for TCP on `wifi-lan` (http) and two on `wan-relay` (TCP and TLS 1.3). Results before this model, printed without a `network` line, read one or two round trips too fast wherever a case connects. The two sides of a comparison must use the same model, and the gate fails when they do not.
- **Timer precision:** `TcpShapingProxy`, `SeededT3Server` and `SyncBenchmarkTest` share one wait (`ExactWait.kt`) that ends within a microsecond or so of its deadline. One long park ended up to 8.5 ms late on macOS, so results without a `network` line also read too slow wherever they wait 18 ms or more, most of all on `wan-relay`. The benches also run `placementProbe()` before `touchDown`, eliminating macOS timer-coalescing bias between worker PIDs.
- **Client-only allocations:** `SyncBenchmarkTest` sums `ThreadMXBean.getThreadAllocatedBytes` excluding server, shaping proxy, probe, and JVM system threads (and subtracts synchronous server frame-emit allocations in `S11`).
- **Gate rules:**
  - Timing (`fp`, `live`, `sqlMs`) fails only when the paired median delta exceeds `max(5% * ref, floor, T995 * SE)` (floors: `0.50 ms` for `fp` and `sqlMs`, `1.50 ms` for `live`; `3%` / `0.25 ms` for `S11`) AND at least 75% of matched pairs regressed in the same direction.
  - Client allocation fails when `cand > ref + max(5% * ref, 0.15 MB)`.
  - Wire bytes fail when `cand > ref * 1.01 + 16 B`.
  - Exact count gates enforce `tcp`, `rpcs`, `streams`, `sqlWrites`, `sqlTxns`, and `decoded`.
- **Gate proof:** Verified at this head with A/A (`RESULT: PASS`, 0/36 gated cells failing; row 1b `6.504` vs `6.597 ms`, client alloc `10.22` vs `10.13 MB`) and 5 targeted sabotage checks (+4 ms `S1` live, +0.25 MB `S3` client alloc, +1 `S1` SQL write, +2% `S3` wire bytes, +2 ms `S11` live — all 5 failed loudly on the exact regressed cell).

### Time to current (`-PcoreOnly -Pbench=true :core:jvmTest --tests '*TimeToCurrentBenchTest'`)

How long the app shows something older than the host has. `core/build/bench/time-to-current.txt` holds the table.

- **Pull** starts when the app comes back, the network comes back or the host comes back. It ends at the first model that is marked current and holds everything the host had at the start.
- **Push** starts when the host begins to write a short turn and ends at the model that holds its reply.
- Every case ends with a comparison against a new client that has empty storage, row by row and thread by thread. Any difference fails the case, whatever its time.
- The table also says how long the thread called itself current while it was behind, from the start on, with a screen carried over from before counted too.
- A restarted host still replays what it stored, as the real one does.
- The amount of work missed comes from one busy host: 52 events for a minute, 169 for 5 minutes, 634 for an hour, about 900 for a day.
- `-PbenchRounds=n` repeats every case.

On a device, `scripts/perf/phone-hour.ts` on the `perf/harness-2` branch measures the same thing to the drawn frame.

### Taps after time away (`-PcoreOnly -Pbench=true :core:jvmTest --tests '*AheadBenchTest'`)

What reading threads ahead gives a tap, and what it costs someone who never makes one. `core/build/bench/ahead-<network>-<ms>.txt` holds one table for each network and host.

- Agents work in three threads while the app is closed for 1, 5 or 60 minutes. That time is simulated by the amount of work, not by waiting. The app starts again on the list, and a finger rests 80 ms on the second most recent thread.
- Each case runs three ways: never reading ahead, tapping once the read is done, and tapping the moment the list is live.
- **First frame newest** counts the taps whose first model held everything the host had. **Newest ms** and **Current ms** run from the finger lifting.
- The host takes 13, 200 or 1,000 ms to answer with a whole thread.
- The columns before the tap are the cost of a tap that never comes: thread reads, bytes, client CPU and client allocation.
- The case fails when a thread nobody opened is marked as read.
- Without `-PbenchRounds` greater than 1 only the fast LAN host runs, so the gates stay short.
- `SlowLinkBenchTest` prints what an hour with the list open downloads on a 0.5 Mbit/s link, on a virtual clock.
- Run it at normal or plain `nice` priority. Under `taskpolicy -c utility` macOS wakes timers up to 140 ms late.

### Taps on any active thread (`-PcoreOnly -Pbench=true :core:jvmTest --tests '*OpenBenchTest'`)

What a tap waits for on a list of 40 active threads with agents at work in five of them, just after pairing, back after 5 minutes and back after an update of the host. It runs the real engine on a virtual clock, so it is exact and leaves out the phone's own work. `core/build/bench/open-*.txt` holds the tables.

- The finger lands 1, 3 or 10 seconds after the list is live, on the thread at place 1, 5, 10 or 30. The last two are scrolled to first. Every time counts from the finger lifting, 80 ms after it landed.
- **First content** is the first model with rows. A thread with no stored copy has none until the host answers. **Newest** holds everything the host had at the tap, and **Current** is proven to.
- Each cell is the middle of three runs that start at different moments of the agents' work, with the slowest one in brackets where they differ.
- A host reads four threads side by side. One case reads one at a time and one freezes for 3 seconds at the tap. A resume takes 9 ms and a whole thread 300 to 1,400 ms, as one busy Windows host logged. 13 ms is a fast Mac.
- `open-list.txt` is what ten minutes with only the list on screen ask of the host. `open-update.txt` is how the work is spread after an update.

## Bench marks

`-PbenchBuild=true` builds log `T3Perf` marks and add sections to the system trace: touch, app in front, socket, subscribe, first answer, probe, the network lost and back, each published model, each drawn model with its frame number and hashes of what it held, and each list item's composition and measure. All of it lives in `PerfMarks.kt`. `verifyReleaseHasNoPerfMarks` fails a shipping build in which any of it survives R8.

## Reproduce

### Core gates and JVM benchmarks

```sh
cd apps/android-native
export HEAVY_LOCK=/path/to/heavy.lock
scripts/gates.sh
scripts/paired-bench.sh <base-sha> WORKTREE --rounds 5
```

### Build benchmark APK and run device harness

From `apps/android-native`:

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@17 lockf -k "$HEAVY_LOCK" \
  ./gradlew :app:assembleRelease -PfastClient=real -PlaunchAutomation=true -PbenchBuild=true
```

From the `perf/harness` checkout:

```sh
# 3-round alternating A/B gate on phone (default: -m speed-profile via .dm)
scripts/perf/ab-run.sh --target phone \
  --base /path/native-base.apk --candidate /path/native-candidate.apk --out /path/out-phone

# 3-round alternating A/B gate on emulator
PERF_HEAVY_LOCK="$HEAVY_LOCK" scripts/perf/ab-run.sh --target emulator \
  --base /path/native-base.apk --candidate /path/native-candidate.apk --out /path/out-emu
```

Benchmark APKs enable `LAUNCH_AUTOMATION` and `BENCH_BUILD` (`PerfMarks`). Never ship them; build shipping APKs with `-PfastClient=real` alone.

### Regenerate baseline and startup profiles (on a connected device)

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@17 lockf -k "$HEAVY_LOCK" \
  ./gradlew :app:generateReleaseBaselineProfile -PfastClient=real \
    -Pbaseline.pairingUrl=<url> -Pbaseline.threadUri=<uri> -Pbaseline.streamControlUrl=<url>
```
