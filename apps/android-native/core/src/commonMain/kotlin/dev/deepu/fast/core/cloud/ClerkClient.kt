package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.auth.unpadded
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface SignIn
data class CloudAccount(val userId: String, val sessionId: String) : SignIn
data class Challenge(val status: String, val strategies: Set<String>) : SignIn

data class PendingSignIn(val email: String, val challenge: Challenge, val prepared: Boolean, val timestamp: Long) {
  fun live(now: Long) = timestamp >= 0 && now - timestamp in 0 until 10 * 60_000L
}

internal class ClerkClient(
  private val http: CloudHttp,
  private val vault: SecretVault,
  private val nowMs: () -> Long,
  private val appVersion: String,
  private val packageName: String = "dev.deepu.fast",
) {
  private val lock = Mutex()
  private val ref = CredentialRef("connect.clerk")
  private val checkpoint = CredentialRef("connect.clerk.pending")
  @kotlin.concurrent.Volatile var pending: PendingSignIn? = null
    private set
  private var clientId: String? = null
  private var attempt: ClerkReply? = null
  private var cached: String? = null
  private var expires = 0L
  private var hydrated = false
  @kotlin.concurrent.Volatile var account: CloudAccount? = null
    private set

  suspend fun restore() = lock.withLock {
    if (hydrated) {
      if (pending?.live(nowMs()) == false) clear()
      return@withLock account
    }
    if (vault.read(ref) == null) {
      vault.delete(checkpoint)
      return@withLock null
    }
    val saved = vault.read(checkpoint)?.let { raw ->
      runCatching { JsonWriter.decodeStringMap(raw) }.getOrNull()
    }
    clientId = saved?.get("clientId")?.takeIf { it.isNotBlank() }
    if (hydrate()) {
      if (account != null) vault.delete(checkpoint)
      else if (saved == null || !resume(saved)) clear()
    }
    account
  }

  private fun resume(saved: Map<String, String>): Boolean = try {
    require(saved.getValue("clientId").required() == clientId)
    val restored = ClerkReply().apply {
      id = saved.getValue("signInId").required().also { segment(it) }
      status = saved.getValue("stage")
      restoreFactors(saved.getValue("strategies").split(','), saved["emailAddressId"])
    }
    val factors = restored.factors()
    require(factors.isNotEmpty() && ("email_code" !in factors || !factors["email_code"].isNullOrBlank()))
    val form = PendingSignIn(saved.getValue("email").required(), Challenge(restored.status.required(), factors.keys.toSet()),
      saved.getValue("prepared").toBooleanStrict(), saved.getValue("timestamp").toLong())
    require(form.live(nowMs()) && (!form.prepared || "email_code" in factors))
    pending = form
    attempt = restored
    true
  } catch (_: Exception) {
    false
  }

  private suspend fun forget() {
    pending = null
    attempt = null
    vault.delete(checkpoint)
  }

  private suspend fun currentAttempt(): ClerkReply {
    if (pending?.live(nowMs()) == false) forget()
    return attempt ?: throw CloudFailure(400, "sign_in_expired")
  }

  private suspend fun clear() = withContext(NonCancellable) {
    account = null
    cached = null
    expires = 0L
    forget()
    clientId = null
    hydrated = false
    vault.delete(ref)
  }

  private suspend fun hydrate(expected: CloudAccount? = null): Boolean {
    val client = try {
      call("")
    } catch (failure: CloudFailure) {
      if (failure.status != 401 && failure.status != 403 &&
        !(failure.status == 400 && failure.code in setOf("client_not_found", "authorization_invalid"))) throw failure
      clear()
      return false
    }
    check(client.hasSessions) { "Missing Clerk session list" }
    val restored = if (expected == null) client.active() else client.active(expected.sessionId)
    if (expected != null && restored != expected) {
      clear()
      return false
    }
    check(restored == null || vault.read(ref) != null) { "Missing native Clerk authorization" }
    account = restored
    hydrated = true
    return true
  }

  suspend fun begin(email: String) = lock.withLock {
    if (!hydrated && !hydrate()) check(hydrate()) { "Unable to start a Clerk client" }
    account ?: run {
      forget()
      advance(call("/sign_ins", form("identifier" to email.trim())), email.trim())
    }
  }

  suspend fun prepareEmail() = lock.withLock {
    val current = currentAttempt()
    val id = current.factors()["email_code"].required()
    advance(call(current.path("prepare"), form("strategy" to "email_code", "email_address_id" to id)), prepared = true)
  }

  suspend fun verify(strategy: String, input: String) = lock.withLock {
    val current = currentAttempt()
    require(strategy in current.factors() && strategy in setOf("email_code", "password", "totp", "backup_code"))
    val field = if (strategy == "password") "password" else "code"
    advance(call(current.path("attempt"), form("strategy" to strategy, field to input)))
  }

  private suspend fun advance(reply: ClerkReply, email: String = pending?.email.orEmpty(), prepared: Boolean = false): SignIn {
    if (reply.status != "complete") {
      val factors = reply.factors()
      val challenge = Challenge(reply.status.required(), factors.keys.toSet())
      val form = PendingSignIn(email, challenge, prepared, nowMs())
      if (factors.isNotEmpty() && clientId != null && reply.id != null) {
        val fields = buildMap {
          put("clientId", clientId.required())
          put("signInId", reply.id.required())
          put("email", email)
          put("stage", challenge.status)
          put("strategies", factors.keys.joinToString(","))
          factors["email_code"]?.let { put("emailAddressId", it) }
          put("prepared", prepared.toString())
          put("timestamp", form.timestamp.toString())
        }
        vault.write(checkpoint, JsonWriter.encodeStringMap(fields))
      } else vault.delete(checkpoint)
      attempt = reply
      pending = form
      return challenge
    }
    forget()
    val sid = reply.sessionId.required()
    val active = (reply.client?.active(sid) ?: call("").active(sid))
    check(active != null && vault.read(ref) != null) { "Missing active Clerk session" }
    account = active
    return active
  }

  suspend fun invalidateJwt(token: String) = lock.withLock {
    if (cached == token) {
      cached = null
      expires = 0L
    }
  }

  suspend fun jwt(expected: CloudAccount, template: Boolean = true): String = token(expected, template).first

  suspend fun token(expected: CloudAccount, template: Boolean = true): Pair<String, Boolean> = lock.withLock {
    check(account == expected)
    if (template && expires > nowMs() + 5000) cached?.let { return it to true }
    val suffix = if (template) "/$RELAY_TEMPLATE" else ""
    val path = "/sessions/${segment(expected.sessionId)}/tokens$suffix"
    val jwt = try {
      call(path, "").jwt.required()
    } catch (failure: CloudFailure) {
      if (failure.status != 401 && failure.status != 404 || !hydrate(expected)) throw failure
      call(path, "").jwt.required()
    }
    val expiry = validateClaims(jwt, expected, template)
    check(expiry > nowMs())
    if (template) {
      cached = jwt
      expires = expiry
    }
    jwt to false
  }

  suspend fun detach(): HttpRequest? = lock.withLock {
    val session = account
    val token = vault.read(ref)
    val remove = if (session != null && token != null) request("/sessions/${segment(session.sessionId)}/remove", "", token) else null
    clear()
    remove
  }

  private fun request(path: String, body: String?, token: String?) = HttpRequest(
    if (body == null) "GET" else "POST", "$CLERK_ORIGIN/v1/client$path?_is_native=1",
    buildList {
      add("Clerk-API-Version" to "2026-11-18")
      add("X-Mobile" to "1")
      add("X-Package-Name" to packageName)
      add("X-App-Version" to appVersion)
      token?.let { add("Authorization" to it) }
      clientId?.let { add("X-Clerk-Client-Id" to it) }
    }, body, FORM,
  )

  private suspend fun call(path: String, body: String? = null): ClerkReply {
    val token = vault.read(ref)
    val response = http.execute(request(path, body, token))
    response.authorization?.takeIf { it.isNotBlank() && it != token }?.let {
      withContext(NonCancellable) { vault.write(ref, it) }
    }
    val reader = JsonReader(response.checked().body)
    val root = ClerkReply()
    var wrapped: ClerkReply? = null
    reader.fields {
      when (it) {
        "response" -> if (!readNull()) wrapped = ClerkReply().also { it.read(this, wrapped = true) }
        "client" -> if (!readNull()) root.client = ClerkReply().also { it.read(this) }
        else -> root.readField(this, it)
      }
    }
    reader.expectEnd()
    val reply = wrapped?.also { if (root.client != null) it.client = root.client } ?: root
    if (path.isEmpty()) clientId = reply.id else reply.client?.id?.let { clientId = it }
    return reply
  }
}

private class ClerkReply {
  var id: String? = null
  var client: ClerkReply? = null
  var status: String? = null
  var sessionId: String? = null
  var jwt: String? = null
  private var last: String? = null
  var hasSessions = false
    private set
  private val sessions = mutableListOf<CloudAccount>()
  private val first = mutableMapOf<String, String?>()
  private val second = mutableMapOf<String, String?>()

  fun active(sid: String? = last) = if (sid == null) sessions.firstOrNull() else sessions.firstOrNull { sid == it.sessionId }

  fun restoreFactors(strategies: List<String>, emailId: String?) {
    val target = when (status) {
      "needs_first_factor" -> first
      "needs_second_factor", "needs_client_trust" -> second
      else -> return
    }
    for (strategy in strategies) target[strategy.required()] = emailId.takeIf { strategy == "email_code" }
  }

  fun factors() = when (status) {
    "needs_first_factor" -> first
    "needs_second_factor", "needs_client_trust" -> second
    else -> emptyMap()
  }

  fun path(action: String): String {
    val phase = if (status == "needs_first_factor") "first" else "second"
    return "/sign_ins/${segment(id.required())}/${action}_${phase}_factor"
  }

  fun read(r: JsonReader, wrapped: Boolean = false): Unit = r.fields { field ->
    if (wrapped && field == "client") {
      if (!readNull()) client = ClerkReply().also { it.read(this) }
    } else readField(this, field)
  }

  fun readField(r: JsonReader, field: String): Unit = with(r) {
    when (field) {
      "id" -> id = readStringOrNull()
      "jwt" -> jwt = readString()
      "status" -> status = readString()
      "created_session_id" -> sessionId = readStringOrNull()
      "last_active_session_id" -> last = readStringOrNull()
      "supported_first_factors", "supported_second_factors" -> {
        val target = if (field == "supported_first_factors") first else second
        if (!readNull()) elements {
          var strategy: String? = null
          var emailId: String? = null
          fields { key ->
            when (key) {
              "strategy" -> strategy = readString()
              "email_address_id" -> emailId = readStringOrNull()
              else -> skipValue()
            }
          }
          target[strategy.required()] = emailId
        }
      }
      "sessions" -> {
        hasSessions = true
        elements {
          var sid: String? = null
          var user: String? = null
          var active = false
          fields { key ->
            when (key) {
              "id" -> sid = readString()
              "status" -> active = readString() == "active"
              "user" -> if (!readNull()) fields { if (it == "id") user = readString() else skipValue() }
              else -> skipValue()
            }
          }
          if (active) sessions.add(CloudAccount(user.required(), sid.required()))
        }
      }
      else -> skipValue()
    }
  }
}

private fun validateClaims(jwt: String, account: CloudAccount, template: Boolean): Long {
  val parts = jwt.split('.')
  require(parts.size == 3 && parts.none { it.isBlank() })
  val reader = JsonReader(unpadded.decode(parts[1]).decodeToString())
  var issuer: String? = null
  var subject: String? = null
  var audience = false
  var session: String? = null
  var expires = 0L
  reader.fields {
    when (it) {
      "iss" -> issuer = readString()
      "sub" -> subject = readString()
      "sid" -> session = readString()
      "aud" -> if (isArray()) elements { if (readString() == "t3-code-relay") audience = true }
        else audience = readStringOrNull() == "t3-code-relay"
      "exp" -> expires = readLong()
      else -> skipValue()
    }
  }
  reader.expectEnd()
  require(issuer == CLERK_ORIGIN && subject == account.userId && expires in 1..Long.MAX_VALUE / 1000)
  require(if (template) audience else session == account.sessionId)
  return expires * 1000
}
