package dev.deepu.fast.core.admin

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.McpSignIn
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private val authorizationAddress = Regex("""(https?)://([A-Za-z0-9.-]+|\[::1])(?::([0-9]{1,5}))?(?:[/?#].*)?""")
private val hostLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

fun validAuthorizationUrl(value: String): Boolean {
  if (value.length !in 1..16384 || value.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return false
  val match = authorizationAddress.matchEntire(value) ?: return false
  val (scheme, host, port) = match.destructured
  if (port.isNotEmpty() && port.toInt() !in 1..65535) return false
  if (host == "[::1]" || host.equals("localhost", true)) return true
  val parts = host.split('.')
  if (host.length > 253 || parts.any { !hostLabel.matches(it) }) return false
  if (parts.last().all { it.isDigit() }) {
    if (parts.size != 4 || parts.any { it.toIntOrNull() !in 0..255 || it.length > 1 && it.startsWith('0') }) return false
    return scheme == "https" || parts.first() == "127"
  }
  return scheme == "https"
}

data class McpSignInState(
  val waiting: Boolean = false,
  val busy: Boolean = false,
  val signedInAt: String? = null,
  val problem: AdminProblem? = null,
  val browserFailed: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
fun T3Core.mcpSignInHost(ref: ThreadRef, item: ItemId, target: McpSignIn): Flow<AdminHost?> =
  adminHost(ref.environmentId).flatMapLatest { host ->
    if (host == null || !host.canRead || target.threadId != ref.threadId) flowOf(null)
    else host.liveThread(ref.threadId).map { state ->
      host.takeIf { (state?.items?.get(item.value) as? TurnItem.SystemNotice)?.mcpSignIn == target }
    }
  }.distinctUntilChanged()

class McpSignInController(
  private val scope: CoroutineScope,
  val target: McpSignIn,
  private val liveHost: () -> AdminHost?,
) {
  private val model = MutableStateFlow(McpSignInState())
  val state = model.asStateFlow()
  private var page: String? = null
  private var owner: Owner? = null
  private var job: Job? = null
  private var closed = false

  private fun confirmedHost() = liveHost()?.takeIf { host ->
    (owner == null || owner == host.owner) && host.canManage && host.canRead && host.connection != null &&
      !target.providerThreadId.isNullOrBlank() && target.threadId.value.isNotBlank() &&
      target.server.isNotBlank() && target.server.length <= 256
  }

  val canWrite get() = confirmedHost() != null

  fun pending(): Pair<Owner, String>? {
    val saved = owner ?: return null
    val url = page ?: return null
    return saved to url
  }

  fun restore(saved: Owner, url: String, unconfirmed: Boolean = false) {
    require(!closed && page == null && validAuthorizationUrl(url))
    owner = saved
    page = url
    model.value = McpSignInState(waiting = true, problem = AdminProblem.Unconfirmed.takeIf { unconfirmed })
  }

  fun start(openBrowser: (String) -> Boolean) = submit(null, openBrowser)

  fun complete(callbackUrl: String) {
    if (page == null) return
    submit(callbackUrl.trim(), null)
  }

  fun cancel() {
    closed = true
    job?.cancel()
    job = null
    page = null
    model.value = McpSignInState()
  }

  private fun submit(callback: String?, openBrowser: ((String) -> Boolean)?) {
    val current = model.value
    if (closed || current.busy || current.signedInAt != null || current.problem == AdminProblem.Unconfirmed || !scope.isActive) return
    if (!canWrite) {
      model.value = current.copy(problem = AdminProblem.Denied)
      return
    }
    if (callback != null && !validAuthorizationUrl(callback)) {
      model.value = current.copy(problem = AdminProblem.Invalid)
      return
    }
    model.value = current.copy(busy = true, problem = null, browserFailed = false)
    job = scope.launch {
      try {
        val host = confirmedHost() ?: throw AdminFailure(AdminProblem.Denied)
        if (callback != null || page == null) {
          val payload = buildMap {
            put("threadId", quote(target.threadId.value))
            put("providerThreadId", quote(requireNotNull(target.providerThreadId)))
            put("server", quote(target.server))
            if (callback != null) put("callbackUrl", quote(callback))
          }.json()
          val method = if (callback == null) "provider.mcpSignIn.start" else "provider.mcpSignIn.complete"
          val response = checkNotNull(host.connection).call(method, payload).fields("authorizationUrl", "signedInAt")
          ensureActive()
          val url = if (callback == null) JsonReader(response.getValue("authorizationUrl")).readStringOrNull() else null
          if (url == null) {
            val at = response.required("signedInAt")
            require(JsonReader(response.getValue("signedInAt")).readTimestamp().isPresent)
            page = null
            model.value = McpSignInState(signedInAt = at)
            return@launch
          }
          if (!validAuthorizationUrl(url)) throw AdminFailure(AdminProblem.Invalid)
          owner = host.owner
          page = url
        }
        val opened = checkNotNull(openBrowser)(checkNotNull(page))
        ensureActive()
        model.value = McpSignInState(waiting = true, browserFailed = !opened)
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (failure: Exception) {
        ensureActive()
        model.value = McpSignInState(waiting = page != null, problem = (failure as? AdminFailure)?.problem ?: AdminProblem.Failed)
      }
    }
  }
}
