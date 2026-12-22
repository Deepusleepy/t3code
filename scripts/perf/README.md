# Android benchmark

Measures Android clients of T3 Code the same way, with no help from the app: an emulator run on this Mac (`run.sh`) and a USB phone run (`phone-run.sh`). Each app connects to its own seeded T3 Code server (`env.ts`) whose only provider is a scripted fake (`fake-fx.ts`), so every app sees byte-identical threads.

## Method

- **Start** is the system's `ActivityTaskManager: START u0` logcat line for the intent the harness sends (`am start` of the launcher activity, or a `VIEW` deep link).
- **End** is visual complete: the first `screenrecord` frame after which the screen no longer changes. Each frame carries the device clock from screenrecord's Winscope metadata track, so start and end share one clock. Frames are compared as 192x422 grayscale thumbnails with the status bar cut off; a frame "matches" when at most 0.4% of pixels differ by more than 20 levels.
- A run fails, and is listed in the report, when there is no START line, the screen still changes in the last 0.8 s of the recording, or its settled screen differs by more than 3% from the first run of the same case. Evidence PNGs of each case's settled screen land in `evidence/`; the first run's video is kept in `video/`.
- `am start -W` TotalTime (first app frame, measured by the system) and `ActivityTaskManager: Fully drawn` (`reportFullyDrawn`, parsed from logcat) are recorded on every launch.
- Wire subscribe timing: `env.ts` fronts the server with a zero-delay passive TCP/WS observer (`ws-tap.ts`) so `touch_open_*` and `reopen_stale_rows3000` record when `orchestration.subscribeThread` actually hits the server on a connected socket (without decompressing server->client frames).
- Frames: `dumpsys gfxinfo <pkg> framestats` is read every ~0.4 s and deduplicated, giving per-frame total (IntendedVsync to FrameCompleted), UI thread (HandleInputStart to SyncQueued) and RenderThread+GPU (IssueDrawCommandsStart to GpuCompleted). The aggregate `gfxinfo` histogram is kept too.
- Memory: `dumpsys meminfo <pkg>` TOTAL PSS (plus Java/Native/Graphics/Code breakdown) is sampled at all three named states: idle after cold start (+3 s, 3 samples), 3,000-message thread open (+4/6/8 s, 3 samples), and during active 20 KB streaming while flinging (a dedicated `stream_pss` pass so `meminfo` never perturbs `stream_fling` frame timings).
- After install the harness installs the APK's embedded baseline profile via Dex Metadata (`.dm` via `adb install-multiple`, falling back to `ProfileInstallReceiver`) and runs `cmd package compile -m speed-profile -f <pkg>` (Play Store compilation reality). Override with `--compile-mode speed|verify` or `PERF_COMPILE_MODE`. APK size, DEX layout (`classes.dex` startup DEX vs total DEX), and `dexopt` status are recorded in `meta.json` and `results.md`.

## Cases

| Case                    | What happens                                                                                                      |
| ----------------------- | ----------------------------------------------------------------------------------------------------------------- |
| `cold_list`             | Force-stop, launch from the launcher activity, until the cached thread list settles. 10 runs.                     |
| `cold_live`             | The server creates a thread while the app is dead; cold start until the list shows it.                            |
| `open_first_*`          | `pm clear`, pair, sync, then open the 4-, 400- and 3,000-message threads by deep link for the first time.         |
| `open_cached_*`         | Open the same thread again with the process alive.                                                                |
| `open_killed_*`         | Force-stop, then open the thread by deep link (cold start into the chat).                                         |
| `touch_open_*`          | Restart to Home, wait for live `subscribeShell`, tap the 4- or 3,000-message row; times wire subscribe and VC.    |
| `reopen_stale_rows3000` | Warm disk cache, restart to connected Home, append a server sentinel to `rows3000`, reopen to current + verify.   |
| `fling_3000`            | 10 flings into history and 6 back in the 3,000-message thread.                                                    |
| `fling_long`            | 10 flings into history and 6 back in the 20-turn 5 to 20 KB rich-markdown replies thread.                         |
| `stream_fling`          | A 20 KB markdown reply streams (24 chars every 25 ms) while the harness flings; followed by `stream_pss` for PSS. |

## Base vs candidate A/B (unit 8, rows 8 to 12)

```sh
PERF_HEAVY_LOCK=/path/heavy.lock scripts/perf/ab-run.sh \
  --target emulator --base /path/native-base.apk --candidate /path/native-candidate.apk --out /path/out-emu

scripts/perf/ab-run.sh \
  --target phone --base /path/native-base.apk --candidate /path/native-candidate.apk --out /path/out-phone
```

`ab-run.sh` runs 3 alternating rounds (`base, candidate; candidate, base; base, candidate`), records APK SHA-256 hashes in `ab-manifest.json`, and calls `report.ts` to print the thresholded cutover gate table (rows 8 to 12) and write `gate-summary.json`.

## Run on the emulator

```sh
export PERF_APK_DIR=~/somewhere/apks PERF_HEAVY_LOCK=/path/heavy.lock
scripts/perf/build-mobile.sh                  # writes mobile.apk
scripts/perf/build-nitro.sh                   # writes nitro.apk
PERF_OUT=~/somewhere/results scripts/perf/run.sh
```

`run.sh` runs `PERF_ROUNDS` (3) rounds over `PERF_APPS` (`rn nitro nitro`; a repeated name is the A/A noise floor), rotating the order each round. Each (round, app) chunk boots the `PERF_AVD` emulator (`t3_op13r_api36`) headless, runs `bench.ts`, and shuts it down, under `PERF_HEAVY_LOCK` when set. The server listens on 127.0.0.1 `PERF_PORT` (47731) and the device reaches it through `adb reverse`. `report.ts --dir <PERF_OUT>` rebuilds `results.md` at any time.

## Run on a phone

```sh
PERF_APK_DIR=~/somewhere/apks scripts/perf/phone-run.sh
```

Before the run, on the phone:

- Developer options: turn on USB debugging and **Install via USB**. On OnePlus (ColorOS/OxygenOS), also turn on **Disable permission monitoring**, or `input swipe` (flings) is refused.
- Unlock the screen and leave it unlocked; the script keeps it awake while charging but cannot pass a PIN.
- Close other apps, and keep the phone plugged in and cool.

Plug the phone in over USB and accept the debugging prompt. The script picks the first non-emulator device (`PERF_SERIAL` overrides), skips apps whose APK is missing, and prints the table at the end. It never uninstalls a package that a store installed (that would delete its data); set `PERF_REPLACE_INSTALLED=1` to allow it. Settings it changes for the run (screen timeout, stay awake, error dialogs) are restored afterwards.

## The phone hour

```sh
export PERF_SERVER_REPO=/path/to/an/upstream/checkout
node scripts/perf/large-host.ts create --base-dir /path/large
node scripts/perf/phone-hour.ts --serial <serial> --out /path/out --large-dir /path/large \
  --apk native-bench.apk --user-apk native-user.apk
node scripts/perf/phone-hour-report.ts --dir /path/out
node scripts/perf/large-host.ts remove --base-dir /path/large
```

Unattended cases for the native app on a phone someone uses, against a large host made of invented threads (`large-fixture.ts`, `large-host.ts`). `--rehearsal` shortens waits and repetitions for an emulator, `--only a,b` runs the cases whose names start with those words. The report exits with an error while a planned case is missing or failed.

**What it may do**

- It acts on `dev.deepu.fast` only. The device command that sends an input also checks that the app is in front (for a start, the app or the home screen) and that there is no call. Anything else ends the run, and the phone is put back.
- It taps nodes it finds by name, in the lower half of the screen only, where no banner can cover them. A missing node ends that case.
- It reads the app's own `T3Perf` marks, by the app's user id, and nothing else from the log. It keeps no screenshots, screen dumps, recordings or traces.
- It replaces the app, wipes its data and leaves the build of `--user-apk` on the phone. It never uninstalls, and it checks at the end which build is there. An app that a store installed is not replaced.
- It changes three settings: stay awake while charging, Do Not Disturb if it was off, and Wi-Fi during `network_changed`. What each was is written down on the Mac (`phone-<serial>.json`, beside the results folders) and on the phone first. It is put back only if it still has the value the run gave it. If the Mac or the cable goes away, the phone does the same by itself after two minutes, and then the copy on the Mac is not used again.
- Done, failed, Ctrl-C and SIGTERM all end in the same clean-up. The run after a killed one cleans up what that one left. Ports that someone else uses on the Mac or the phone are refused. After a lost cable the log, ports, settings and clocks are set up again and the lost case is repeated.

**What the numbers mean**

- **Time to current** runs from the touch (`touch_down`) or the start of the app to the first frame that is marked current and holds exactly what the host's database holds: the same prompts and final replies, in order, with the same text, from the oldest one in the model to the newest. The last frame must pass the same check. Folded tool steps are not compared here; the JVM bench compares every row.
- A start is timed from just before the launch command, so it includes the time Android needs to deliver it.
- **Wrong but called current** adds up how long a wrong model said it was current, also one left from before the app was hidden. On a return it is an upper bound, because it counts from the start of the screen and not from when it can be seen. It is "not measured" for lists and when a frame left no record.
- **The list** must have the changed threads on top and the host's title in each of the rows a mark holds (40 at most).
- **Host to model** runs from the moment the server stored a message. The clocks are matched over one open adb shell before the run and after every case; a case in which they moved more than 5 ms fails. A message counts when a frame after that moment holds it, by id and text.
- **Host restarted** depends on where the app is in its retry schedule when the host is back.
- **An hour of work** is that much work, written while the app is away for seconds. Only `return_1min` waits a minute.
- The network is USB (`adb reverse`), so no time contains a real network's delay. `network_changed` turns Wi-Fi off, which the app sees, after its connection was made to die, and names the network that came back.
- The build needs the bench marks (`-PbenchBuild=true`). A shipping build has none, and only `as_installed` measures one.

What a prompt can ask of `fake-fx.ts`:

| Marker                                | Reply                                                                       |
| ------------------------------------- | --------------------------------------------------------------------------- |
| `[[eval:work]]`                       | Four tool calls, then a short reply                                         |
| `[[eval:md:<bytes>:<ms>:<chars>]]`    | Long markdown, streamed `chars` at a time every `ms`                        |
| `[[eval:rich:<kind>]]`                | One of `RICH_REPLIES`: long text, long code, a wide table                   |
| `[[eval:steps:<count>:<bytes>:<ms>]]` | `count` numbered steps, each a sentence and a tool call that prints `bytes` |

## Add an app

Add one entry to `PERF_APPS` in `apps.ts`, then put its name in `PERF_APPS`:

```ts
native: { apk: "native.apk", pkg: "dev.deepu.fast", ...standardLinks("deepufast", false) },
```

## Pairing contract

An app under test must, in the build being measured:

1. Pair from a link without taps. `<scheme>://connections/new?pairingUrl=<pairing URL, URL-encoded>` opens the app, connects to that server, stores the environment, and lands on the thread list. The pairing URL is what `t3 pair` prints for the server, for example `http://127.0.0.1:47731/pair#token=<token>`. The harness sends it with `am start -a android.intent.action.VIEW -d <link> <pkg>`.
2. Open a thread from a link. `<scheme>://threads/<environmentId>/<threadId>` opens that chat both from a dead process (cold start) and while running (deliver it to the running activity).
3. Return to the thread list on Back from a chat.
4. Have one launcher activity, and draw through the normal view or Compose pipeline so `gfxinfo framestats` sees its frames.
5. Install with `adb install -r -g` (or `adb install-multiple` with `.dm` when shipping `assets/dexopt/baseline.prof`) and accept `cmd package compile -m speed-profile -f`.

Nothing else is required: the harness reads no in-app markers.
