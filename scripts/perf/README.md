# Android benchmark

Measures Android clients of T3 Code the same way, with no help from the app: an emulator run on this Mac (`run.sh`) and a USB phone run (`phone-run.sh`). Each app connects to its own seeded T3 Code server (`env.ts`) whose only provider is a scripted fake (`fake-fx.ts`), so every app sees byte-identical threads.

## Method

- **Start** is the system's `ActivityTaskManager: START u0` logcat line for the intent the harness sends (`am start` of the launcher activity, or a `VIEW` deep link).
- **End** is visual complete: the first `screenrecord` frame after which the screen no longer changes. Each frame carries the device clock from screenrecord's Winscope metadata track, so start and end share one clock. Frames are compared as 192x422 grayscale thumbnails with the status bar cut off; a frame "matches" when at most 0.4% of pixels differ by more than 20 levels.
- A run fails, and is listed in the report, when there is no START line, the screen still changes in the last 0.8 s of the recording, or its settled screen differs by more than 3% from the first run of the same case. Evidence PNGs of each case's settled screen land in `evidence/`; the first run's video is kept in `video/`.
- `am start -W` TotalTime (first app frame, measured by the system) is kept as a diagnostic.
- Frames: `dumpsys gfxinfo <pkg> framestats` is read every ~0.4 s and deduplicated, giving per-frame total (IntendedVsync to FrameCompleted), UI thread (HandleInputStart to SyncQueued) and RenderThread+GPU (IssueDrawCommandsStart to GpuCompleted). The aggregate `gfxinfo` histogram is kept too.
- Memory: `dumpsys meminfo <pkg>` TOTAL PSS.
- After install the harness runs `cmd package compile -m speed -f <pkg>` and records its output.

## Cases

| Case            | What happens                                                                                              |
| --------------- | --------------------------------------------------------------------------------------------------------- |
| `cold_list`     | Force-stop, launch from the launcher activity, until the cached thread list settles. 10 runs.             |
| `cold_live`     | The server creates a thread while the app is dead; cold start until the list shows it.                    |
| `open_first_*`  | `pm clear`, pair, sync, then open the 4-, 400- and 3,000-message threads by deep link for the first time. |
| `open_cached_*` | Open the same thread again with the process alive.                                                        |
| `open_killed_*` | Force-stop, then open the thread by deep link (cold start into the chat).                                 |
| `fling_3000`    | 10 flings into history and 6 back in the 3,000-message thread.                                            |
| `stream_fling`  | A 20 KB markdown reply streams (24 chars every 25 ms) while the harness flings.                           |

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
5. Install with `adb install -r -g` and accept `cmd package compile -m speed -f`.

Nothing else is required: the harness reads no in-app markers.
