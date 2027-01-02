package dev.deepu.fast.app.cloud

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.cloud.Challenge
import dev.deepu.fast.core.cloud.CloudAccount
import dev.deepu.fast.core.cloud.CloudAccountEngine
import dev.deepu.fast.core.cloud.CloudDial
import dev.deepu.fast.core.cloud.CloudEnvironment
import dev.deepu.fast.core.cloud.CloudFailure
import dev.deepu.fast.core.cloud.ConnectRoute
import dev.deepu.fast.core.cloud.HostRequest
import dev.deepu.fast.core.cloud.Membership
import dev.deepu.fast.core.cloud.Provenance
import dev.deepu.fast.core.cloud.SignIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal enum class Availability { Unknown, Online, Offline, Unavailable, Expired }

@Immutable
internal data class Machine(
  val id: EnvironmentId,
  val label: String,
  val link: CloudEnvironment?,
  val direct: Boolean,
  val availability: Availability = Availability.Unknown,
  val dial: CloudDial? = null,
)

@Immutable
internal data class Login(
  val email: String = "",
  val choices: List<Factor> = emptyList(),
  val factor: Factor? = null,
  val deliveries: Int = 0,
)

@Stable
internal class ConnectController(
  private val scope: CoroutineScope,
  private val engine: CloudAccountEngine,
  private val display: ConnectDisplayHttp,
  private val savedRoutes: () -> Collection<ConnectRoute>,
  private val disconnectRoutes: suspend () -> Unit,
  private val onRouteConnected: suspend (CloudDial.Connected) -> Unit,
  val nowMs: () -> Long = System::currentTimeMillis,
  private val reconcile: suspend () -> Unit = {},
) {
  var restored by mutableStateOf(false)
    private set
  var signedInAs by mutableStateOf<String?>(null)
    private set
  var login by mutableStateOf<Login?>(null)
    private set
  var machines by mutableStateOf<List<Machine>?>(null)
    private set
  var requests by mutableStateOf<List<HostRequest>?>(null)
    private set
  private var message by mutableStateOf<String?>(null)
  val error get() = if (limited) ConnectWords.rateLimit else message
  var working by mutableStateOf(false)
    private set
  private var dismissing by mutableStateOf(false)
  val busy get() = working || dismissing
  var cleanupFailed by mutableStateOf(false)
    private set
  var signingOut by mutableStateOf(false)
    private set
  var limited by mutableStateOf(false)
    private set
  private class Startup(val read: suspend () -> Map<String, Long>, val prune: suspend (Map<String, Long>) -> Unit) {
    var remaining: Set<EnvironmentId>? = null
    var pending = false
    var timer: Job? = null
    var nextAttempt = 0L
    var backoff = 0L
  }

  private var startup: Startup? = null
  private var clearSelections: suspend () -> Unit = {}
  var resumedChallenge by mutableStateOf(false)
    private set
  private var sessionEnd: DisposableHandle? = null
  private var expiry: Job? = null
  private var work: Job? = null
  private var statuses = emptyMap<EnvironmentId, Job>()
  private var limit: Job? = null
  private var uiActiveCount = 0
  private val uiActive get() = uiActiveCount > 0
  private var deferredStatusIds: List<EnvironmentId> = emptyList()
  private var requestsLoaded = false

  fun setUiActive(active: Boolean) {
    val was = uiActive
    uiActiveCount = (uiActiveCount + if (active) 1 else -1).coerceAtLeast(0)
    val now = uiActive
    if (now && !was) {
      if (restored && engine.account != null && !busy && !signingOut && !limited && !cleanupFailed) {
        if (deferredStatusIds.isNotEmpty()) {
          val pending = deferredStatusIds
          deferredStatusIds = emptyList()
          startStatuses(pending)
        }
        if (!requestsLoaded) run { loadRequests() }
      }
    } else if (!now && was) {
      val incomplete = statuses.filterValues { it.isActive }.keys.toList()
      if (incomplete.isNotEmpty()) deferredStatusIds = (deferredStatusIds + incomplete).distinct()
      statuses.values.forEach { it.cancel() }
      statuses = emptyMap()
    }
  }

  private fun run(block: suspend () -> Unit) {
    if (busy || signingOut || limited || cleanupFailed) return
    working = true
    message = null
    work = scope.launch {
      try {
        block()
      } catch (failure: CancellationException) {
        throw failure
      } catch (failure: Exception) {
        report(failure)
      } finally {
        working = false
        drainStartup()
      }
    }
  }

  private fun retryAfter(failure: Exception) {
    if (failure is CancellationException) return
    if (failure is CloudFailure && failure.status in 400..499 && failure.status !in listOf(408, 429)) {
      finishStartup()
    } else {
      startup?.pending = true
    }
  }

  private fun report(failure: Exception) {
    if (failure is CloudFailure && failure.code == "sign_in_expired") {
      expiry?.cancel()
      resumedChallenge = false
      login = Login(login?.email.orEmpty())
      message = "Sign-in expired. Request a new code."
    } else if (failure is CloudFailure && failure.status == 429) {
      limited = true
      limit?.cancel()
      limit = scope.launch {
        delay((failure.retryAfter?.toLongOrNull() ?: 60L).coerceIn(1, 86400) * 1000)
        limited = false
        drainStartup()
      }
    } else {
      message = ConnectWords.failure(failure)
    }
  }

  fun routesChanged() {
    val routes = savedRoutes().groupBy { it.id }
    val account = engine.account ?: return
    machines = machines?.map { machine ->
      val saved = routes[machine.id].orEmpty()
      val direct = saved.any { it.source == Provenance.Direct }
      val dial = machine.dial
      val attached = dial is CloudDial.Connected && machine.link != null && saved.any {
        it.source == Provenance.ManagedTunnel && it.membership == Membership(account.userId, machine.link.linkedAtMs) &&
          it.origin.value == dial.credential.origin
      }
      machine.copy(direct = direct, dial = if (dial is CloudDial.Connected && !attached) null else dial)
    }
  }

  val hasRoutes get() = savedRoutes().isNotEmpty()

  fun start(clear: suspend () -> Unit = {}, prune: suspend (Map<String, Long>) -> Unit = {}, read: suspend () -> Map<String, Long>) {
    clearSelections = clear
    finishStartup()
    startup = Startup(read, prune)
    retryStartup()
  }

  private fun finishStartup() {
    startup?.timer?.cancel()
    startup = null
  }

  fun retryStartup() {
    startup?.pending = true
    drainStartup()
  }

  private fun drainStartup() {
    val task = startup ?: return
    if (!task.pending || task.timer != null || busy || signingOut || limited || cleanupFailed) return
    val now = nowMs()
    if (task.nextAttempt > now) {
      task.timer = scope.launch {
        delay(task.nextAttempt - now)
        task.timer = null
        task.nextAttempt = 0
        drainStartup()
      }
      return
    }
    task.pending = false
    task.nextAttempt = now + task.backoff
    task.backoff = (task.backoff * 2).coerceIn(1_000L, 60_000L)
    if (!restored) restore() else if (engine.account != null) refresh() else finishStartup()
  }

  fun restore() {
    if (restored) return routesChanged()
    run {
      val account = try {
        withContext(Dispatchers.IO) { engine.restore() }
      } catch (failure: Exception) {
        retryAfter(failure)
        throw failure
      }
      if (account == null) {
        engine.pendingSignIn?.let { pending ->
          advance(pending.challenge, Login(pending.email), pending.prepared)
          resumedChallenge = true
        }
        finishStartup()
        restored = true
      } else {
        signedIn(account)
      }
    }
  }

  fun editEmail() {
    if (busy || signingOut) return
    resetLogin(Login())
  }

  fun dismissLogin() {
    if (login != null) resetLogin(null)
  }

  private fun resetLogin(next: Login?) {
    expiry?.cancel()
    resumedChallenge = false
    login = next
    message = null
    if (dismissing || next != null && engine.pendingSignIn == null) return
    dismissing = true
    val previous = work
    previous?.cancel()
    work = scope.launch {
      try {
        previous?.join()
        working = false
        val active = engine.account
        if (active != null) {
          signedIn(active)
        } else {
          withContext(Dispatchers.IO) { engine.signOut() }
          display.clear()
        }
      } catch (failure: CancellationException) {
        throw failure
      } catch (failure: Exception) {
        report(failure)
      } finally {
        dismissing = false
        drainStartup()
      }
    }
  }

  fun begin(email: String) = run {
    val result = withContext(Dispatchers.IO) { engine.begin(email) }
    advance(result, Login(email))
  }

  fun select(factor: Factor) {
    val form = login ?: return
    if (busy || factor !in form.choices) return
    if (factor == Factor.Email) {
      run { advance(withContext(Dispatchers.IO) { engine.prepareEmail() }, form, prepared = true) }
    } else {
      login = form.copy(factor = factor)
      message = null
    }
  }

  fun verify(value: String) {
    val form = login ?: return
    val factor = form.factor ?: return
    run {
      advance(withContext(Dispatchers.IO) { engine.verify(factor.strategy, value) }, form)
    }
  }

  private suspend fun advance(result: SignIn, form: Login, prepared: Boolean = false) {
    when (result) {
      is CloudAccount -> signedIn(result, form.email.takeIf { form.factor != null })
      is Challenge -> {
        val choices = Factor.entries.filter { it.strategy in result.strategies }
        val selected = if (prepared && Factor.Email in choices) Factor.Email else choices.firstOrNull { it != Factor.Email }
        login = Login(form.email, choices, selected, if (prepared) form.deliveries + 1 else 0)
        expiry?.cancel()
        engine.pendingSignIn?.let { pending ->
          expiry = scope.launch {
            while (engine.pendingSignIn == pending) {
              val now = nowMs()
              if (!pending.live(now)) {
                dismissLogin()
                break
              }
              delay(600_000L - (now - pending.timestamp))
            }
          }
        }
        if (choices.isEmpty()) message = ConnectWords.unsupported
      }
    }
  }

  private suspend fun signedIn(account: CloudAccount, email: String? = null) {
    expiry?.cancel()
    resumedChallenge = false
    login = null
    signedInAs = display.email(account) ?: email ?: account.userId
    sessionEnd?.dispose()
    sessionEnd = engine.onSessionEnd(account) {
      scope.launch {
        if (!signingOut && engine.account == null) {
          signedInAs = null
          machines = null
          requests = null
          deferredStatusIds = emptyList()
          requestsLoaded = false
          signOut()
        }
      }
    }
    restored = true
    load()
  }

  fun refresh() = run { load() }

  fun expireApprovals() {
    val now = nowMs()
    requests = requests?.filterNot { it.status == "approved" && it.expiresAtMs <= now }
  }

  private suspend fun load() {
    stopStatuses()
    try {
      val links = withContext(Dispatchers.IO) { engine.discover() }
      reconcile()
      val routes = savedRoutes()
      val direct = routes.filter { it.source == Provenance.Direct }.mapTo(hashSetOf()) { it.id }
      val previous = machines.orEmpty().associateBy { it.id }
      val managed = links.mapTo(hashSetOf()) { it.id }
      machines = buildList {
        for (link in links) {
          val old = previous[link.id]
          val dial = old?.dial?.takeIf {
            old.link?.linkedAtMs == link.linkedAtMs && old.link.origin == link.origin &&
              it !is CloudDial.Revoked && (it !is CloudDial.Connected || engine.isCurrent(it))
          }
          add(Machine(link.id, link.label, link, link.id in direct, dial = dial).checkExpiry())
        }
        for ((id, label) in display.published) {
          if (id !in managed) add(Machine(id, label, null, id in direct))
        }
      }
      val task = startup
      val selected = if (task == null) emptyList() else {
        val remaining = task.remaining
        val candidates = links.filter { link ->
          (remaining == null || link.id in remaining) && machine(link.id)?.dial == null &&
            routes.none { it.id == link.id && it.source == Provenance.ManagedTunnel }
        }
        withContext(Dispatchers.IO) {
          val saved = task.read()
          task.prune(engine.staleSelections(links, saved))
          candidates.filter { engine.selected(it, saved) }
        }
      }
      val unselectedIds = links.filterNot { it in selected }.map { it.id }
      if (uiActive) {
        deferredStatusIds = emptyList()
        startStatuses(unselectedIds)
      } else {
        deferredStatusIds = unselectedIds
      }
      if (task != null) {
        val unresolved = coroutineScope {
          selected.map { link ->
            async {
              suspend fun stillSelected(): Boolean {
                val selectedNow = withContext(Dispatchers.IO) { engine.selected(link, task.read()) }
                val retained = link.id !in direct || savedRoutes().any { it.id == link.id && it.source == Provenance.Direct }
                return startup === task && selectedNow && retained
              }
              try {
                if (!stillSelected()) return@async null
                var withdrawn = false
                attach(link.id) { dial ->
                  val resumed = stillSelected() && engine.resume(dial, onRouteConnected)
                  withdrawn = !resumed
                  resumed
                }
                if (withdrawn || machine(link.id)?.dial != null) return@async null
              } catch (failure: CancellationException) {
                throw failure
              } catch (failure: Exception) {
                report(failure)
                if (failure is CloudFailure && failure.status in 400..499 && failure.status !in listOf(408, 429) && !failure.endpointUnavailable) return@async null
              }
              link.id
            }
          }.awaitAll().filterNotNull().toSet()
        }
        if (startup === task) {
          task.remaining = unresolved
          if (unresolved.isEmpty()) finishStartup() else task.pending = true
        }
      }
      if (uiActive && deferredStatusIds.isNotEmpty()) {
        val pending = deferredStatusIds
        deferredStatusIds = emptyList()
        startStatuses(pending)
      }
      if (!limited && uiActive) {
        loadRequests()
      } else if (!uiActive) {
        requestsLoaded = false
      }
    } catch (failure: CancellationException) {
      throw failure
    } catch (failure: Exception) {
      machines = machines?.map { it.checkExpiry() }
      retryAfter(failure)
      report(failure)
    }
  }

  private fun startStatuses(ids: List<EnvironmentId>) {
    if (ids.isEmpty()) return
    val slots = Semaphore(3)
    statuses = ids.associate { id ->
      id to scope.launch { slots.withPermit { checkStatus(id) } }
    }
  }

  private suspend fun loadRequests() {
    if (limited) return
    val listed = withContext(Dispatchers.IO) { engine.requests() }
    val now = nowMs()
    requests = listed.filter { it.expiresAtMs > now && (it.status == "pending" || it.status == "approved") }
    requestsLoaded = true
  }

  private suspend fun stopStatuses() {
    statuses.values.forEach { it.cancel() }
    statuses.values.joinAll()
    statuses = emptyMap()
  }

  private fun Machine.checkExpiry(): Machine =
    if (dial is CloudDial.Connected && dial.credential.expiresAtEpochMs <= nowMs()) {
      copy(availability = Availability.Expired, dial = null)
    } else this

  private suspend fun checkStatus(id: EnvironmentId) {
    if (limited) return
    try {
      val status = withContext(Dispatchers.IO) { engine.status(id) }
      update(id) { machine ->
        when {
          !status.online -> machine.copy(availability = Availability.Offline, dial = machine.dial as? CloudDial.Pending)
          machine.availability == Availability.Expired -> machine
          else -> machine.copy(availability = Availability.Online).checkExpiry()
        }
      }
    } catch (failure: CancellationException) {
      throw failure
    } catch (failure: CloudFailure) {
      when {
        failure.status == 429 -> report(failure)
        failure.endpointUnavailable -> unavailable(id)
        failure.reason == "environment_link_not_found" -> {
          reconcile()
          update(id) { it.copy(dial = CloudDial.Revoked) }
        }
        failure.code == "auth_invalid" ||
          failure.status == 401 || failure.status == 403 -> update(id) { it.copy(dial = CloudDial.Revoked) }
      }
    } catch (_: Exception) {
      return
    }
  }

  private fun unavailable(id: EnvironmentId) {
    update(id) { it.copy(availability = Availability.Unavailable, dial = null) }
  }

  private fun update(id: EnvironmentId, change: (Machine) -> Machine) {
    machines = machines?.map { if (it.id == id) change(it) else it }
  }

  private fun machine(id: EnvironmentId) = machines?.firstOrNull { it.id == id && it.link != null }

  fun connect(id: EnvironmentId) = run {
    val current = machine(id) ?: return@run
    val status = statuses[id]
    if (current.dial is CloudDial.Pending) status?.join() else status?.cancelAndJoin()
    attach(id)
  }

  private suspend fun attach(id: EnvironmentId, resume: (suspend (CloudDial.Connected) -> Boolean)? = null) {
    val row = machine(id) ?: return
    if (row.dial == CloudDial.Revoked || limited) return
    val dial = try {
      withContext(Dispatchers.IO) { engine.connect(id, refresh = row.availability == Availability.Offline) }
    } catch (failure: CloudFailure) {
      if (!failure.endpointUnavailable) throw failure
      unavailable(id)
      return
    }
    if (engine.account == null) return
    if (dial is CloudDial.Revoked) reconcile()
    if (dial is CloudDial.Connected && engine.isCurrent(dial) && dial.credential.expiresAtEpochMs > nowMs()) {
      if (resume == null) onRouteConnected(dial) else if (!resume(dial)) return
    }
    if (dial is CloudDial.Connected && !engine.isCurrent(dial)) {
      if (id !in engine.plan(emptyList()).routes) {
        update(id) { it.copy(dial = CloudDial.Revoked) }
      } else {
        unavailable(id)
        checkStatus(id)
      }
      return
    }
    update(id) { it.copy(availability = Availability.Online, dial = dial).checkExpiry() }
    if (dial is CloudDial.Connected) routesChanged()
  }

  fun decide(request: HostRequest, approve: Boolean) = run {
    if (request.status != "pending" || request.expiresAtMs <= nowMs() || requests?.contains(request) != true) return@run
    val result = withContext(Dispatchers.IO) { if (approve) engine.approve(request) else engine.reject(request) }
    requests = requests?.mapNotNull { if (it !== request) it else result.takeIf { it.status == "approved" } }
    if (approve) load()
  }

  suspend fun close() {
    sessionEnd?.dispose()
    scope.coroutineContext.job.cancelAndJoin()
    engine.invalidateAccess()
    display.clear()
    machines = null
    requests = null
    deferredStatusIds = emptyList()
    requestsLoaded = false
    signedInAs = null
    login = null
    restored = false
  }

  fun signOut() {
    if (signingOut) return
    finishStartup()
    sessionEnd?.dispose()
    signingOut = true
    scope.launch {
      try {
        work?.cancelAndJoin()
        stopStatuses()
        limit?.cancel()
        limited = false
        message = null
        machines = null
        requests = null
        deferredStatusIds = emptyList()
        requestsLoaded = false
        engine.invalidateAccess()
        try {
          try {
            disconnectRoutes()
          } finally {
            withContext(Dispatchers.IO) { clearSelections() }
          }
        } finally {
          withContext(Dispatchers.IO) { engine.signOut() }
        }
        display.clear()
        cleanupFailed = false
        signedInAs = null
        login = null
        restored = true
      } catch (failure: CancellationException) {
        throw failure
      } catch (failure: Exception) {
        cleanupFailed = true
        message = "Couldn’t finish signing out. Try signing out again."
      } finally {
        signingOut = false
      }
    }
  }
}

private val CloudFailure.endpointUnavailable: Boolean
  get() = status == 502 || status == 504 ||
    (code == "environment_connect_not_authorized" && when (reason) {
      "endpoint_provider_not_managed", "managed_endpoint_allocation_not_found",
      "managed_endpoint_base_domain_not_configured", "managed_endpoint_allocation_not_ready",
      "managed_endpoint_hostname_invalid", "managed_endpoint_mismatch" -> true
      else -> false
    })
