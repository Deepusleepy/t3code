package dev.deepu.fast.app.sidechat

import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.core.*
import dev.deepu.fast.core.present.ChildKind
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.sidechat.*
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

internal enum class ThreadTool { Group, Handoff, Share, Git, Fork, Side, Secret }

@Composable
internal fun ConversationBar(
  core: T3Core,
  ref: ThreadRef,
  model: ThreadModel,
  live: LiveConversation,
  tool: ThreadTool?,
  choose: (ThreadTool?) -> Unit,
  open: (ThreadRef) -> Unit,
  start: (ThreadRef, String) -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val rows = core.shell(ref.environmentId)?.collectAsState()?.value?.state?.threads
  val parent = model.header.family.parent?.takeIf { it.kind == ChildKind.SideChat }?.ref ?: ref
  val conversation = remember(rows, parent, ref) {
    var state = Conversation(parent)
    rows?.forEach { if (it.lineage.parent == parent.threadId) state = state.update(ref.environmentId, it) }
    state.copy(open = ref.threadId.takeIf { parent != ref })
  }
  var pending by remember(live) { mutableStateOf<ThreadFork?>(null) }
  fun failed() = Toast.makeText(context, "Couldn’t confirm the change", Toast.LENGTH_SHORT).show()
  fun fork(point: ForkPoint, question: String? = null) {
    if (pending != null) return
    val target = ThreadId(UUID.randomUUID().toString())
    val request = ThreadFork(UUID.randomUUID().toString(), ref, target, point, sideChat = question != null)
    pending = request
    choose(null)
    scope.launch {
      val ok = live.send(request.command())
      pending = null
      if (!ok) failed() else {
        val destination = ThreadRef(ref.environmentId, target)
        if (question != null) start(destination, question) else open(destination)
      }
    }
  }
  SideChatsRow(conversation.copy(pending = pending), { choose(ThreadTool.Side) }, { id ->
    val next = if (id == null) parent else ThreadRef(ref.environmentId, id)
    if (next != ref) open(next)
  })
  if (tool == ThreadTool.Side) SideChatSheet({ choose(null) }) { fork(ForkPoint.Latest, it) }
  if (tool == ThreadTool.Fork) ForkThreadSheet(ForkPoint.Latest, model.header.title, { choose(null) }) { fork(it) }
  val secret = remember(live, model.revision) { live.pendingSecret() }
  if (secret != null) {
    FastButton(secret.label, ButtonTone.Secondary, { choose(ThreadTool.Secret) })
    if (tool == ThreadTool.Secret) {
      val transport = remember(live, secret) {
        SecretTransport { method, payload ->
          check(live.pendingSecret() == secret)
          val call = ConversationCall(method, payload.concatToString())
          scope.launch { if (!live.send(call)) failed() }
        }
      }
      SecretRequestSheet(ref.environmentId, secret, transport) { choose(null) }
    }
  }
  val raw = rows?.get(ref.threadId.value)?.limitRecovery
  val limit = remember(raw, ref) {
    raw?.let { runCatching {
      val json = JSONObject(it)
      RateLimit(ref.threadId, RunId(json.getString("runId")), json.getString("resetAt"), json.optBoolean("autoResume"))
    }.getOrNull() }
  }
  if (limit != null) {
    val now by produceState(System.currentTimeMillis(), limit) {
      delay((limit.resetMs - System.currentTimeMillis()).coerceAtLeast(0))
      value = System.currentTimeMillis()
    }
    RateLimitBanner(limit, now, { change ->
      scope.launch { if (!live.send(change.toggle(UUID.randomUUID().toString()))) failed() }
    })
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
