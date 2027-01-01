package dev.deepu.fast.core.fakehost

import dev.deepu.fast.core.engine.ConfigDigest
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * A believable host behind a [FakeHost]: a few projects and threads, one of them 3,000 rows long,
 * discovery and token exchange over HTTP, and a scripted run for every message sent: the run
 * starts, its reply streams token by token, and it completes. Each token, and then the completion,
 * waits for [pace]. A stop interrupts it. Every record carries the fields the strict codecs require.
 */
class FakeWorld(
  private val host: FakeHost,
  private val scope: CoroutineScope,
  private val pace: suspend () -> Unit = { delay(TOKEN_DELAY_MS) },
  longRows: Int = LONG_ROWS,
  val environment: String = ENVIRONMENT,
  val origin: String = ORIGIN,
  longThreads: Int = 1,
  private val answers: List<String> = ANSWERS,
  private val availableMemoryBytes: Long = 2048,
  private val totalMemoryBytes: Long = 8192,
) {
  var streamsCommandOutput = false
  @Volatile var scopes = "orchestration:read orchestration:operate settings:write filesystem:read"
  @Volatile var legacyTools = false
  @Volatile var olderBefore: String? = null
  @Volatile var ignoreFavorites = false
  @Volatile var favorites: JsonArray? = null
  @Volatile var codexUsage: JsonObject? = null
  @Volatile var codexCapabilities: JsonObject? = null
  @Volatile var modelCapabilityProfiles: JsonObject? = null
  @Volatile var modeLimits = EMPTY
  @Volatile var projectionFields: Map<String, JsonElement> = emptyMap()
  @Volatile var providerThreadId: String? = null
  @Volatile var diffText = "diff --git a/demo.txt b/demo.txt\n--- a/demo.txt\n+++ b/demo.txt\n@@ -1 +1 @@\n-old\n+new\n"
  val pairingLink = "$origin/pair#token=$CODE"

  private class World(val id: String, val projectId: String, var title: String) {
    var selection = obj("instanceId" to str("codex"), "model" to str("gpt-5.4"))
    var runtimeMode = "full-access"
    var archivedAt: String? = null
    val runs = ArrayList<JsonObject>()
    val messages = ArrayList<JsonObject>()
    val items = ArrayList<JsonObject>()
    val requests = ArrayList<JsonObject>()
    val log = ArrayList<JsonObject>()
    var sequence = 0L
    var base = 0L
    var updatedAt = BASE_TIME
    var askedAt = BASE_TIME
    var lastVisitedAt: String? = BASE_TIME
    var activeRun: String? = null
    var reply: Job? = null
    var lastText = ""
    var parent: String? = null
    var byProvider = false
    var sideChat = false
    var archivedWith: String? = null
    var place = Place()
    var guestMessages = 0
    var guestLinkUntil: String? = null
    var background: List<JsonObject> = emptyList()

    var stopsSlowly = false

    /** Runs the list never names, such as the host's own compaction of an idle thread. */
    val unlisted = HashSet<String>()
    var touchedAt: String? = null

    val completedAt: String?
      get() = updatedAt.takeIf { activeRun == null && runs.lastOrNull()?.string("status") != "preparing" }
    var worktree: String? = null
  }

  private data class Place(
    val settledOverride: String? = null,
    val settledAt: String? = null,
    val unsettledAt: String? = null,
    val snoozedUntil: String? = null,
    val snoozedAt: String? = null,
    val pinnedAt: String? = null,
    val pinOrderKey: String? = null,
    val activeOrderKey: String? = null,
  )

  private val threads = LinkedHashMap<String, World>()
  private val threadStreams = ArrayList<Pair<String, HostStream>>()
  private var heldThreads: ArrayList<HostStream>? = null
  private val shellStreams = ArrayList<HostStream>()
  private val shellLog = ArrayList<Pair<Long, String>>()
  private val withheldCards = HashSet<String>()
  private val settledUnseen = HashSet<String>()
  private val refusedOnce = HashSet<String>()
  private val unreadable = HashSet<String>()
  private var sequence = 0L
  private var issued = 0
  private var clock = 0L
  val ledger: CommandLedger
  private val launches = HashMap<String, String>()

  /** Answers `orchestration.launchThread` in place of the host when it returns a reply. */
  @Volatile var launchScript: ((ClientRequest) -> Reply?)? = null

  /** Why the host's orchestrator turns a launch down. A command id it refused once is refused for good. */
  @Volatile var launchRefusal: String? = null
  private val refusedLaunches = HashMap<String, String>()

  /** Whether the host makes the thread and then fails to read it back, so it answers a launch it accepted with an error. */
  @Volatile var launchFailsAfterMaking = false
  private val deletedThreads = HashSet<String>()

  /** Another device deletes [threadId]. Its id stays taken, and a repeat of the launch that made it is an error. */
  fun deleteThread(threadId: String) =
    synchronized(this) {
      threads.remove(threadId)?.let { world ->
        record(world, "thread.deleted", JsonObject(threadRecord(world) + ("deletedAt" to str(now()))))
      }
      deletedThreads += threadId
    }

  /** The name discovery gives the host. A pairing after a change stores the new one. */
  @Volatile var label: String = LABEL

  /** Whether the host's settings start new threads in a new worktree. */
  @Volatile var startsInWorktree = false

  /** Images clients put on this host, and the routes that take and serve them. */
  val attachments = FakeAttachments(this, System::currentTimeMillis)

  /** What stands in the projects' folders on this host. */
  val files = FakeFiles(this, attachments)

  /** Which of those folders are Git repositories, and their branches. */
  val git = FakeGit(this)

  init {
    for ((index, title) in TITLES.withIndex()) {
      val world = World("thread-${index + 1}", if (index % 2 == 0) "project-app" else "project-site", title)
      threads[world.id] = world
      seed(world, if (index < longThreads) longRows / 2 else 3 + index, TITLES.lastIndex - index)
    }
    host.onHttp(::http)
    host.onCall(CONFIG) { Reply.Success(config()) }
    host.onCall("pullRequests.routing") { request ->
      val hostName = request.payload.string("host") ?: return@onCall Reply.Fail(cause("InvalidRequest", "Missing host"))
      Reply.Success(obj("host" to str(hostName), "accountId" to str("fake-$hostName"), "viewer" to str("sam")))
    }
    host.onCall("server.getProviderRuntimeModeLimits") { Reply.Success(obj("limits" to modeLimits)) }
    host.onCall("server.updateSettings") { updateFavorites(it.payload) }
    host.onCall("server.getHostResources") {
      val sample = obj("sampledAt" to JsonPrimitive(1234), "cpuUtilization" to JsonPrimitive(0.375), "cpuCount" to JsonPrimitive(4),
        "availableMemoryBytes" to JsonPrimitive(availableMemoryBytes), "totalMemoryBytes" to JsonPrimitive(totalMemoryBytes), "diskFreeBytes" to JsonPrimitive(50), "diskTotalBytes" to JsonPrimitive(100))
      val disk = obj("mount" to str("/"), "freeBytes" to JsonPrimitive(50), "totalBytes" to JsonPrimitive(100), "isT3Storage" to JsonPrimitive(true))
      Reply.Success(if (legacyTools) sample else JsonObject(sample + ("disks" to JsonArray(listOf(disk)))))
    }
    host.onCall("orchestration.getThreadProjection") { request ->
      synchronized(this) {
        val world = threads[request.payload.string("threadId")] ?: return@synchronized Reply.Fail(cause("ThreadNotFound", "Missing thread"))
        val fields = (request.payload["fields"] as JsonArray).map { (it as JsonPrimitive).content }
        val slices = listOf("plans", "providerThreads", "checkpoints", "checkpointScopes").associateWith { if (it in fields) projectionFields[it] ?: EMPTY else EMPTY }
        Reply.Success(JsonObject(slices + ("thread" to threadRecord(world))))
      }
    }
    for (tag in listOf("orchestration.getFullThreadDiff", "orchestration.getTurnDiff")) {
      host.onCall(tag) { ( _, _, _, payload) ->
        Reply.Success(obj("threadId" to payload.getValue("threadId"), "fromTurnCount" to (payload["fromTurnCount"] ?: JsonPrimitive(0)),
          "toTurnCount" to payload.getValue("toTurnCount"), "diff" to str(diffText)))
      }
    }
    host.onCall("review.getDiffPreview") { preview(it.payload) }
    host.onCall("orchestration.searchThreads") { search(it.payload) }
    host.onStream(CONFIG_STREAM) { stream -> subscribeConfig(stream) }
    host.onStream(SHELL) { stream -> subscribeShell(stream) }
    host.onStream(THREAD) { stream -> subscribeThread(stream) }
    host.onCall(ARCHIVED) { Reply.Success(archivedSnapshot()) }
    host.onCall(FORCE_STOP) { request -> forceStop(request.payload.string("threadId")) }
    ledger = CommandLedger(host) { request -> refused(request) ?: null.also { command(request.payload) } }
    ledger.stamp = { synchronized(this) { sequence } }
    host.onCall(LAUNCH) { request -> launchScript?.invoke(request) ?: launchThread(request.payload) }
    attachments.register(host)
    files.register(host)
    git.register(host)
  }

  /** Threads launched so far, by the command id that made each. A repeat of a command id made none. */
  val launched: Map<String, String>
    get() = synchronized(this) { LinkedHashMap(launches) }

  private fun launchThread(input: JsonObject): Reply =
    synchronized(this) {
      val commandId = input.string("commandId")!!
      launches[commandId]?.let { made ->
        return@synchronized if (made in deletedThreads) launchError(input, "resolve-project", str("Project identity changed.")) else launchReply(made, resumed = true)
      }
      refusedLaunches[commandId]?.let { why -> return@synchronized launchError(input, "create-thread", cause("OrchestratorCommandPreviouslyRejectedError", why)) }
      git.refusal("/work/${input.string("projectId")}", input["workspaceStrategy"] as JsonObject)?.let { (name, why) -> return@synchronized launchError(input, name, why) }
      launchRefusal?.let { why ->
        refusedLaunches[commandId] = why
        return@synchronized launchError(input, "create-thread", cause("OrchestratorCommandRejectedError", why))
      }
      val threadId = input.string("threadId") ?: "thread-${threads.size + 1}"
      if (threadId in threads || threadId in deletedThreads) {
        refusedLaunches[commandId] = "Thread $threadId already exists."
        return@synchronized launchError(input, "create-thread", cause("OrchestratorThreadAlreadyExistsError", "Thread $threadId already exists."), "threadIdTaken" to JsonPrimitive(true))
      }
      val world = World(threadId, input.string("projectId")!!, input.string("title")!!)
      (input["modelSelection"] as? JsonObject)?.let { world.selection = it }
      input.string("runtimeMode")?.let { world.runtimeMode = it }
      world.sequence = ++sequence
      world.base = world.sequence
      world.updatedAt = now()
      world.askedAt = world.updatedAt
      threads[threadId] = world
      launches[commandId] = threadId
      val message = input["initialMessage"] as? JsonObject
      if (message != null) reply(world, message.string("messageId") ?: "$threadId-um-1", message.string("text").orEmpty(), attachments.claim(threadId, message["attachments"])) else shellChanged(world)
      if (launchFailsAfterMaking) launchError(input, "create-thread", cause("OrchestratorProjectionError", "Could not read the thread.")) else launchReply(threadId, resumed = false)
    }

  private fun launchError(input: JsonObject, operation: String, why: JsonElement, vararg more: Pair<String, JsonPrimitive>): Reply {
    val commandId = input.string("commandId")!!
    val failed = JsonObject(cause("ThreadLaunchError", "Thread launch $commandId failed during $operation.") + ("cause" to why))
    return Reply.Fail(
      obj("_tag" to str("OrchestrationV2ThreadLaunchError"), "commandId" to str(commandId), "projectId" to str(input.string("projectId")!!), "message" to str("Failed to launch thread"), "cause" to failed, *more)
    )
  }

  /** A check that failed before the host made anything, as upstream wraps it. */
  private fun launchError(input: JsonObject, name: String, why: String): Reply =
    Reply.Fail(
      obj("_tag" to str("OrchestrationV2ThreadLaunchError"), "commandId" to str(input.string("commandId")!!), "projectId" to str(input.string("projectId")!!), "message" to str(why), "cause" to cause(name, why))
    )

  private fun cause(name: String, message: String): JsonObject = obj("name" to str(name), "message" to str(message))

  private fun launchReply(threadId: String, resumed: Boolean): Reply =
    Reply.Success(
      obj(
        "threadId" to str(threadId),
        "projection" to (threads[threadId]?.let(::projection) ?: obj()),
        "resumed" to JsonPrimitive(resumed),
        "sequence" to JsonPrimitive(sequence),
      )
    )

  val threadIds: List<String>
    get() = synchronized(this) { threads.keys.toList() }

  /** The host's latest event sequence; an accepted command answers with it. */
  val sequenceNow: Long
    get() = synchronized(this) { sequence }

  fun itemCount(threadId: String): Int = synchronized(this) { threads.getValue(threadId).items.size }

  private fun seed(world: World, turns: Int, startMinute: Int) {
    for (turn in 1..turns) {
      val at = time((startMinute + turn).toLong() * 60_000)
      val run = "${world.id}-run-$turn"
      val user = "${world.id}-um-$turn"
      val assistant = "${world.id}-am-$turn"
      val prompt = PROMPTS[(turn + world.id.length) % PROMPTS.size]
      val answer = answers[(turn * 7 + world.id.length) % answers.size]
      world.runs += run(run, world, turn.toLong(), "completed", at, user, at)
      world.messages += message(user, world.id, run, "user", prompt, false, at)
      world.messages += message(assistant, world.id, run, "assistant", answer, false, at)
      world.items += userItem("${world.id}-ui-$turn", world.id, run, user, prompt, world.items.size + 1L, at)
      world.items += assistantItem("${world.id}-ai-$turn", world.id, run, assistant, answer, world.items.size + 1L, at, streaming = false)
      world.updatedAt = at
      world.askedAt = at
      world.lastText = answer
    }
    world.lastVisitedAt = if (world.id in UNREAD) time((startMinute + turns - 1).toLong() * 60_000) else world.updatedAt
    world.sequence = ++sequence
    world.base = world.sequence
  }

  private fun http(request: HttpRequest): HttpResponse =
    when {
      request.method == "GET" && request.url.endsWith("/.well-known/t3/environment") ->
        HttpResponse(200, """{"environmentId":"$environment","label":"$label","serverVersion":"0.9.0","orchestrationProtocolVersion":2,"capabilities":{"accessTokenRenewal":true}}""")
      request.method == "POST" && request.url.endsWith("/oauth/token") ->
        if (request.headers.none { it.first == "DPoP" }) HttpResponse(401, "")
        else if ("subject_token=$CODE" in request.body.orEmpty() || "subject_token=fake-" in request.body.orEmpty()) {
          HttpResponse(200, """{"access_token":"fake-${++issued}","token_type":"DPoP","expires_in":3600,"scope":"$scopes"}""")
        } else HttpResponse(401, """{"error":"invalid_grant"}""")
      else -> HttpResponse(404, "")
    }

  private fun updateFavorites(payload: JsonObject): Reply = synchronized(this) {
    val patch = payload.getValue("patch") as JsonObject
    if (!ignoreFavorites && !legacyTools) {
      val initial = (patch["migrateModelPreferences"] as? JsonObject)?.get("favorites") as? JsonArray
      val changed = (favorites ?: initial).orEmpty().toMutableList()
      for (item in patch["setModelFavorites"] as JsonArray) {
        val entry = item as JsonObject
        val model = JsonObject(entry - "favorite")
        changed.remove(model)
        if ((entry["favorite"] as JsonPrimitive).booleanOrNull == true) changed.add(model)
      }
      favorites = JsonArray(changed)
    }
    Reply.Success(config().getValue("settings"))
  }

  private fun preview(payload: JsonObject): Reply {
    val kind = payload.getValue("sourceKind")
    val deferred = !legacyTools && (payload["metadataOnly"] as? JsonPrimitive)?.booleanOrNull == true
    val file = obj("path" to str("demo.txt"), "previousPath" to JsonNull, "changeType" to str("change"), "additions" to JsonPrimitive(1), "deletions" to JsonPrimitive(1), "fingerprint" to str("demo"))
    val source = obj("id" to kind, "kind" to kind, "title" to str("Changes"), "baseRef" to str("main"), "headRef" to str("HEAD"),
      "diff" to str(if (deferred) "" else diffText), "diffHash" to str(diffText.hashCode().toString()), "truncated" to JsonPrimitive(false))
    val result = if (legacyTools) source else JsonObject(source + mapOf("files" to JsonArray(listOf(file)), "patchesDeferred" to JsonPrimitive(deferred)))
    return Reply.Success(obj("cwd" to payload.getValue("cwd"), "generatedAt" to str(BASE_TIME), "sources" to JsonArray(listOf(result))))
  }

  private fun search(payload: JsonObject): Reply = synchronized(this) {
    val query = payload.string("query")!!
    val projects = payload["projectIds"] as? JsonArray
    val titles = (payload["titlesOnly"] as? JsonPrimitive)?.booleanOrNull == true
    val limit = (payload["limit"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 50
    val rows = ArrayList<JsonObject>()
    val matches = ArrayList<JsonObject>()
    for (world in threads.values) {
      if (rows.size >= limit || matches.size >= limit) break
      if (world.archivedAt != null || world.id in unreadable || projects != null && str(world.projectId) !in projects) continue
      val message = if (titles) null else world.messages.lastOrNull { it.string("text")?.contains(query, ignoreCase = true) == true }
      if (message == null && !world.title.contains(query, ignoreCase = true)) continue
      if (olderBefore == null || world.olderThan(payload.string("olderSettledBefore"))) rows += shellThread(world)
      if (message != null) {
        val match = obj("threadId" to str(world.id), "projectId" to str(world.projectId), "source" to message.getValue("role"),
          "snippet" to str(message.string("text").orEmpty().take(240)), "messageCreatedAt" to message.getValue("createdAt"))
        matches += if (legacyTools) match else JsonObject(match + mapOf("messageId" to message.getValue("id"), "quality" to JsonPrimitive(0.8), "hits" to JsonPrimitive(1)))
      }
    }
    val reply = obj("matches" to JsonArray(matches))
    Reply.Success(if (legacyTools) reply else JsonObject(reply + mapOf("threads" to JsonArray(rows), "snapshotSequence" to JsonPrimitive(sequence))))
  }

  fun config(): JsonObject {
    val main = model("gpt-5.4", "GPT-5.4", isDefault = true)
    val capabilities = codexCapabilities?.takeUnless { legacyTools }
    val models = listOf(
      if (capabilities == null) main else JsonObject(main + ("capabilities" to capabilities)),
      model("gpt-5.3", "GPT-5.3", isDefault = false),
    )
    val codex = provider("codex", "codex", "Codex", enabled = true, models = models)
    val usage = codexUsage?.takeUnless { legacyTools }
    val config = obj(
      "environment" to
        obj(
          "environmentId" to str(environment), "label" to str(label), "serverVersion" to str("0.9.0"), "databaseMigration" to JsonPrimitive(31),
          "capabilities" to obj("shellOlderSettled" to JsonPrimitive(!legacyTools), "threadForceStop" to JsonPrimitive(true), "threadSnooze" to JsonPrimitive(true), "attachmentUploads" to JsonPrimitive(attachments.enabled), "commandOutputStreaming" to JsonPrimitive(streamsCommandOutput)),
        ),
      "homeDirectory" to str("/Users/fake"),
      "providers" to
        JsonArray(
          listOf(
            if (usage == null) codex else JsonObject(codex + ("usageLimits" to usage)),
            provider("claude", "claudeAgent", "Claude", enabled = false, models = listOf(model("opus", "Opus", isDefault = false))),
          )
        ),
      "settings" to
        obj(
          "favorites" to (favorites ?: JsonNull),
          "defaultModelSelection" to obj("instanceId" to str("codex"), "model" to str("gpt-5.4")),
          "defaultRuntimeMode" to str("full-access"),
          "defaultThreadEnvMode" to str(if (startsInWorktree) "worktree" else "local"),
        ),
      "directEndpoints" to JsonArray(listOf(obj("kind" to str("lan"), "httpBaseUrl" to str(ORIGIN)))),
      "threadResumeCompletionMarker" to JsonPrimitive(true),
      "shellResumeCompletionMarker" to JsonPrimitive(true),
    )

    val profiles = modelCapabilityProfiles?.takeUnless { legacyTools } ?: return config
    return JsonObject(config + ("modelCapabilityProfiles" to profiles))
  }

  fun subscribeConfig(stream: HostStream, cfg: JsonObject = config()) {
    val known = stream.request.payload.string("knownConfigDigest")
    val digest = ConfigDigest.ofConfigJson(cfg.toString())
    val event =
      if (known != null && known == digest) {
        obj("version" to JsonPrimitive(1), "type" to str("snapshotUnchanged"))
      } else {
        obj("version" to JsonPrimitive(1), "type" to str("snapshot"), "config" to cfg)
      }
    stream.emit(event)
  }

  private fun subscribeShell(stream: HostStream) =
    synchronized(this) {
      shellStreams.removeAll { !it.open }
      shellStreams += stream
      val after = (stream.request.payload["afterSequence"] as? JsonPrimitive)?.longOrNull
      val values = ArrayList<JsonElement>()
      if (after == null || after > sequence) {
        values += obj("kind" to str("snapshot"), "snapshot" to shellSnapshot())
      } else {
        val touched = LinkedHashMap<String, Long>()
        for ((at, id) in shellLog) if (at > after) touched[id] = at
        for ((id, at) in touched.entries.sortedBy { it.value }) values += threads[id]?.let { threadUpdated(it, at) } ?: threadRemoved(id, at)
      }
      values += HostWire.shellSynchronized(sequence)
      stream.emit(values)
    }

  /** Threads asked for from now on hear nothing until [answerThreads]. */
  fun holdThreads() = synchronized(this) { heldThreads = ArrayList() }

  fun answerThreads() = synchronized(this) { heldThreads.also { heldThreads = null }.orEmpty().filter { it.open }.forEach(::subscribeThread) }

  fun trimHistory(threadId: String) = synchronized(this) {
    val world = threads.getValue(threadId)
    world.base = world.sequence
    world.log.clear()
  }

  private fun subscribeThread(stream: HostStream) =
    synchronized(this) {
      heldThreads?.let { held ->
        held += stream
        return@synchronized
      }
      val id = stream.request.payload.string("threadId")
      val world = threads[id]
      if (world == null) {
        stream.fail(obj("_tag" to str("OrchestrationV2ThreadNotFoundError"), "message" to str("No thread $id")))
        return@synchronized
      }
      if (id in unreadable) {
        stream.fail(obj("_tag" to str("EnvironmentAuthorizationError"), "message" to str("No access to $id")))
        return@synchronized
      }
      threadStreams.removeAll { !it.second.open }
      threadStreams += world.id to stream
      val after = (stream.request.payload["afterSequence"] as? JsonPrimitive)?.longOrNull
      val values = ArrayList<JsonElement>()
      if (after != null && after >= world.base && after <= world.sequence) values += world.log.filter { it.sequenceOf() > after }
      else values += snapshot(world)
      values += HostWire.threadSynchronized
      stream.emit(values)
    }

  private fun command(command: JsonObject) {
    synchronized(this) {
      val world = threads[command.string("threadId")] ?: return
      when (command.string("type")) {
        "message.dispatch" -> dispatch(world, command, command.string("messageId") ?: return, command.string("text").orEmpty(), attachments.claim(world.id, command["attachments"]))
        "run.interrupt" -> stop(world, command.string("runId") ?: return, hold = (command["holdQueue"] as? JsonPrimitive)?.booleanOrNull == true)
        "queue.resume" -> {
          release(world)
          if (world.activeRun == null) startQueued(world)
          shellChanged(world)
        }
        "queued-run.start" -> {
          val run = command.string("runId") ?: return
          release(world)
          reorder(world, listOf(run) + waiting(world).map { it.string("id")!! }.filter { it != run })
          startQueued(world)
        }
        "queued-run.reorder" -> {
          val run = command.string("runId") ?: return
          val rest = waiting(world).map { it.string("id")!! }.filterTo(ArrayList()) { it != run }
          rest.add(command.string("beforeRunId")?.let(rest::indexOf) ?: rest.size, run)
          reorder(world, rest)
          shellChanged(world)
        }
        "queued-run.cancel" -> {
          leaveQueue(world, run(world, command.string("runId"))!!)
          shellChanged(world)
        }
        "queued-run.edit" -> {
          val message = world.messages.single { it.string("id") == run(world, command.string("runId"))!!.string("userMessageId") }
          val images = if (command["attachments"] is JsonArray) attachments.claim(world.id, command["attachments"]) else message.getValue("attachments")
          record(world, "message.updated", JsonObject(message + mapOf("text" to str(command.string("text")!!), "attachments" to images, "updatedAt" to str(now()))))
          shellChanged(world)
        }
        "queued-message.promote-to-steer" -> promote(world.id, run(world, command.string("queuedRunId"))!!.string("userMessageId")!!)
        "thread.user-input.dismiss" -> answered(world, command.string("requestId") ?: return)
        "prepared-run.retry" -> prepare(world, command.string("runId") ?: return, error = null)
        "runtime-request.respond" -> answered(world, command.string("requestId") ?: return)
        "thread.model-selection.set" -> {
          world.selection = command["modelSelection"] as JsonObject
          record(world, "thread.model-selection-updated", threadRecord(world))
          shellChanged(world)
        }
        "thread.runtime-mode.set" -> {
          world.runtimeMode = command.string("runtimeMode")!!
          record(world, "thread.runtime-mode-updated", threadRecord(world))
          shellChanged(world)
        }
        "thread.visit" -> {
          val at = command.string("visitedAt") ?: return
          if (world.lastVisitedAt.let { it != null && Instant.parse(it) >= Instant.parse(at) }) return
          world.lastVisitedAt = at
          record(world, "thread.visit-recorded", obj("lastVisitedAt" to str(at)))
          shellChanged(world)
        }
        "thread.settle", "thread.unsettle", "thread.snooze", "thread.unsnooze", "thread.pin", "thread.unpin", "thread.active.reorder", "thread.mark-unread" -> place(world, command)
        "thread.archive" -> {
          archive(world, now())
          for (chat in sideChats(world)) if (chat.archivedAt == null) archive(chat, world.archivedAt!!, with = world.id)
        }
        "thread.unarchive" -> {
          restore(world)
          for (chat in sideChats(world)) if (chat.archivedWith == world.id) restore(chat)
        }
        "thread.metadata.update" -> {
          world.title = command.string("title") ?: world.title
          shellChanged(world)
        }
        "thread.delete" -> {
          for (gone in inside(world) + world) {
            threads.remove(gone.id)
            gone.reply?.cancel()
            val sequence = ++sequence
            shellLog += sequence to gone.id
            shellStreams.removeAll { !it.open }
            for (stream in shellStreams) stream.emit(listOf(threadRemoved(gone.id, sequence)))
          }
        }
      }
    }
  }

  private fun sideChats(world: World): List<World> = threads.values.filter { it.sideChat && it.parent == world.id }

  private fun inside(world: World): List<World> = threads.values.filter { it.parent == world.id }.flatMap { inside(it) + it }

  /** Archiving ends what waits: open requests, queued messages, background work and the guest link. A restore brings none of it back. */
  private fun archive(world: World, at: String, with: String? = null) {
    cancelRequests(world, at)
    for (run in world.runs.filter { it.string("status") == "queued" || it.string("status") == "preparing" }) record(world, "run.updated", JsonObject(run + mapOf("status" to str("cancelled"), "queuePosition" to JsonNull, "completedAt" to str(at))))
    world.background = emptyList()
    world.guestMessages = 0
    world.guestLinkUntil = null
    world.archivedAt = at
    world.archivedWith = with
    shellChanged(world)
  }

  private fun restore(world: World) {
    world.archivedAt = null
    world.archivedWith = null
    shellChanged(world)
  }

  /** Another device does [type] to [threadId], with [fields] as its command carries them. */
  fun elsewhere(threadId: String, type: String, vararg fields: Pair<String, String?>) =
    command(JsonObject(mapOf("type" to str(type), "threadId" to str(threadId)) + fields.associate { (name, value) -> name to (value?.let(::str) ?: JsonNull) }))

  private fun place(world: World, command: JsonObject) {
    val now = now()
    val held = world.place
    if (command.string("type") == "thread.settle") cancelRequests(world, now)
    val next =
      when (command.string("type")) {
        "thread.settle" -> {
          val already = held.settledOverride == "settled" && held.settledAt != null && held.pinnedAt == null
          Place(settledOverride = "settled", settledAt = if (already) held.settledAt else command.string("settledAt") ?: now, unsettledAt = held.unsettledAt.takeIf { held.activeOrderKey == null })
        }
        "thread.unsettle" -> held.copy(settledOverride = "active", settledAt = null, unsettledAt = if (held.settledOverride == "active") held.unsettledAt else if ("restoreUnsettledAt" in command) command.string("restoreUnsettledAt") else now)
        "thread.snooze" -> held.copy(snoozedUntil = command.string("snoozedUntil"), snoozedAt = now)
        "thread.unsnooze" -> held.copy(snoozedUntil = null, snoozedAt = null)
        "thread.pin" ->
          held.copy(
            pinnedAt = held.pinnedAt ?: now, pinOrderKey = if (held.pinnedAt == null) command.string("orderKey") else held.pinOrderKey, snoozedUntil = null, snoozedAt = null,
            settledOverride = if (held.settledOverride == "settled") "active" else held.settledOverride, settledAt = null, unsettledAt = if (held.settledOverride == "settled") now else held.unsettledAt,
          )
        "thread.unpin" -> held.copy(pinnedAt = null, pinOrderKey = null)
        "thread.active.reorder" -> held.copy(activeOrderKey = command.string("orderKey"))
        else -> held
      }
    if (command.string("type") == "thread.mark-unread") world.lastVisitedAt = world.completedAt?.let { Instant.parse(it).minusMillis(1).toString() } ?: world.lastVisitedAt
    else if (next != held) world.touchedAt = now
    world.place = next
    if (command.string("type") == "thread.mark-unread") record(world, "thread.marked-unread", threadRecord(world))
    shellChanged(world)
  }

  /** Why the host will not move [world] as [command] asks, as its planner says it. */
  private fun blocked(world: World, command: JsonObject): String? {
    val type = command.string("type") ?: return null
    val id = world.id
    val pending = world.requests.filter { it.string("status") == "pending" }
    val working = world.completedAt == null
    val queued = world.runs.any { it.string("status") == "queued" }
    return when {
      type == "thread.archive" ->
        when {
          world.archivedAt != null -> "Thread $id is already archived."
          threads.values.any { it.parent == id && !it.sideChat && !it.byProvider && it.activeRun != null } -> "Thread $id has running delegated tasks. Wait for them or cancel them before archiving."
          else -> null
        }
      type == "thread.unarchive" -> if (world.archivedAt == null) "Thread $id is not archived." else null
      type in RUN_COMMANDS -> blockedRun(world, command)
      type !in PLACES -> null
      world.archivedAt != null -> "Thread $id is archived."
      type == "thread.settle" ->
        when {
          command.string("expectedLatestRunId").let { it != null && it != world.runs.lastOrNull()?.string("id") } -> "The thread received another run before settlement."
          pending.any { it.string("kind") != "user_input" || blocks(it) } -> "Thread $id is waiting on an approval or question. Answer it before settling."
          working -> "Thread $id is still running. Stop it before settling."
          queued -> "Thread $id has a queued message. Send it or remove it from the queue before settling."
          world.background.any(::holdsCompletion) -> "Thread $id is still running background agents or commands, and settling would end them. Wait for them to finish, or press Stop, then settle."
          else -> null
        }
      type == "thread.snooze" ->
        when {
          !Instant.parse(command.string("snoozedUntil")).isAfter(Instant.parse(time(LIVE_OFFSET_MS + clock * 1_000))) -> "Thread $id snooze wake time ${command.string("snoozedUntil")} is not in the future."
          pending.any { it.string("kind") != "user_input" } -> "Thread $id has a pending approval and cannot be snoozed."
          queued -> "Thread $id has a queued run and cannot be snoozed."
          else -> null
        }
      type == "thread.active.reorder" -> if (world.place.pinnedAt != null || world.place.settledOverride == "settled") "Thread $id is not in the active list." else null
      else -> null
    }
  }

  private fun blockedRun(world: World, command: JsonObject): String? {
    val id = command.string("runId") ?: command.string("queuedRunId")
    val run = run(world, id)
    val queued = run?.string("status") == "queued"
    val author = run?.let { asked -> world.messages.firstOrNull { it.string("id") == asked.string("userMessageId") } }
    val automatic = author != null && ("delegatedCompletion" in author || "notification" in author)
    return when (command.string("type")) {
      "message.dispatch" -> if (command.string("deliveryIntent") == "steer" && isStopping(world)) "Target run ${world.activeRun} is stopping and cannot be steered." else null
      "run.interrupt" -> if (id == world.activeRun || run?.string("status") == "preparing" || (world.activeRun == null && world.background.isNotEmpty() && id == lastRan(world)?.string("id"))) null else "Run $id is not interruptible."
      "queued-run.start" ->
        when {
          world.activeRun != null || !queued || automatic -> "A queued user message can only be sent now while the thread is stopped."
          else -> null
        }
      "queued-run.reorder" -> {
        val before = command.string("beforeRunId")
        when {
          !queued -> "Run $id is not queued."
          automatic -> "Automatic completion deliveries cannot be reordered."
          before != null && run(world, before)?.string("status") != "queued" -> "Queue target $before is not queued."
          else -> null
        }
      }
      "queued-run.cancel" -> if (queued) null else "Run $id is not queued."
      "queued-run.edit" ->
        when {
          command.string("text").isNullOrBlank() -> "Queued run $id cannot be edited to an empty message."
          !queued -> "Run $id is not queued."
          automatic -> "Automatic completion deliveries cannot be edited."
          author?.get("sender") is JsonObject -> "A guest's message cannot be edited. Cancel it instead."
          else -> null
        }
      "queued-message.promote-to-steer" ->
        when {
          !queued -> "Queued run $id is not queued."
          automatic -> "Automatic completion deliveries cannot be promoted to Steer."
          command.string("targetRunId") != world.activeRun || world.activeRun == null -> "Target run ${command.string("targetRunId")} is not active."
          isStopping(world) -> "Target run ${world.activeRun} is stopping and cannot be steered."
          else -> null
        }
      else -> null
    }
  }

  private fun run(world: World, id: String?): JsonObject? = world.runs.firstOrNull { it.string("id") == id }

  private fun lastRan(world: World): JsonObject? = world.runs.lastOrNull { it.string("status") != "queued" && it.string("status") != "cancelled" }

  private fun waiting(world: World): List<JsonObject> = world.runs.filter { it.string("status") == "queued" }.sortedBy { (it["queuePosition"] as? JsonPrimitive)?.longOrNull ?: 0L }

  private fun isStopping(world: World): Boolean = world.activeRun != null && world.items.any { it.string("type") == "run_interrupt_request" && it.string("runId") == world.activeRun }

  private fun release(world: World) {
    for (run in waiting(world)) if ((run["queueHeld"] as? JsonPrimitive)?.booleanOrNull == true) record(world, "run.updated", JsonObject(run + ("queueHeld" to JsonPrimitive(false))))
  }

  private fun reorder(world: World, order: List<String>) {
    for ((position, id) in order.withIndex()) {
      val run = run(world, id)!!
      if ((run["queuePosition"] as? JsonPrimitive)?.longOrNull != position + 1L) record(world, "run.updated", JsonObject(run + ("queuePosition" to JsonPrimitive(position + 1))))
    }
  }

  private fun leaveQueue(world: World, run: JsonObject) = record(world, "run.updated", JsonObject(run + mapOf("status" to str("cancelled"), "queuePosition" to JsonNull, "completedAt" to str(now()))))

  private fun stop(world: World, id: String, hold: Boolean) {
    if (world.activeRun == null) {
      if (run(world, id)?.string("status") == "preparing") {
        record(world, "turn-item.updated", interruptItem("${world.id}-stop-$id", world.id, id, world.items.size + 1L, now()))
        record(world, "run.updated", JsonObject(run(world, id)!! + mapOf("status" to str("interrupted"), "completedAt" to str(now()))))
      }
      world.background = emptyList()
      shellChanged(world)
      return
    }
    if (hold) for (run in waiting(world)) record(world, "run.updated", JsonObject(run + ("queueHeld" to JsonPrimitive(true))))
    val at = now()
    record(world, "turn-item.updated", interruptItem("${world.id}-stop-$id", world.id, id, world.items.size + 1L, at))
    if (!world.stopsSlowly) interrupt(world) else shellChanged(world)
  }

  fun starting(threadId: String) = synchronized(this) {
    val world = threads.getValue(threadId)
    record(world, "run.updated", JsonObject(run(world, world.activeRun!!)!! + ("status" to str("starting"))))
  }

  fun stopSlowly(threadId: String) = synchronized(this) { threads.getValue(threadId).stopsSlowly = true }

  fun stopped(threadId: String) = synchronized(this) { interrupt(threads.getValue(threadId)) }

  /** Upstream's delivery of one message: a turn of its own when idle, else queued when the user asked for that, else to the running agent. */
  private fun dispatch(world: World, command: JsonObject, userMessage: String, prompt: String, images: JsonArray) {
    val active = world.activeRun
    val waits = (command["dispatchMode"] as? JsonObject)?.string("type") == "queue_after_active" || (command.string("deliveryIntent") == "auto" && isStopping(world))
    if (active == null || waits) release(world)
    when {
      active == null -> reply(world, userMessage, prompt, images)
      waits -> {
        enqueue(world, userMessage, prompt, images, waiting(world).size + 1, held = false)
        shellChanged(world)
      }
      else -> steer(world, active, userMessage, prompt, images, "steer")
    }
  }

  private fun reply(world: World, userMessage: String, prompt: String, images: JsonArray = EMPTY) {
    world.reply?.cancel()
    val turn = world.runs.size + 1
    val at = now()
    val run = "${world.id}-run-$turn"
    world.askedAt = at
    record(world, "run.created", run(run, world, turn.toLong(), "running", at, userMessage, null))
    record(world, "message.updated", message(userMessage, world.id, run, "user", prompt, false, at, images))
    answer(world, turn, run, userMessage, prompt, images, "turn_start", at)
  }

  private fun enqueue(world: World, userMessage: String, prompt: String, images: JsonArray, position: Int, held: Boolean, author: JsonObject = JsonObject(emptyMap())): String {
    val turn = world.runs.size + 1
    val at = now()
    val run = "${world.id}-run-$turn"
    val queued = mapOf("startedAt" to JsonNull, "queuePosition" to JsonPrimitive(position), "queueHeld" to JsonPrimitive(held))
    record(world, "run.created", JsonObject(run(run, world, turn.toLong(), "queued", at, userMessage, null) + queued))
    record(world, "message.updated", JsonObject(message(userMessage, world.id, run, "user", prompt, false, at, images) + author))
    return run
  }

  private fun steer(world: World, run: String, userMessage: String, prompt: String, images: JsonArray, intent: String) {
    val at = now()
    world.askedAt = at
    record(world, "message.updated", message(userMessage, world.id, run, "user", prompt, false, at, images))
    record(world, "turn-item.updated", userItem("${world.id}-ui-$userMessage", world.id, run, userMessage, prompt, world.items.size + 1L, at, images, intent))
    shellChanged(world)
  }

  private fun startQueued(world: World) {
    val next = world.runs.filter { it.string("status") == "queued" && (it["queueHeld"] as? JsonPrimitive)?.booleanOrNull != true }.minByOrNull { (it["queuePosition"] as JsonPrimitive).longOrNull ?: 0L } ?: return
    val at = now()
    val run = next.string("id")!!
    val message = world.messages.single { it.string("id") == next.string("userMessageId") }
    record(world, "run.updated", JsonObject(next + mapOf("status" to str("running"), "queuePosition" to JsonNull, "startedAt" to str(at))))
    answer(world, (next["ordinal"] as JsonPrimitive).longOrNull!!.toInt(), run, message.string("id")!!, message.string("text").orEmpty(), message["attachments"] as JsonArray, "queued_turn", at)
  }

  private fun answer(world: World, turn: Int, run: String, userMessage: String, prompt: String, images: JsonArray, intent: String, at: String) {
    val assistant = "${world.id}-am-$turn"
    val item = "${world.id}-ai-$turn"
    val waiting = world.items.firstOrNull { it.string("messageId") == userMessage }
    val asked = userItem(waiting?.string("id") ?: "${world.id}-ui-$turn", world.id, run, userMessage, prompt, (waiting?.get("ordinal") as? JsonPrimitive)?.longOrNull ?: (world.items.size + 1L), at, images, intent)
    val ordinal = world.items.size + if (waiting == null) 2L else 1L
    world.activeRun = run
    record(world, "turn-item.updated", asked)
    record(world, "message.updated", message(assistant, world.id, run, "assistant", "", true, at))
    record(world, "turn-item.updated", assistantItem(item, world.id, run, assistant, "", ordinal, at, streaming = true))
    shellChanged(world)
    val text = REPLY + prompt.take(60) + "."
    world.reply =
      scope.launch {
        var offset = 0
        while (offset < text.length) {
          pace()
          val end = minOf(text.length, offset + TOKEN_CHARS)
          synchronized(this@FakeWorld) {
            val sequence = ++sequence
            world.sequence = sequence
            val delta =
              JsonObject(
                linkedMapOf(
                  "kind" to str("text-delta"), "sequence" to JsonPrimitive(sequence), "target" to str("message"), "id" to str(assistant),
                  "mirrorItemId" to str(item), "offset" to JsonPrimitive(offset), "chunk" to str(text.substring(offset, end)), "occurredAt" to str(at),
                )
              )
            world.log += delta
            world.messages.upsert(message(assistant, world.id, run, "assistant", text.substring(0, end), true, at))
            world.items.upsert(assistantItem(item, world.id, run, assistant, text.substring(0, end), ordinal, at, streaming = true))
            send(world, listOf(delta))
          }
          offset = end
        }
        pace()
        synchronized(this@FakeWorld) { finish(world, run, turn, userMessage, assistant, item, ordinal, at, text, "completed") }
      }
  }

  /** Makes [threadId] a subagent of [parent], one its provider runs by itself when [byProvider], or a [sideChat] of it. */
  fun nest(threadId: String, parent: String, byProvider: Boolean = false, sideChat: Boolean = false) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      world.parent = parent
      world.byProvider = byProvider
      world.sideChat = sideChat
      shellChanged(world)
    }

  /** The host tidies the idle [threadId] in a run of its own, which the list leaves out. */
  fun compact(threadId: String) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      val turn = world.runs.size + 1
      val run = "${world.id}-run-$turn"
      val at = now()
      world.unlisted += run
      record(world, "run.created", run(run, world, turn.toLong(), "completed", at, "${world.id}-um-$turn", at))
      shellChanged(world)
    }

  /** A turn starts on [threadId] and stays at work until [complete] or [fail]. */
  fun work(threadId: String, startedAt: Instant? = null) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      startWaiting(world, startedAt?.toString() ?: now())
      shellChanged(world)
    }

  fun command(threadId: String, input: String, over: Boolean = false) = liveItem(threadId, "command_execution", input, over, mapOf("input" to str(input)))

  fun subagent(threadId: String, title: String, child: String, over: Boolean = false, nativeId: String? = null) =
    liveItem(
      threadId, "subagent", title, over,
      mapOf(
        "title" to str(title), "subagentId" to str("sub-$child"), "origin" to str("app_owned"), "driver" to str("codex"), "providerInstanceId" to str("codex"),
        "childThreadId" to str(child), "prompt" to str(title), "result" to JsonNull,
        "nativeItemRef" to (nativeId?.let { obj("driver" to str("codex"), "nativeId" to str(it), "strength" to str("strong")) } ?: JsonNull),
      ),
    )

  private fun liveItem(threadId: String, type: String, name: String, over: Boolean, fields: Map<String, JsonElement>) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      val id = "$threadId-$type-$name"
      val held = world.items.firstOrNull { it.string("id") == id }
      val at = now()
      val item =
        mapOf(
          "id" to str(id), "threadId" to str(threadId), "runId" to str(checkNotNull(world.activeRun)), "nodeId" to JsonNull, "providerThreadId" to JsonNull, "providerTurnId" to JsonNull, "nativeItemRef" to JsonNull,
          "parentItemId" to JsonNull, "ordinal" to (held?.get("ordinal") ?: JsonPrimitive(world.items.size + 1L)), "status" to str(if (over) "completed" else "running"), "title" to JsonNull,
          "startedAt" to (held?.get("startedAt") ?: str(at)), "completedAt" to if (over) str(at) else JsonNull, "updatedAt" to str(at), "type" to str(type),
        )
      record(world, "turn-item.updated", JsonObject(item + fields))
    }

  fun askOne(threadId: String, id: String, question: String, choices: List<String> = listOf("main", "develop")) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      val (run, at) = startWaiting(world)
      record(world, "runtime-request.updated", request(id, "pending", at, kind = "user_input"))
      val asked = obj("id" to str("answer"), "header" to JsonNull, "question" to str(question), "options" to JsonArray(choices.map { obj("label" to str(it), "description" to JsonNull) }))
      record(world, "turn-item.updated", JsonObject(questionItem("${world.id}-qi-$id", world.id, run, id, question, world.items.size + 1L, at) + ("questions" to JsonArray(listOf(asked)))))
      shellChanged(world)
    }

  /** The turn under way on [threadId] fails. */
  fun fail(threadId: String) = synchronized(this) { end(threads.getValue(threadId), "failed") }

  /** Something [threadId] started keeps going after its turn, such as a dev server. It is over when [kind] is null. */
  fun background(threadId: String, kind: String?, needsUser: Boolean = false, description: String? = null, child: String? = null, taskId: String = "task-1", nativeItemId: String? = null) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      val attention = if (needsUser) mapOf("awaited" to JsonPrimitive(true), "needsUserAction" to JsonPrimitive(true), "needsUserActionAt" to str(now())) else emptyMap()
      world.background = if (kind == null) emptyList() else listOf(JsonObject(mapOf("taskId" to str(taskId), "kind" to str(kind)) + listOfNotNull(nativeItemId?.let { "nativeItemId" to str(it) }, description?.let { "description" to str(it) }, child?.let { "childThreadId" to str(it) }) + attention))
      shellChanged(world)
    }

  /** [threadId] is open to a guest through a link, and [messages] of theirs wait for the owner. */
  fun shareWithGuest(threadId: String, messages: Int = 0) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      world.guestLinkUntil = time(LIVE_OFFSET_MS * 2)
      world.guestMessages = messages
      record(world, "thread.guest-share-updated", threadRecord(world))
      shellChanged(world)
    }

  /** Another client moves [threadId] to the worktree at [path]. */
  fun move(threadId: String, path: String) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      world.worktree = path
      record(world, "thread.metadata-updated", threadRecord(world))
      shellChanged(world)
    }

  /** Starts a turn on [threadId] whose worktree the host cannot make, and returns its run. A retry of that run leaves it preparing. */
  fun failSetup(threadId: String, error: String): String =
    synchronized(this) {
      val world = threads.getValue(threadId)
      "${world.id}-run-${world.runs.size + 1}".also { prepare(world, it, error) }
    }

  private fun prepare(world: World, run: String, error: String?) {
    val held = world.runs.firstOrNull { it.string("id") == run }
    val ordinal = (held?.get("ordinal") as? JsonPrimitive)?.longOrNull ?: (world.runs.size + 1L)
    val at = now()
    if (held?.string("status") == "interrupted") {
      world.items.firstOrNull { it.string("runId") == run && it.string("type") == "run_interrupt_request" }?.let { marker ->
        record(world, "turn-item.updated", JsonObject(marker + mapOf("status" to str("cancelled"), "updatedAt" to str(at))))
      }
    }
    val prepared = run(run, world, ordinal, if (error == null) "preparing" else "failed", at, "${world.id}-um-$ordinal", at.takeIf { error != null })
    val strategy = obj("type" to str("worktree"), "baseRef" to str("main"))
    record(world, if (held == null) "run.created" else "run.updated", JsonObject(prepared + mapOf("startedAt" to JsonNull, "workspacePreparation" to strategy)))
    val item = "${world.id}-se-$ordinal"
    val place = world.items.firstOrNull { it.string("id") == item }?.let { (it["ordinal"] as JsonPrimitive).longOrNull } ?: (world.items.size + 1L)
    record(world, "turn-item.updated", setupErrorItem(item, world.id, run, error ?: "Retried", if (error == null) "cancelled" else "failed", place, at))
    shellChanged(world)
  }

  /**
   * Starts a turn on [threadId] that waits on one request per entry, in order. A null prompt is a
   * request whose card has not arrived; a blank one is a card that cannot be answered. With
   * [feedback] the host takes a reason along with a decline.
   */
  fun ask(threadId: String, requests: List<Pair<String, String?>>, feedback: Boolean = false, sameRun: Boolean = false) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      val (run, at) = if (sameRun) checkNotNull(world.activeRun) to now() else startWaiting(world)
      for ((id, prompt) in requests) {
        record(world, "runtime-request.updated", request(id, "pending", at, feedback = feedback))
        if (prompt != null) record(world, "turn-item.updated", approvalItem("${world.id}-ri-$id", world.id, run, id, prompt, world.items.size + 1L, at))
      }
      shellChanged(world)
    }

  /**
   * Starts a turn on [threadId] that waits on one question card per entry, in order, asking its
   * prompt twice: which targets (any of api and web), then which branch (main, develop or a typed one).
   * Without [blocks] the last run asked and went on, and a normal message answers it.
   */
  fun askQuestions(threadId: String, requests: List<Pair<String, String>>, blocks: Boolean = true) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      val (run, at) = if (blocks) startWaiting(world) else world.runs.last().string("id")!! to now()
      for ((id, prompt) in requests) {
        record(world, "runtime-request.updated", request(id, "pending", at, kind = "user_input", blocks = blocks))
        record(world, "turn-item.updated", questionItem("${world.id}-qi-$id", world.id, run, id, prompt, world.items.size + 1L, at))
      }
      shellChanged(world)
    }

  private fun startWaiting(world: World, at: String = now()): Pair<String, String> {
    val turn = world.runs.size + 1
    val run = "${world.id}-run-$turn"
    world.activeRun = run
    record(world, "run.created", run(run, world, turn.toLong(), "running", at, "${world.id}-um-$turn", null))
    return run to at
  }

  /**
   * Queues one message per entry of [texts] on [threadId], each behind the last, all paused when [paused].
   * [author] is the message fields that name a sender. A queued message has no turn item until its run starts.
   */
  fun queue(threadId: String, texts: List<String>, paused: Boolean, author: JsonObject = JsonObject(emptyMap())) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      for ((position, text) in texts.withIndex()) enqueue(world, "${world.id}-um-${world.runs.size + 1}", text, EMPTY, position, paused, author)
      shellChanged(world)
    }

  /** Another device edits the images of the queued [messageId] on [threadId], as `queued-run.edit` does: the message keeps its id, each image that stays keeps its own, and the time of the edit shows. */
  fun editImages(threadId: String, messageId: String, edit: (List<JsonElement>) -> List<JsonElement>) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      queuedRun(world, messageId)
      val message = world.messages.single { it.string("id") == messageId }
      val edited = mapOf("attachments" to JsonArray(edit(message.getValue("attachments") as JsonArray)), "updatedAt" to JsonPrimitive(now()))
      record(world, "message.updated", JsonObject(message + edited))
      world.items.firstOrNull { it.string("messageId") == messageId }?.let { record(world, "turn-item.updated", JsonObject(it + edited)) }
    }

  /** Another device sends the queued [messageId] on to the running agent. The host writes the message anew, so an earlier edit no longer shows in its times. */
  fun promote(threadId: String, messageId: String) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      val message = world.messages.single { it.string("id") == messageId }
      val queued = queuedRun(world, messageId)
      val id = queued.string("id")!!
      val target = world.activeRun!!
      when {
        message.string("text").orEmpty().startsWith("/") -> reorder(world, listOf(id) + waiting(world).map { it.string("id")!! }.filter { it != id })
        run(world, target)?.string("status") == "starting" -> record(world, "run.updated", JsonObject(queued + ("steerWhenReadyRunId" to str(target))))
        else -> {
          leaveQueue(world, queued)
          steer(world, target, messageId, message.string("text").orEmpty(), message["attachments"] as JsonArray, "promoted_queued_to_steer")
        }
      }
    }

  /** The host puts back the steer [messageId], which the agent never read: it is written anew and waits in the queue. */
  fun putBack(threadId: String, messageId: String) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      val message = world.messages.single { it.string("id") == messageId }
      val item = world.items.single { it.string("messageId") == messageId && it.string("inputIntent") == "steer" }
      val run = enqueue(world, messageId, message.string("text").orEmpty(), message["attachments"] as JsonArray, position = 0, held = false)
      val waits = mapOf("runId" to str(run), "inputIntent" to str("queued_turn"), "status" to str("pending"), "startedAt" to JsonNull, "completedAt" to JsonNull, "updatedAt" to str(now()))
      record(world, "turn-item.updated", JsonObject(item + waits))
      shellChanged(world)
    }

  /** The running agent on [threadId] ends its turn, and the first queued message that is not held starts the next. */
  fun complete(threadId: String) =
    synchronized(this) {
      val world = threads.getValue(threadId)
      end(world, "completed")
      startQueued(world)
    }

  private fun queuedRun(world: World, messageId: String): JsonObject = world.runs.single { it.string("userMessageId") == messageId && it.string("status") == "queued" }

  /** Snapshots leave out the card of [requestId] while its request stays pending, as from a host that has not sent the card yet. */
  fun withholdCard(requestId: String) = synchronized(this) { withheldCards += requestId }

  /** Stops withholding the card of [requestId] and sends it again on [threadId], unchanged. */
  fun replayCard(threadId: String, requestId: String) =
    synchronized(this) {
      withheldCards -= requestId
      val world = threads.getValue(threadId)
      record(world, "turn-item.updated", world.items.first { it.string("requestId") == requestId })
    }

  /** The host settles [requestId] on its own, as when it is answered elsewhere. */
  fun resolve(threadId: String, requestId: String) = synchronized(this) { answered(threads.getValue(threadId), requestId) }

  /** Another device answers [requestId], and clients hear of it only once one of them answers it too. The host refuses that answer. */
  fun resolveUnseen(requestId: String) = synchronized(this) { settledUnseen += requestId }

  /** The host refuses the next answer to [requestId] and keeps the request pending. */
  fun refuseOnce(requestId: String) = synchronized(this) { refusedOnce += requestId }

  /** The client may no longer read [threadId]: every later subscribe to it is refused. */
  fun revokeRead(threadId: String) = synchronized(this) { unreadable += threadId }

  private fun refused(request: ClientRequest): Reply.Fail? =
    synchronized(this) {
      threads[request.payload.string("threadId")]?.let { blocked(it, request.payload) }?.let { return ledger.refuseWhilePlanning(request, it) }
      val id = request.payload.string("requestId") ?: return null
      if (refusedOnce.remove(id)) return CommandLedger.refusal(request)
      if (!settledUnseen.remove(id)) return null
      threads[request.payload.string("threadId")]?.let { answered(it, id) }
      ledger.refuseAnswered(request)
    }

  private fun answered(world: World, id: String) {
    record(world, "runtime-request.updated", request(id, "resolved", now()))
    shellChanged(world)
  }

  private fun interrupt(world: World) = end(world, "interrupted")

  private fun end(world: World, status: String) {
    val run = world.runs.firstOrNull { it.string("id") == world.activeRun } ?: return
    world.reply?.cancel()
    world.reply = null
    val done = now()
    record(world, "run.updated", JsonObject(run + mapOf("status" to str(status), "completedAt" to str(done))))
    world.activeRun = null
    world.updatedAt = done
    shellChanged(world)
  }

  private fun finish(world: World, run: String, turn: Int, userMessage: String, assistant: String, item: String, ordinal: Long, at: String, text: String, status: String) {
    val done = now()
    record(world, "message.updated", message(assistant, world.id, run, "assistant", text, false, at))
    record(world, "turn-item.updated", assistantItem(item, world.id, run, assistant, text, ordinal, at, streaming = false))
    record(world, "run.updated", run(run, world, turn.toLong(), status, at, userMessage, done))
    world.activeRun = null
    world.updatedAt = done
    world.lastText = text
    world.reply = null
    shellChanged(world)
    startQueued(world)
  }

  private fun record(world: World, type: String, payload: JsonObject) {
    val sequence = ++sequence
    world.sequence = sequence
    when (type) {
      "run.created", "run.updated" -> world.runs.upsert(payload)
      "message.updated" -> world.messages.upsert(payload)
      "turn-item.updated" -> world.items.upsert(payload)
      "runtime-request.updated" -> world.requests.upsert(payload)
    }
    val event =
      obj(
        "kind" to str("event"),
        "sequence" to JsonPrimitive(sequence),
        "event" to obj("id" to str("ev-$sequence"), "threadId" to str(world.id), "occurredAt" to payload["updatedAt"].orNow(), "type" to str(type), "payload" to payload),
      )
    world.log += event
    send(world, listOf(event))
  }

  private fun send(world: World, values: List<JsonElement>) {
    threadStreams.removeAll { !it.second.open }
    for ((id, stream) in threadStreams) if (id == world.id) stream.emit(values)
  }

  private fun shellChanged(world: World) {
    val sequence = ++sequence
    shellLog += sequence to world.id
    val update = threadUpdated(world, sequence)
    shellStreams.removeAll { !it.open }
    for (stream in shellStreams) stream.emit(listOf(update))
  }

  fun renameProject(id: String, title: String) = synchronized(this) {
    val event = obj("kind" to str("project.updated"), "sequence" to JsonPrimitive(++sequence), "project" to project(id, title))
    for (stream in shellStreams) if (stream.open) stream.emit(event)
  }

  fun removeFromShell(id: String) = synchronized(this) {
    val event = threadRemoved(id, ++sequence)
    for (stream in shellStreams) if (stream.open) stream.emit(event)
  }

  fun archiveDetail(id: String) = synchronized(this) {
    val world = threads.getValue(id)
    world.archivedAt = now()
    record(world, "thread.archived", threadRecord(world))
  }

  private fun World.olderThan(before: String?): Boolean =
    before != null && place.settledOverride == "settled" && place.settledAt?.let { Instant.parse(it) < Instant.parse(before) } == true

  private fun shellSnapshot(): JsonObject {
    val before = olderBefore
    val snapshot = obj(
      "schemaVersion" to JsonPrimitive(2),
      "snapshotSequence" to JsonPrimitive(sequence),
      "threads" to JsonArray(threads.values.filter { it.archivedAt == null && !it.olderThan(before) }.map(::shellThread)),
      "archivedThreads" to JsonArray(emptyList()),
      "projects" to JsonArray(listOf(project("project-app", "Android app"), project("project-site", "Marketing site"))),
    )
    if (before == null) return snapshot
    val counts = threads.values.filter { it.archivedAt == null && it.olderThan(before) }.groupingBy { it.projectId }.eachCount()
    val entries = counts.map { (id, count) -> obj("projectId" to str(id), "count" to JsonPrimitive(count)) }
    val older = obj("before" to str(before), "asOfSequence" to JsonPrimitive(sequence), "counts" to JsonArray(entries))
    return JsonObject(snapshot + ("olderSettled" to older))
  }

  private fun threadUpdated(world: World, at: Long): JsonObject =
    obj("kind" to str("thread.updated"), "sequence" to JsonPrimitive(at), "location" to str(if (world.archivedAt == null) "active" else "archive"), "thread" to shellThread(world))

  private fun threadRemoved(id: String, at: Long): JsonObject =
    obj("kind" to str("thread.removed"), "sequence" to JsonPrimitive(at), "location" to str("active"), "threadId" to str(id))

  private fun archivedSnapshot(): JsonObject =
    synchronized(this) {
      obj(
        "schemaVersion" to JsonPrimitive(2),
        "snapshotSequence" to JsonPrimitive(sequence),
        "projects" to JsonArray(listOf(project("project-app", "Android app"), project("project-site", "Marketing site"))),
        "threads" to JsonArray(threads.values.filter { it.archivedAt != null }.map(::shellThread)),
      )
    }

  private fun forceStop(threadId: String?): Reply =
    synchronized(this) {
      val world = threads[threadId] ?: return Reply.Fail(obj("_tag" to str("OrchestrationV2ForceStopThreadError"), "threadId" to str(threadId.orEmpty())))
      interrupt(world)
      Reply.Success(obj("outcome" to str("killed"), "sharedWithThreadIds" to EMPTY))
    }

  private fun lineage(world: World): JsonObject =
    obj("parentThreadId" to (world.parent?.let(::str) ?: JsonNull), "relationshipToParent" to if (world.parent == null) JsonNull else str(if (world.sideChat) "fork" else "subagent"), "rootThreadId" to str(world.parent ?: world.id), "sideChat" to JsonPrimitive(world.sideChat))

  private fun blocks(request: JsonObject): Boolean = (request["responseCapability"] as JsonObject).string("type") != "message"

  private fun cancelRequests(world: World, at: String) {
    for (request in world.requests.filter { it.string("status") == "pending" }) record(world, "runtime-request.updated", JsonObject(request + mapOf("status" to str("cancelled"), "resolvedAt" to str(at))))
  }

  private fun pendingRequest(world: World): JsonElement {
    val pending = world.requests.filter { it.string("status") == "pending" }
    val request = pending.lastOrNull { it.string("kind") != "user_input" } ?: pending.lastOrNull() ?: return JsonNull
    return obj("id" to request.getValue("id"), "kind" to request.getValue("kind"), "createdAt" to request.getValue("createdAt"), "blocking" to JsonPrimitive(blocks(request)))
  }

  private fun shellThread(world: World): JsonObject {
    val latest = world.runs.lastOrNull { it.string("id") !in world.unlisted }
    val asks = pendingRequest(world)
    val queued = world.activeRun == null && latest?.string("status") == "queued"
    val preparing = latest?.takeIf { it.string("status") == "preparing" }?.string("id")
    val running = world.activeRun != null || preparing != null
    return obj(
      "createdBy" to str(if (world.parent == null) "user" else "agent"), "creationSource" to str(if (world.byProvider) "provider" else if (world.parent != null) "mcp" else "mobile"), "id" to str(world.id), "projectId" to str(world.projectId), "title" to str(world.title),
      "providerInstanceId" to world.selection.getValue("instanceId"), "modelSelection" to world.selection,
      "runtimeMode" to str(world.runtimeMode), "interactionMode" to str("default"), "branch" to str("main"), "worktreePath" to (world.worktree?.let(::str) ?: JsonNull),
      "lineage" to lineage(world),
      "forkedFrom" to JsonNull, "activeProviderThreadId" to (providerThreadId?.let(::str) ?: JsonNull),
      "latestRunId" to (latest?.get("id") ?: JsonNull),
      "latestRunRequestedAt" to str(world.updatedAt), "latestRunStartedAt" to str(world.updatedAt),
      "latestRunCompletedAt" to if (running || queued) JsonNull else str(world.updatedAt),
      "latestRunStopRequested" to JsonPrimitive(false), "latestRunBackgroundWake" to JsonPrimitive(false), "latestRunQuiet" to JsonPrimitive(false),
      "activeRunId" to ((world.activeRun ?: preparing)?.let(::str) ?: JsonNull),
      "activityRunStartedAt" to if (running) str(world.updatedAt) else JsonNull,
      "activityRunStatus" to if (running) str(if (asks == JsonNull) "running" else "waiting") else JsonNull,
      "blockedOnThreadWait" to JsonPrimitive(false),
      "status" to str(if (preparing != null) "preparing" else if (running) (if (asks == JsonNull) "running" else "waiting") else if (queued) "queued" else if (latest?.string("status") == "failed") "failed" else "idle"),
      "lastError" to JsonNull, "lastErrorClass" to JsonNull, "lastErrorCode" to JsonNull, "usageLimitResetAt" to JsonNull,
      "pendingRuntimeRequest" to asks, "pendingGuestMessageCount" to JsonPrimitive(world.guestMessages),
      "latestVisibleMessage" to obj("role" to str("assistant"), "text" to str(world.lastText.take(160))),
      "latestUserMessageAt" to str(world.askedAt), "latestUserAuthoredMessageAt" to str(world.askedAt),
      "hasActionableProposedPlan" to JsonPrimitive(false), "pendingBackgroundTasks" to JsonArray(world.background), "providerInstanceHistory" to JsonArray(emptyList()),
      "goal" to JsonNull, "itemCount" to JsonPrimitive(world.items.size), "visibleItemCount" to JsonPrimitive(world.items.size),
      "createdAt" to str(BASE_TIME), "updatedAt" to str(maxOf(world.updatedAt, world.touchedAt ?: world.updatedAt)), "archivedAt" to orNull(world.archivedAt),
      "settledOverride" to orNull(world.place.settledOverride), "settledAt" to orNull(world.place.settledAt), "unsettledAt" to orNull(world.place.unsettledAt),
      "snoozedUntil" to orNull(world.place.snoozedUntil), "snoozedAt" to orNull(world.place.snoozedAt), "limitRecovery" to JsonNull, "pinnedAt" to orNull(world.place.pinnedAt),
      "autoSettleDisabledAt" to JsonNull, "pinOrderKey" to orNull(world.place.pinOrderKey), "activeOrderKey" to orNull(world.place.activeOrderKey), "lastVisitedAt" to (world.lastVisitedAt?.let(::str) ?: JsonNull),
      "opens" to JsonNull, "titleRegeneration" to JsonNull, "lastTitleRegeneration" to JsonNull, "deletedAt" to JsonNull,
    )
  }

  private fun projection(world: World): JsonObject {
    val items = world.items.filter { it.string("requestId") !in withheldCards }
    val visible = items.mapIndexed { index, item ->
      obj("position" to JsonPrimitive(index), "visibility" to str("local"), "sourceThreadId" to str(world.id), "sourceItemId" to item.getValue("id"), "item" to item)
    }
    return obj(
      "thread" to threadRecord(world), "runs" to JsonArray(world.runs.toList()), "attempts" to EMPTY, "nodes" to EMPTY, "subagents" to EMPTY,
      "providerSessions" to EMPTY, "providerThreads" to EMPTY, "providerTurns" to EMPTY, "runtimeRequests" to JsonArray(world.requests.toList()),
      "messages" to JsonArray(world.messages.toList()), "plans" to EMPTY, "turnItems" to JsonArray(items),
      "checkpointScopes" to EMPTY, "checkpoints" to EMPTY, "contextHandoffs" to EMPTY, "contextTransfers" to EMPTY,
      "visibleTurnItems" to JsonArray(visible), "updatedAt" to str(world.updatedAt),
    )
  }

  private fun threadRecord(world: World): JsonObject =
    obj(
      "id" to str(world.id), "projectId" to str(world.projectId), "title" to str(world.title), "providerInstanceId" to world.selection.getValue("instanceId"),
      "modelSelection" to world.selection, "runtimeMode" to str(world.runtimeMode), "interactionMode" to str("default"),
      "branch" to str("main"), "worktreePath" to (world.worktree?.let(::str) ?: JsonNull), "activeProviderThreadId" to (providerThreadId?.let(::str) ?: JsonNull),
      "lineage" to lineage(world),
      "createdAt" to str(BASE_TIME), "updatedAt" to str(world.updatedAt), "archivedAt" to orNull(world.archivedAt), "settledAt" to orNull(world.place.settledAt), "settledOverride" to orNull(world.place.settledOverride),
      "lastVisitedAt" to (world.lastVisitedAt?.let(::str) ?: JsonNull), "deletedAt" to JsonNull,
      "guestShare" to (world.guestLinkUntil?.let { obj("id" to str("share-1"), "host" to str("guest.t3.local"), "createdAt" to str(BASE_TIME), "expiresAt" to str(it), "guestName" to JsonNull, "messages" to EMPTY) } ?: JsonNull),
    )

  private fun snapshot(world: World): JsonObject =
    obj(
      "kind" to str("snapshot"), "snapshotSequence" to JsonPrimitive(world.sequence), "projection" to projection(world),
      "historyCursor" to JsonNull, "hasMoreHistory" to JsonPrimitive(false), "latestLocalTurnOrdinal" to JsonPrimitive(world.items.size.toLong()),
    )

  private fun now(): String = time(LIVE_OFFSET_MS + ++clock * 1_000)

  companion object {
    const val ENVIRONMENT = "fake-env"
    const val LABEL = "Fake host"
    const val ORIGIN = "http://fake.t3.local"
    const val CODE = "fake-pairing-code"
    const val PAIRING_LINK = "$ORIGIN/pair#token=$CODE"
    const val LONG_ROWS = 3_000

    /** Threads whose last reply came after the last visit. */
    val UNREAD = setOf("thread-2", "thread-5")
    val TITLES = listOf("Long thread: sync audit", "Fix scroll jump", "Retry failed sends", "Keep drafts", "Approval card layout", "Cold start profile")

    private const val CONFIG = "server.getConfig"
    private const val CONFIG_STREAM = "subscribeServerConfig"
    const val LAUNCH = "orchestration.launchThread"
    private const val SHELL = "orchestration.subscribeShell"
    private const val THREAD = "orchestration.subscribeThread"
    private const val ARCHIVED = "orchestration.getArchivedShellSnapshot"
    private const val FORCE_STOP = "orchestration.forceStopThread"
    private const val TOKEN_CHARS = 11
    private const val TOKEN_DELAY_MS = 30L
    private const val BASE_MS = 1_765_780_000_000L
    private const val LIVE_OFFSET_MS = 40L * 24 * 3_600_000
    private val BASE_TIME: String = time(0)
    private val EMPTY = JsonArray(emptyList())

    private const val REPLY =
      "Here is what changed. The list now keeps its scroll anchor while new rows arrive, the composer holds its draft across a restart, " +
        "and the stop button only appears once the run has started. I checked the three screens again on a narrow and a wide window. You asked: "

    private val PROMPTS =
      listOf(
        "Why does the list jump when a reply streams in?",
        "Add a retry button to the failed send row.",
        "Make the composer keep its text after a restart.",
        "Check the approval card on a narrow screen.",
        "Profile the cold start and tell me what dominates.",
      )

    private val ANSWERS =
      listOf(
        "The scroll handler wrote the index before layout, so the second write landed on a stale offset. I moved the write after measure and the list stays put.",
        "Done. The row now offers **Retry** and **Discard**, and a retry goes out under the same command id, so the host never applies it twice.",
        "The draft is now written to the local database a moment after you stop typing, and it comes back when the thread opens again.",
        "On a 360 dp window the choices wrap onto two lines. I kept the primary choice first and the card no longer clips its last line.",
        "Most of the cold start is reading the stored list. Decoding is about a fifth. Nothing on the network runs before the first frame.",
      )

    private fun time(offsetMs: Long): String = Instant.ofEpochMilli(BASE_MS + offsetMs).toString()

    private val RUN_COMMANDS = setOf("message.dispatch", "run.interrupt", "queued-run.start", "queued-run.reorder", "queued-run.cancel", "queued-run.edit", "queued-message.promote-to-steer")

    private val PLACES = setOf("thread.settle", "thread.unsettle", "thread.snooze", "thread.unsnooze", "thread.pin", "thread.unpin", "thread.active.reorder", "thread.mark-unread")

    /** Commands and monitors are as often a dev server as a wait, so they hold a thread only when the agent awaits them. */
    private fun holdsCompletion(task: JsonObject): Boolean = (task["awaited"] as? JsonPrimitive)?.booleanOrNull == true || task.string("kind") !in setOf("command", "monitor")

    private fun str(value: String) = JsonPrimitive(value)

    private fun orNull(value: String?): JsonElement = value?.let(::JsonPrimitive) ?: JsonNull

    private fun provider(instanceId: String, driver: String, name: String, enabled: Boolean, models: List<JsonObject>) =
      obj(
        "instanceId" to str(instanceId), "driver" to str(driver), "displayName" to str(name), "enabled" to JsonPrimitive(enabled), "installed" to JsonPrimitive(true),
        "status" to str(if (enabled) "ready" else "disabled"), "models" to JsonArray(models), "supportedRuntimeModes" to JsonArray(listOf(str("full-access"), str("approval-required"))),
      )

    private fun model(slug: String, name: String, isDefault: Boolean) =
      obj("slug" to str(slug), "name" to str(name), "isCustom" to JsonPrimitive(false), "isDefault" to JsonPrimitive(isDefault))

    private fun obj(vararg fields: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*fields))

    private fun JsonElement?.orNow(): JsonElement = this ?: str(BASE_TIME)

    private fun JsonObject.sequenceOf(): Long = (this["sequence"] as JsonPrimitive).longOrNull ?: 0L

    private fun ArrayList<JsonObject>.upsert(record: JsonObject) {
      val at = indexOfFirst { it["id"] == record["id"] }
      if (at >= 0) set(at, record) else add(record)
    }

    private fun project(id: String, title: String) =
      obj(
        "id" to str(id), "title" to str(title), "workspaceRoot" to str("/work/$id"), "defaultModelSelection" to JsonNull,
        "scripts" to EMPTY, "createdAt" to str(BASE_TIME), "updatedAt" to str(BASE_TIME),
      )

    private fun run(id: String, world: World, ordinal: Long, status: String, at: String, userMessage: String, completedAt: String?) =
      obj(
        "id" to str(id), "threadId" to str(world.id), "ordinal" to JsonPrimitive(ordinal), "status" to str(status), "userMessageId" to str(userMessage),
        "providerInstanceId" to world.selection.getValue("instanceId"), "modelSelection" to world.selection,
        "requestedAt" to str(at), "startedAt" to str(at), "completedAt" to (completedAt?.let(::str) ?: JsonNull),
      )

    private fun message(id: String, thread: String, run: String, role: String, text: String, streaming: Boolean, at: String, attachments: JsonArray = EMPTY) =
      obj(
        "createdBy" to str(if (role == "user") "user" else "agent"), "creationSource" to str(if (role == "user") "mobile" else "provider"),
        "id" to str(id), "threadId" to str(thread), "runId" to str(run), "nodeId" to JsonNull, "role" to str(role), "text" to str(text),
        "attachments" to attachments, "streaming" to JsonPrimitive(streaming), "createdAt" to str(at), "updatedAt" to str(at),
      )

    private fun request(id: String, status: String, at: String, kind: String = "command", feedback: Boolean = false, blocks: Boolean = true) =
      obj(
        "id" to str(id), "nodeId" to JsonNull, "providerTurnId" to JsonNull, "nativeRequestRef" to JsonNull, "kind" to str(kind), "status" to str(status),
        "responseCapability" to if (blocks) liveCapability(feedback) else obj("type" to str("message")), "createdAt" to str(at),
        "resolvedAt" to if (status == "pending") JsonNull else str(at), "updatedAt" to str(at),
      )

    private fun approvalItem(id: String, thread: String, run: String, request: String, prompt: String, ordinal: Long, at: String) =
      obj(
        "id" to str(id), "threadId" to str(thread), "runId" to str(run), "nodeId" to JsonNull, "providerThreadId" to JsonNull, "providerTurnId" to JsonNull,
        "nativeItemRef" to JsonNull, "parentItemId" to JsonNull, "ordinal" to JsonPrimitive(ordinal), "status" to str("waiting"), "title" to JsonNull,
        "startedAt" to str(at), "completedAt" to JsonNull, "updatedAt" to str(at), "type" to str("approval_request"), "requestId" to str(request),
        "requestKind" to str("command"), "prompt" to str(prompt),
        "options" to JsonArray(listOf(obj("decision" to str("accept"), "label" to str("Allow")), obj("decision" to str("decline"), "label" to str("Decline")))),
      )

    private fun liveCapability(feedback: Boolean) =
      if (feedback) obj("type" to str("live"), "providerSessionId" to str("fake-session"), "supportsFeedback" to JsonPrimitive(true))
      else obj("type" to str("live"), "providerSessionId" to str("fake-session"))

    private fun questionItem(id: String, thread: String, run: String, request: String, prompt: String, ordinal: Long, at: String) =
      obj(
        "id" to str(id), "threadId" to str(thread), "runId" to str(run), "nodeId" to JsonNull, "providerThreadId" to JsonNull, "providerTurnId" to JsonNull,
        "nativeItemRef" to JsonNull, "parentItemId" to JsonNull, "ordinal" to JsonPrimitive(ordinal), "status" to str("waiting"), "title" to JsonNull,
        "startedAt" to str(at), "completedAt" to JsonNull, "updatedAt" to str(at), "type" to str("user_input_request"), "requestId" to str(request),
        "questions" to
          JsonArray(
            listOf(
              obj(
                "id" to str("targets"), "header" to str(prompt), "question" to str("Which targets?"), "multiSelect" to JsonPrimitive(true), "allowCustomAnswer" to JsonPrimitive(false),
                "options" to JsonArray(listOf(obj("label" to str("api"), "description" to JsonNull), obj("label" to str("web"), "description" to JsonNull))),
              ),
              obj(
                "id" to str("branch"), "header" to JsonNull, "question" to str("Which branch?"),
                "options" to JsonArray(listOf(obj("label" to str("main"), "description" to JsonNull), obj("label" to str("develop"), "description" to JsonNull))),
              ),
            )
          ),
      )

    private fun userItem(id: String, thread: String, run: String, message: String, text: String, ordinal: Long, at: String, attachments: JsonArray = EMPTY, intent: String = "turn_start") =
      obj(
        "id" to str(id), "threadId" to str(thread), "runId" to str(run), "nodeId" to JsonNull, "providerThreadId" to str("pth-$thread"),
        "providerTurnId" to str("pturn-$run"), "nativeItemRef" to JsonNull, "parentItemId" to JsonNull, "ordinal" to JsonPrimitive(ordinal),
        "status" to str("completed"), "title" to JsonNull, "startedAt" to str(at), "completedAt" to str(at), "updatedAt" to str(at),
        "createdBy" to str("user"), "creationSource" to str("mobile"), "type" to str("user_message"), "messageId" to str(message),
        "text" to str(text), "attachments" to attachments, "inputIntent" to str(intent),
      )

    private fun interruptItem(id: String, thread: String, run: String, ordinal: Long, at: String) =
      obj(
        "id" to str(id), "threadId" to str(thread), "runId" to str(run), "nodeId" to JsonNull, "providerThreadId" to JsonNull, "providerTurnId" to JsonNull,
        "nativeItemRef" to JsonNull, "parentItemId" to JsonNull, "ordinal" to JsonPrimitive(ordinal), "status" to str("completed"), "title" to JsonNull,
        "startedAt" to str(at), "completedAt" to str(at), "updatedAt" to str(at), "type" to str("run_interrupt_request"), "message" to str("Stopped by user"),
      )

    private fun setupErrorItem(id: String, thread: String, run: String, message: String, status: String, ordinal: Long, at: String) =
      obj(
        "id" to str(id), "threadId" to str(thread), "runId" to str(run), "nodeId" to JsonNull, "providerThreadId" to JsonNull, "providerTurnId" to JsonNull,
        "nativeItemRef" to JsonNull, "parentItemId" to JsonNull, "ordinal" to JsonPrimitive(ordinal), "status" to str(status), "title" to JsonNull,
        "startedAt" to str(at), "completedAt" to str(at), "updatedAt" to str(at), "type" to str("error"),
        "failure" to obj("class" to str("unknown"), "message" to str(message), "code" to str("workspace_preparation_failed")),
      )

    private fun assistantItem(id: String, thread: String, run: String, message: String, text: String, ordinal: Long, at: String, streaming: Boolean) =
      obj(
        "id" to str(id), "threadId" to str(thread), "runId" to str(run), "nodeId" to JsonNull, "providerThreadId" to str("pth-$thread"),
        "providerTurnId" to str("pturn-$run"), "nativeItemRef" to JsonNull, "parentItemId" to JsonNull, "ordinal" to JsonPrimitive(ordinal),
        "status" to str(if (streaming) "running" else "completed"), "title" to JsonNull, "startedAt" to str(at),
        "completedAt" to if (streaming) JsonNull else str(at), "updatedAt" to str(at), "type" to str("assistant_message"),
        "messageId" to str(message), "text" to str(text), "streaming" to JsonPrimitive(streaming), "phase" to str("final_answer"),
      )
  }
}
