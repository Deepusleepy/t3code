// oxlint-disable effecttsgo/node-builtin-import -- a build tool generate.sh runs inside the contracts package, outside any Effect program.
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

const seedsDir = process.env.SEEDS!;

const lines = (file: string): any[] =>
  NodeFS.readFileSync(NodePath.join(seedsDir, file), "utf8")
    .split("\n")
    .filter((line) => line.startsWith("{") || line.startsWith("["))
    .map((line) => JSON.parse(line));

export const launched = {
  threadId: "t-new",
  projection: lines("section-6.jsonl")[5].projection,
  resumed: false,
  sequence: 12,
};

export const projection = launched.projection;

const descriptor = lines("section-2.jsonl")[0];
const at = "2026-12-15T08:00:00.000Z";
const model = (slug: string, name: string, extra: object = {}) => ({
  slug,
  name,
  isCustom: false,
  capabilities: null,
  ...extra,
});
const provider = (instanceId: string, driver: string, extra: object) => ({
  instanceId,
  driver,
  enabled: true,
  installed: true,
  version: "1.0.0",
  status: "ready",
  auth: { status: "authenticated" },
  checkedAt: at,
  models: [],
  slashCommands: [{ name: "review", description: "Review the change" }],
  skills: [],
  ...extra,
});

export const config = {
  environment: {
    ...descriptor,
    capabilities: {
      ...descriptor.capabilities,
      threadForceStop: true,
      threadSnooze: true,
      worktreeLaunchWithoutBaseRef: true,
    },
  },
  auth: {
    policy: "remote-reachable",
    bootstrapMethods: ["one-time-token"],
    sessionMethods: ["bearer-access-token", "dpop-access-token"],
    sessionCookieName: "t3_session",
  },
  cwd: "/work/app",
  hostname: "studio",
  homeDirectory: "/Users/dev",
  keybindingsConfigPath: "/Users/dev/.t3/keybindings.json",
  keybindings: [],
  issues: [],
  providers: [
    provider("codex", "codex", {
      displayName: "Codex",
      showInteractionModeToggle: true,
      supportedRuntimeModes: ["approval-required", "auto-accept-edits", "full-access"],
      models: [
        model("gpt-5.4", "GPT-5.4", { shortName: "5.4", isDefault: true }),
        model("gpt-5.3", "GPT-5.3", { isLegacy: true }),
      ],
    }),
    provider("claude", "claudeAgent", {
      enabled: false,
      status: "warning",
      unavailableReason: "Sign in to Claude",
      models: [model("opus", "Claude Opus", { subProvider: "anthropic" })],
    }),
  ],
  availableEditors: [],
  directEndpoints: [
    { kind: "lan", httpBaseUrl: "http://192.168.1.20:3773" },
    { kind: "tailnet", httpBaseUrl: "http://studio.tail1234.ts.net:3773" },
  ],
  observability: {
    logsDirectoryPath: "/Users/dev/.t3/logs",
    localTracingEnabled: false,
    otlpTracesEnabled: false,
    otlpMetricsEnabled: false,
  },
  settings: {
    defaultModelSelection: { instanceId: "codex", model: "gpt-5.4" },
    defaultRuntimeMode: "auto-accept-edits",
    defaultThreadEnvMode: "worktree",
    newWorktreesStartFromOrigin: true,
    projectSettingsOverrides: {
      "p-docs": {
        defaultModelSelection: null,
        defaultRuntimeMode: "approval-required",
        defaultThreadEnvMode: "local",
        newWorktreesStartFromOrigin: false,
        providerInstances: { claude: { enabled: true }, codex: { enabled: false } },
      },
      "p-api": { defaultModelSelection: { instanceId: "claude", model: "opus" } },
    },
  },
  managedPolicy: {
    organization: "Example Corp",
    lockedSettings: ["defaultRuntimeMode"],
    limits: { maxRuntimeMode: "full-access" },
  },
  newProjectsRoot: "/Users/dev/Projects",
  scratchWorkspaceRoot: "/Users/dev/.t3/scratch",
  threadResumeCompletionMarker: true,
  shellResumeCompletionMarker: true,
};

const { outputOmitted: _withheld, ...settledCommand } = lines("appendix-B.jsonl")[8].event.payload;

export const turnItem = {
  item: {
    ...settledCommand,
    status: "failed",
    exitCode: 1,
    output:
      "\u001b[31mFAIL\u001b[0m src/feed.test.ts\r\n  ✗ keeps the anchor\n… output truncated for transport",
  },
};

export const usageConfig = {
  ...config,
  settings: { ...config.settings, favorites: [{ provider: "codex", model: "gpt-5.4" }] },
  providers: config.providers.map((p) => ({
    ...p,
    usageLimits: {
      checkedAt: at,
      windows: [{ id: "daily", kind: "session", label: "Daily", usedPercent: 23.5 }],
    },
  })),
};
