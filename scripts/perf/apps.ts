/**
 * The apps the Android benchmark knows. Adding an app is one entry: its APK (a file name inside
 * PERF_APK_DIR, or an absolute path), its package, and how a link pairs it and opens a thread.
 * The pairing contract every entry must meet is in README.md ("Pairing contract").
 */
export interface PerfApp {
  readonly apk: string;
  readonly pkg: string;
  /** Opens `<pairing URL>` from `t3 pair` and connects without taps. */
  readonly pairLink: (pairingUrl: string) => string;
  /** Opens one thread's chat. */
  readonly threadLink: (environmentId: string, threadId: string) => string;
}

const standardLinks = (scheme: string, autoConnect: boolean) => ({
  pairLink: (pairingUrl: string) =>
    `${scheme}://connections/new?pairingUrl=${encodeURIComponent(pairingUrl)}${autoConnect ? "&autoConnect=1" : ""}`,
  threadLink: (environmentId: string, threadId: string) =>
    `${scheme}://threads/${encodeURIComponent(environmentId)}/${encodeURIComponent(threadId)}`,
});

export const PERF_APPS = {
  rn: { apk: "mobile.apk", pkg: "com.t3tools.t3code", ...standardLinks("t3code", true) },
  nitro: { apk: "nitro.apk", pkg: "com.t3tools.nitrotrial", ...standardLinks("t3nitro", false) },
  native: { apk: "native.apk", pkg: "dev.deepu.fast", ...standardLinks("deepufast", false) },
  "native-base": {
    apk: "native-base.apk",
    pkg: "dev.deepu.fast",
    ...standardLinks("deepufast", false),
  },
  "native-candidate": {
    apk: "native-candidate.apk",
    pkg: "dev.deepu.fast",
    ...standardLinks("deepufast", false),
  },
} satisfies Record<string, PerfApp>;

export type PerfAppName = keyof typeof PERF_APPS;

export function perfApp(name: string): PerfApp {
  const app = (PERF_APPS as Record<string, PerfApp>)[name];
  if (!app) throw new Error(`unknown app ${name}; known: ${Object.keys(PERF_APPS).join(", ")}`);
  return app;
}
