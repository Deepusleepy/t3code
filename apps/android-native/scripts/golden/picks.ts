// The plain lane's wire types. Each type names the upstream schema it narrows and the fields this
// client reads or sends; plain.ts emits the Kotlin type and golden fixture from it, with a writer for a payload
// and a reader for a success. `stored` types are also kept on the device as wire text, so they get both.
// A path step ending in [] walks into an array, one ending in {} into a record's values. `as` overrides a
// field the schema leaves untyped. `present` lists optional nullable fields whose explicit null is a value.

export type TypePick = {
  schema: [rpc: string, side: "payload" | "success"];
  variant?: string;
  fields: string[] | "all";
  names?: Record<string, string>;
  as?: Record<string, "string" | "raw">;
  present?: string[];
  stored?: true;
  seed: unknown;
};

export const ids: Record<string, string> = {
  threadId: "ThreadId",
  projectId: "ProjectId",
  projectIds: "ProjectId",
  runId: "RunId",
  messageId: "MessageId",
  environmentId: "EnvironmentId",
  sharedWithThreadIds: "ThreadId",
  itemId: "ItemId",
};

export const enums: Record<string, string> = {
  runtimeMode: "RuntimeMode",
  defaultRuntimeMode: "RuntimeMode",
  maxRuntimeMode: "RuntimeMode",
  supportedRuntimeModes: "RuntimeMode",
  interactionMode: "InteractionMode",
  creationSource: "CreationSource",
  outcome: "ForceStopOutcome",
  kind: "EndpointKind",
  status: "ProviderStatus",
  availability: "ProviderAvailability",
  defaultThreadEnvMode: "ThreadEnvMode",
  type: "WorkspaceKind",
};

const command = (variant: string, fields: string[], seed: object): TypePick => ({
  schema: ["orchestration.dispatchCommand", "payload"],
  variant,
  fields,
  seed: { type: variant, ...seed },
});

export const types: Record<string, TypePick> = {
  Dispatched: {
    schema: ["orchestration.dispatchCommand", "success"],
    fields: ["sequence"],
    seed: { sequence: 48 },
  },
  ArchiveThread: command("thread.archive", ["commandId", "threadId"], {
    commandId: "c-archive",
    threadId: "t1",
  }),
  UnarchiveThread: command("thread.unarchive", ["commandId", "threadId"], {
    commandId: "c-unarchive",
    threadId: "t1",
  }),
  DeleteThread: command("thread.delete", ["commandId", "threadId", "onlyIfUnused"], {
    commandId: "c-delete",
    threadId: "t1",
    onlyIfUnused: true,
  }),
  RenameThread: command(
    "thread.metadata.update",
    ["commandId", "threadId", "title", "regenerateTitle"],
    { commandId: "c-rename", threadId: "t1", title: 'Fix the "scroll" jank 😀' },
  ),
  SettleThread: command(
    "thread.settle",
    ["commandId", "threadId", "expectedLatestRunId", "settledAt"],
    {
      commandId: "c-settle",
      threadId: "t1",
      expectedLatestRunId: "r1",
      settledAt: "2026-12-15T08:00:00.000Z",
    },
  ),
  UnsettleThread: {
    ...command("thread.unsettle", ["commandId", "threadId", "reason", "restoreUnsettledAt"], {
      commandId: "c-unsettle",
      threadId: "t1",
      reason: "user",
      restoreUnsettledAt: null,
    }),
    present: ["restoreUnsettledAt"],
    names: { reason: "TriageReason" },
  },
  SnoozeThread: command("thread.snooze", ["commandId", "threadId", "snoozedUntil"], {
    commandId: "c-snooze",
    threadId: "t1",
    snoozedUntil: "9999-12-31T23:59:59.000Z",
  }),
  UnsnoozeThread: {
    ...command("thread.unsnooze", ["commandId", "threadId", "reason"], {
      commandId: "c-unsnooze",
      threadId: "t1",
      reason: "user",
    }),
    names: { reason: "TriageReason" },
  },
  PinThread: command("thread.pin", ["commandId", "threadId", "orderKey"], {
    commandId: "c-pin",
    threadId: "t1",
    orderKey: "n",
  }),
  UnpinThread: command("thread.unpin", ["commandId", "threadId"], {
    commandId: "c-unpin",
    threadId: "t1",
  }),
  ReorderActiveThread: command("thread.active.reorder", ["commandId", "threadId", "orderKey"], {
    commandId: "c-reorder",
    threadId: "t1",
    orderKey: "n",
  }),
  MarkThreadUnread: command("thread.mark-unread", ["commandId", "threadId"], {
    commandId: "c-unread",
    threadId: "t1",
  }),
  VisitThread: command("thread.visit", ["commandId", "threadId", "visitedAt"], {
    commandId: "c-visit",
    threadId: "t1",
    visitedAt: "2026-12-15T08:00:00.000Z",
  }),
  ArchivedQuery: {
    schema: ["orchestration.getArchivedShellSnapshot", "payload"],
    fields: ["compactShell", "compactIds"],
    seed: { compactShell: true, compactIds: true },
  },
  OlderSettledQuery: {
    schema: ["orchestration.getOlderSettledThreads", "payload"],
    fields: [
      "before.settledAt",
      "before.threadId",
      "projectIds",
      "limit",
      "compactShell",
      "compactIds",
    ],
    names: {
      before: "OlderSettledCursor",
    },
    seed: {
      before: { settledAt: "2026-12-10T00:00:00.000Z", threadId: "t1" },
      projectIds: ["p1"],
      limit: 25,
      compactShell: true,
      compactIds: true,
    },
  },
  ForceStopThread: {
    schema: ["orchestration.forceStopThread", "payload"],
    fields: ["threadId", "runId"],
    seed: { threadId: "t1", runId: "r1" },
  },
  ForceStopped: {
    schema: ["orchestration.forceStopThread", "success"],
    fields: ["outcome", "sharedWithThreadIds"],
    seed: { outcome: "shared", sharedWithThreadIds: ["t2", "t3"] },
  },
  RetryPreparedRun: command("prepared-run.retry", ["commandId", "threadId", "runId"], {
    commandId: "c-retry-setup",
    threadId: "t1",
    runId: "r1",
  }),
  WorktreeSetupQuery: {
    schema: ["subscribeWorktreeSetup", "payload"],
    fields: ["threadId", "includeProjectCheck"],
    seed: { threadId: "t1", includeProjectCheck: true },
  },
  WorktreeSetup: {
    schema: ["subscribeWorktreeSetup", "success"],
    fields: [
      "phase",
      "setupScript.name",
      "stages[].id",
      "stages[].status",
      "stages[].percent",
      "stages[].detail",
      "stages[].tail",
      "error",
      "startedAt",
    ],
    names: {
      phase: "WorktreePhase",
      setupScript: "WorktreeScript",
      "stages[]": "WorktreeStage",
      "stages[].id": "WorktreeStageId",
      "stages[].status": "WorktreeStageStatus",
    },
    seed: {
      threadId: "t1",
      phase: "failed",
      startedAt: "2026-12-15T08:00:00.000Z",
      endedAt: "2026-12-15T08:00:09.000Z",
      branch: "t3/fix-scroll",
      baseRef: "main",
      worktreePath: "/work/worktrees/fix-scroll",
      setupScript: { name: "Install", command: "pnpm i", terminalId: "term-1" },
      stages: [
        {
          id: "checkout",
          status: "done",
          startedAt: "2026-12-15T08:00:00.000Z",
          endedAt: "2026-12-15T08:00:04.000Z",
          percent: 100,
          detail: "1,204 files",
          tail: [],
        },
        {
          id: "setup-script",
          status: "failed",
          startedAt: "2026-12-15T08:00:04.000Z",
          endedAt: "2026-12-15T08:00:09.000Z",
          percent: null,
          detail: "exit code 1",
          tail: ["ERR_PNPM_NO_LOCKFILE", "install failed"],
        },
      ],
      error: "Setup script failed",
      sequence: 7,
      attemptId: "attempt-1",
    },
  },
  LaunchThread: {
    schema: ["orchestration.launchThread", "payload"],
    stored: true,
    fields: [
      "commandId",
      "creationSource",
      "threadId",
      "projectId",
      "title",
      "generateTitle",
      "modelSelection.instanceId",
      "modelSelection.model",
      "modelSelection.options",
      "runtimeMode",
      "interactionMode",
      "workspaceStrategy.type",
      "workspaceStrategy.branch",
      "workspaceStrategy.worktreePath",
      "workspaceStrategy.baseRef",
      "workspaceStrategy.startFromOrigin",
      "initialMessage.messageId",
      "initialMessage.text",
      "initialMessage.attachments",
    ],
    names: {
      modelSelection: "ModelPick",
      workspaceStrategy: "LaunchWorkspace",
      initialMessage: "LaunchMessage",
    },
    as: {
      "modelSelection.instanceId": "string",
      "modelSelection.model": "string",
      "modelSelection.options": "raw",
      "initialMessage.attachments": "raw",
    },
    seed: {
      commandId: "c-launch",
      creationSource: "mobile",
      threadId: "t-new",
      projectId: "p1",
      title: "Fix scroll",
      generateTitle: true,
      modelSelection: {
        instanceId: "codex",
        model: "gpt-5.4",
        options: [{ id: "reasoningEffort", value: "high" }],
      },
      runtimeMode: "approval-required",
      interactionMode: "default",
      workspaceStrategy: {
        type: "worktree",
        baseRef: "main",
        branch: "t3/fix-scroll",
        startFromOrigin: true,
      },
      initialMessage: {
        messageId: "m-new",
        text: "Fix the scroll jank\nin the feed",
        attachments: [],
      },
    },
  },
  Launched: {
    schema: ["orchestration.launchThread", "success"],
    fields: ["threadId", "resumed", "sequence"],
    seed: "launched",
  },
  ScratchProject: {
    schema: ["projects.ensureScratch", "success"],
    fields: ["projectId"],
    seed: { projectId: "p-scratch" },
  },
  BranchQuery: {
    schema: ["vcs.listRefs", "payload"],
    fields: ["cwd", "query", "limit"],
    seed: { cwd: "/work/app", query: "scroll", limit: 30 },
  },
  BranchList: {
    schema: ["vcs.listRefs", "success"],
    fields: [
      "refs[].name",
      "refs[].isRemote",
      "refs[].current",
      "refs[].isDefault",
      "isRepo",
      "hasPrimaryRemote",
      "nextCursor",
    ],
    names: { "refs[]": "BranchRef" },
    seed: {
      refs: [
        { name: "fix/scroll", current: true, isDefault: false, worktreePath: "/work/app" },
        {
          name: "origin/main",
          isRemote: true,
          remoteName: "origin",
          current: false,
          isDefault: true,
          worktreePath: null,
        },
      ],
      isRepo: true,
      hasPrimaryRemote: true,
      nextCursor: 2,
      totalCount: 9,
    },
  },
  ReadProjectFile: {
    schema: ["projects.readFile", "payload"],
    fields: ["cwd", "relativePath", "allowMissing"],
    seed: { cwd: "/work/app", relativePath: "t3.json", allowMissing: true },
  },
  ProjectFile: {
    schema: ["projects.readFile", "success"],
    fields: ["contents", "byteLength", "truncated", "exists", "readOnly"],
    seed: {
      relativePath: "t3.json",
      contents: '{\n  // team default\n  "defaultThreadEnvMode": "worktree",\n}\n',
      byteLength: 57,
      truncated: false,
      exists: true,
      readOnly: true,
    },
  },
  ListEntriesQuery: {
    schema: ["projects.listEntries", "payload"],
    fields: ["cwd", "directoryPath"],
    seed: { cwd: "/work/app", directoryPath: "src/my files" },
  },
  EntryList: {
    schema: ["projects.listEntries", "success"],
    fields: ["entries[].path", "entries[].kind", "entries[].ignored", "truncated"],
    names: { "entries[]": "ProjectEntry" },
    as: { "entries[].kind": "string" },
    seed: {
      entries: [
        { path: "src/my files/a b.ts", kind: "file" },
        { path: "src/my files/dist", kind: "directory", ignored: true },
      ],
      truncated: false,
    },
  },
  SearchEntriesQuery: {
    schema: ["projects.searchEntries", "payload"],
    fields: ["cwd", "query", "limit"],
    seed: { cwd: "/work/app", query: "feed list", limit: 200 },
  },
  FoundEntries: {
    schema: ["projects.searchEntries", "success"],
    fields: ["entries[].path", "entries[].kind", "entries[].ignored", "truncated"],
    names: { "entries[]": "ProjectEntry" },
    as: { "entries[].kind": "string" },
    seed: { entries: [{ path: "src/FeedList.tsx", kind: "file" }], truncated: true },
  },
  HostConfig: {
    schema: ["server.getConfig", "success"],
    stored: true,
    fields: [
      "environment.environmentId",
      "environment.label",
      "environment.serverVersion",
      "environment.capabilities.accessTokenRenewal",
      "environment.capabilities.attachmentUploads",
      "environment.capabilities.threadSettlement",
      "environment.capabilities.threadSnooze",
      "environment.capabilities.threadForceStop",
      "environment.capabilities.commandOutputStreaming",
      "homeDirectory",
      "scratchWorkspaceRoot",
      "providers[].instanceId",
      "providers[].driver",
      "providers[].displayName",
      "providers[].enabled",
      "providers[].installed",
      "providers[].status",
      "providers[].availability",
      "providers[].unavailableReason",
      "providers[].showInteractionModeToggle",
      "providers[].supportedRuntimeModes",
      "providers[].models[].slug",
      "providers[].models[].name",
      "providers[].models[].shortName",
      "providers[].models[].subProvider",
      "providers[].models[].isCustom",
      "providers[].models[].isDefault",
      "providers[].models[].isLegacy",
      "providers[].models[].aliases",
      "settings.defaultModelSelection.instanceId",
      "settings.defaultModelSelection.model",
      "settings.defaultModelSelection.options",
      "settings.defaultRuntimeMode",
      "settings.defaultThreadEnvMode",
      "settings.newWorktreesStartFromOrigin",
      "settings.projectSettingsOverrides{}.defaultModelSelection.instanceId",
      "settings.projectSettingsOverrides{}.defaultModelSelection.model",
      "settings.projectSettingsOverrides{}.defaultModelSelection.options",
      "settings.projectSettingsOverrides{}.defaultRuntimeMode",
      "settings.projectSettingsOverrides{}.defaultThreadEnvMode",
      "settings.projectSettingsOverrides{}.newWorktreesStartFromOrigin",
      "settings.projectSettingsOverrides{}.providerInstances{}.enabled",
      "managedPolicy.limits.maxRuntimeMode",
      "newProjectsRoot",
      "directEndpoints[].kind",
      "directEndpoints[].httpBaseUrl",
    ],
    names: {
      environment: "HostEnvironment",
      "environment.capabilities": "HostCapabilities",
      "providers[]": "HostProvider",
      "providers[].models[]": "HostModel",
      settings: "HostSettings",
      "settings.defaultModelSelection": "ModelPick",
      "settings.projectSettingsOverrides{}": "ProjectOverrides",
      "settings.projectSettingsOverrides{}.defaultModelSelection": "ModelPick",
      "settings.projectSettingsOverrides{}.providerInstances{}": "ProjectProvider",
      managedPolicy: "HostPolicy",
      "managedPolicy.limits": "HostLimits",
      "directEndpoints[]": "DirectEndpoint",
    },
    as: {
      "settings.defaultModelSelection.instanceId": "string",
      "settings.defaultModelSelection.model": "string",
      "settings.defaultModelSelection.options": "raw",
      "settings.defaultThreadEnvMode": "string",
      "settings.projectSettingsOverrides{}.defaultModelSelection.instanceId": "string",
      "settings.projectSettingsOverrides{}.defaultModelSelection.model": "string",
      "settings.projectSettingsOverrides{}.defaultModelSelection.options": "raw",
      "settings.projectSettingsOverrides{}.defaultThreadEnvMode": "string",
      "providers[].driver": "string",
    },
    present: ["settings.projectSettingsOverrides{}.defaultModelSelection"],
    seed: "config",
  },
  UploadSlotQuery: {
    schema: ["attachments.createUploadUrl", "payload"],
    variant: "image",
    fields: ["name", "mimeType", "sizeBytes"],
    as: { mimeType: "string" },
    seed: { type: "image", name: "shot.jpg", mimeType: "image/jpeg", sizeBytes: 182044 },
  },
  UploadSlot: {
    schema: ["attachments.createUploadUrl", "success"],
    fields: ["attachmentId", "relativeUrl"],
    seed: {
      attachmentId: "pending-0b5c2c9e-6d3a-4f43-9d55-2f1d1b0f3c11",
      relativeUrl: "/api/attachments/upload/eyJ2IjoxfQ.c2ln",
      expiresAt: 1798012800000,
    },
  },
  AttachmentUrlQuery: {
    schema: ["assets.createUrl", "payload"],
    fields: ["resource._tag", "resource.attachmentId"],
    names: { resource: "AttachmentResource" },
    as: { "resource._tag": "string" },
    seed: { resource: { _tag: "attachment", attachmentId: "t1-0b5c2c9e-6d3a-4f43-9d55-2f1d1b0f3c11" } },
  },
  HostFileUrlQuery: {
    schema: ["assets.createUrl", "payload"],
    fields: ["resource._tag", "resource.threadId", "resource.path", "resource.disposition"],
    names: { resource: "HostFileResource" },
    as: { "resource._tag": "string", "resource.disposition": "string" },
    seed: {
      resource: { _tag: "media-file", threadId: "t1", path: "src/data.json", disposition: "attachment" },
    },
  },
  AssetUrl: {
    schema: ["assets.createUrl", "success"],
    fields: ["relativeUrl", "fileRevision"],
    seed: {
      relativeUrl: "/api/assets/eyJ2IjoxfQ.c2ln/shot.jpg",
      expiresAt: 1798012800000,
      fileRevision: "182044-1798012800000",
    },
  },
  TurnItemQuery: {
    schema: ["orchestration.getTurnItem", "payload"],
    fields: ["threadId", "itemId", "revision"],
    seed: { threadId: "t1", itemId: "i1", revision: "2026-12-15T08:00:00.000Z" },
  },
  TurnItemAnswer: {
    schema: ["orchestration.getTurnItem", "success"],
    fields: ["item"],
    as: { item: "raw" },
    seed: "turnItem",
  },
  CommandOutputQuery: {
    schema: ["orchestration.subscribeCommandOutput", "payload"],
    fields: ["threadId", "itemId"],
    seed: { threadId: "t1", itemId: "i1" },
  },
  CommandOutputFrame: {
    schema: ["orchestration.subscribeCommandOutput", "success"],
    fields: ["kind", "text", "truncated", "running"],
    as: { kind: "string" },
    seed: { kind: "append", text: "\u001b[32m✓\u001b[0m 12 passed\r\n", truncated: true, running: true },
  },
};

export type RpcPick = { tag: string; payload: string | null; success: string };

export const rpcs: Record<string, RpcPick> = {
  archiveThread: {
    tag: "orchestration.dispatchCommand",
    payload: "ArchiveThread",
    success: "Dispatched",
  },
  unarchiveThread: {
    tag: "orchestration.dispatchCommand",
    payload: "UnarchiveThread",
    success: "Dispatched",
  },
  deleteThread: {
    tag: "orchestration.dispatchCommand",
    payload: "DeleteThread",
    success: "Dispatched",
  },
  renameThread: {
    tag: "orchestration.dispatchCommand",
    payload: "RenameThread",
    success: "Dispatched",
  },
  settleThread: {
    tag: "orchestration.dispatchCommand",
    payload: "SettleThread",
    success: "Dispatched",
  },
  unsettleThread: {
    tag: "orchestration.dispatchCommand",
    payload: "UnsettleThread",
    success: "Dispatched",
  },
  snoozeThread: {
    tag: "orchestration.dispatchCommand",
    payload: "SnoozeThread",
    success: "Dispatched",
  },
  unsnoozeThread: {
    tag: "orchestration.dispatchCommand",
    payload: "UnsnoozeThread",
    success: "Dispatched",
  },
  pinThread: {
    tag: "orchestration.dispatchCommand",
    payload: "PinThread",
    success: "Dispatched",
  },
  unpinThread: {
    tag: "orchestration.dispatchCommand",
    payload: "UnpinThread",
    success: "Dispatched",
  },
  reorderActiveThread: {
    tag: "orchestration.dispatchCommand",
    payload: "ReorderActiveThread",
    success: "Dispatched",
  },
  markThreadUnread: {
    tag: "orchestration.dispatchCommand",
    payload: "MarkThreadUnread",
    success: "Dispatched",
  },
  visitThread: {
    tag: "orchestration.dispatchCommand",
    payload: "VisitThread",
    success: "Dispatched",
  },
  worktreeSetup: {
    tag: "subscribeWorktreeSetup",
    payload: "WorktreeSetupQuery",
    success: "WorktreeSetup",
  },
  retryPreparedRun: {
    tag: "orchestration.dispatchCommand",
    payload: "RetryPreparedRun",
    success: "Dispatched",
  },
  forceStopThread: {
    tag: "orchestration.forceStopThread",
    payload: "ForceStopThread",
    success: "ForceStopped",
  },
  launchThread: { tag: "orchestration.launchThread", payload: "LaunchThread", success: "Launched" },
  ensureScratch: { tag: "projects.ensureScratch", payload: null, success: "ScratchProject" },
  createUploadSlot: {
    tag: "attachments.createUploadUrl",
    payload: "UploadSlotQuery",
    success: "UploadSlot",
  },
  attachmentUrl: { tag: "assets.createUrl", payload: "AttachmentUrlQuery", success: "AssetUrl" },
  hostFileUrl: { tag: "assets.createUrl", payload: "HostFileUrlQuery", success: "AssetUrl" },
  listEntries: { tag: "projects.listEntries", payload: "ListEntriesQuery", success: "EntryList" },
  searchEntries: {
    tag: "projects.searchEntries",
    payload: "SearchEntriesQuery",
    success: "FoundEntries",
  },
  listBranches: { tag: "vcs.listRefs", payload: "BranchQuery", success: "BranchList" },
  readProjectFile: {
    tag: "projects.readFile",
    payload: "ReadProjectFile",
    success: "ProjectFile",
  },
  getTurnItem: { tag: "orchestration.getTurnItem", payload: "TurnItemQuery", success: "TurnItemAnswer" },
};
