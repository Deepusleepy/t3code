package dev.deepu.fast.app.sidechat

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.*
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.ChildKind
import dev.deepu.fast.core.present.ThreadHeader
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadWorkspace
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.sidechat.*
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONObject

internal enum class ThreadTool { Group, Handoff, Share, Git, Fork, Side, Secret }

private fun ThreadSummary.isSideChatOf(parent: ThreadId) =
  lineage.kind == LineageKind.SideChat && lineage.parent == parent

internal fun Flow<RecordMap<ThreadSummary>?>.conversationState(parent: ThreadRef, ref: ThreadRef) =
  distinctUntilChanged { before, next ->
    if (before == null || next == null) return@distinctUntilChanged before === next
    if (before[ref.threadId.value]?.limitRecovery != next[ref.threadId.value]?.limitRecovery) return@distinctUntilChanged false
    var changed = false
    val incremental = next.forEachPutSince(before) { id ->
      if (before[id]?.isSideChatOf(parent.threadId) == true || next[id]?.isSideChatOf(parent.threadId) == true) changed = true
    }
    incremental && !changed
  }.map { rows ->
    var conversation = Conversation(parent, open = ref.threadId.takeIf { parent != ref })
    rows?.forEach {
      if (it.isSideChatOf(parent.threadId)) conversation = conversation.update(ref.environmentId, it)
    }
    conversation to rows?.get(ref.threadId.value)?.limitRecovery
  }.distinctUntilChanged().map { (conversation, raw) ->
    val limit = raw?.let {
      runCatching {
        val json = JSONObject(it)
        RateLimit(ref.threadId, RunId(json.getString("runId")), json.getString("resetAt"), json.optBoolean("autoResume"))
      }.getOrNull()
    }
    conversation to limit
  }.flowOn(Dispatchers.Default)

@Composable
@NonRestartableComposable
internal fun ConversationBar(
  core: T3Core,
  ref: ThreadRef,
  model: ThreadModel,
  live: LiveConversation?,
  onSide: (() -> Unit)?,
  tool: ThreadTool?,
  choose: (ThreadTool?) -> Unit,
  open: (ThreadRef) -> Unit,
  start: (ThreadRef, String) -> Unit,
) {
  dev.deepu.fast.app.ui.countComposition("ConversationBar")
  ConversationBarContent(
    core, ref, model.header.family.parent?.takeIf { it.kind == ChildKind.SideChat }?.ref ?: ref,
    model.header.title, model.pendingSecret, live, onSide, tool, choose, open, start,
  )
}

@Composable
private fun ConversationBarContent(
  core: T3Core,
  ref: ThreadRef,
  parent: ThreadRef,
  title: String,
  secret: SecretRequest?,
  live: LiveConversation?,
  onSide: (() -> Unit)?,
  tool: ThreadTool?,
  choose: (ThreadTool?) -> Unit,
  open: (ThreadRef) -> Unit,
  start: (ThreadRef, String) -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val shell = core.shell(ref.environmentId)
  val projection = key(shell, parent, ref) {
    remember {
      shell?.map { it.state?.threads }?.conversationState(parent, ref)
    }?.collectAsStateWithLifecycle(null)?.value
  }

  fun failed() = Toast.makeText(context, "Couldn’t confirm the change", Toast.LENGTH_SHORT).show()
  if (tool == ThreadTool.Side || tool == ThreadTool.Fork) {
    ForkSheet(ref, title, tool == ThreadTool.Side, live != null && (tool != ThreadTool.Side || onSide != null),
      { choose(null) }, { request -> live?.send(request.command()) == true }, open, start)
  }
  if (live == null) return
  if (secret != null) {
    FastButton(secret.label, ButtonTone.Secondary, { choose(ThreadTool.Secret) }, Modifier.padding(horizontal = Fast.space.gutter))
    if (tool == ThreadTool.Secret) {
      val transport = remember(live, secret) {
        SecretTransport { method, payload ->
          check(live.canAnswer(secret))
          val call = ConversationCall(method, payload.concatToString())
          check(live.send(call))
        }
      }
      SecretRequestSheet(ref.environmentId, secret, transport) { choose(null) }
    }
  }
  val limit = projection?.second
  if (limit != null) {
    val now by produceState(System.currentTimeMillis(), limit) {
      delay((limit.resetMs - System.currentTimeMillis()).coerceAtLeast(0))
      value = System.currentTimeMillis()
    }
    RateLimitBanner(limit, now, { change ->
      scope.launch { if (!live.send(change.toggle(UUID.randomUUID().toString()))) failed() }
    }, Modifier.padding(horizontal = Fast.space.gutter))
  }
}

internal fun ThreadHeader.canStartSideChat(connected: Boolean, supported: Boolean) =
  connected && supported && sideChatReady && family.parent == null &&
    (workspace == ThreadWorkspace.Checkout || workspace == ThreadWorkspace.Worktree)

@Composable
internal fun ForkSheet(
  ref: ThreadRef,
  title: String,
  side: Boolean,
  available: Boolean,
  dismiss: () -> Unit,
  send: suspend (ThreadFork) -> Boolean,
  open: (ThreadRef) -> Unit,
  start: (ThreadRef, String) -> Unit,
) {
  val scope = rememberCoroutineScope()
  var request by remember(ref, side) { mutableStateOf<ThreadFork?>(null) }
  var busy by remember { mutableStateOf(false) }
  val close = { if (!busy) dismiss() }
  fun fork(point: ForkPoint, question: String?) {
    if (busy || !available) return
    val pending = request ?: ThreadFork(UUID.randomUUID().toString(), ref, ThreadId(UUID.randomUUID().toString()), point, sideChat = side)
    request = pending
    busy = true
    scope.launch {
      val ok = send(pending)
      busy = false
      if (ok) {
        dismiss()
        val destination = ThreadRef(ref.environmentId, pending.target)
        if (question != null) start(destination, question) else open(destination)
      }
    }
  }
  val error = when {
    !available -> "Unavailable right now. Try again when the thread is ready."
    !busy && request != null -> "Couldn’t confirm the fork. Try again."
    else -> null
  }
  if (side) SideChatSheet(close, { fork(ForkPoint.Latest, it) }, busy, available, error)
  else ForkThreadSheet(ForkPoint.Latest, title, close, busy, available, error) { fork(it, null) }
}

@Composable
internal fun InitialMessage(question: String, consumed: () -> Unit, enqueue: suspend () -> OperationId?) {
  var retry by remember(question) { mutableStateOf(false) }
  LaunchedEffect(question, retry) {
    if (!retry) {
      if (enqueue() != null) consumed() else retry = true
    }
  }
  if (retry) {
    Txt(question, Fast.type.body, Fast.colors.foreground, maxLines = 3)
    FastButton("Couldn’t send. Retry", ButtonTone.Secondary, { retry = false })
  }
}

private val citationLink = Regex("""t3-citation://v1/[^)\s]+""")

@Composable
internal fun Citations(text: String, jump: (Citation) -> Unit) {
  val citations = remember(text) {
    citationLink.findAll(text).take(16).mapNotNull { match ->
      runCatching {
        val uri = Uri.parse(match.value)
        val (host, thread, message) = uri.pathSegments
        Citation(ThreadRef(EnvironmentId(host), ThreadId(thread)), MessageId(message),
          requireNotNull(uri.getQueryParameter("text")), requireNotNull(uri.getQueryParameter("start")).toInt(),
          requireNotNull(uri.getQueryParameter("end")).toInt(), uri.getQueryParameter("prefix").orEmpty(),
          uri.getQueryParameter("suffix").orEmpty(), uri.getQueryParameter("comment"))
      }.getOrNull()
    }.toList()
  }
  for (citation in citations) CitationPill(citation, jump)
}

@Composable
internal fun ConversationLinks(core: T3Core, ref: ThreadRef, header: ThreadHeader, onNew: (() -> Unit)?, open: (ThreadRef) -> Unit) {
  val parent = header.family.parent?.takeIf { it.kind == ChildKind.SideChat }?.ref ?: ref
  val shell = core.shell(ref.environmentId)
  val state = remember(shell, parent, ref) {
    shell?.map { it.state?.threads }?.conversationState(parent, ref)
  }?.collectAsStateWithLifecycle(null)?.value?.first
  if (onNew != null) dev.deepu.fast.app.details.DetailRow(dev.deepu.fast.app.theme.Glyphs.Message, "Side chat", onClick = onNew)
  if (parent != ref) dev.deepu.fast.app.details.DetailRow(dev.deepu.fast.app.theme.Glyphs.ArrowBackUp, "Main chat") { open(parent) }
  state?.chats?.forEach { chat ->
    if (chat.id != ref.threadId) dev.deepu.fast.app.details.DetailRow(dev.deepu.fast.app.theme.Glyphs.Message, chat.title.ifBlank { "Side chat" }) {
      open(ThreadRef(ref.environmentId, chat.id))
    }
  }
}
