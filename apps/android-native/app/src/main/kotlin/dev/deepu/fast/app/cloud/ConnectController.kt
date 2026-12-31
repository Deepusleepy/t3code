package dev.deepu.fast.app.cloud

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
import dev.deepu.fast.core.cloud.ConnectPlan
import dev.deepu.fast.core.cloud.ConnectPlanner
import dev.deepu.fast.core.cloud.ConnectRoute
import dev.deepu.fast.core.cloud.HostRequest
import dev.deepu.fast.core.cloud.Provenance
import dev.deepu.fast.core.cloud.SignIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class Machine(
  val id: EnvironmentId,
  val label: String,
  val link: CloudEnvironment?,
  val direct: Boolean,
  val online: Boolean? = null,
  val dial: CloudDial? = null,
)

internal data class Login(
  val email: String = "",
  val choices: List<Factor> = emptyList(),
  val factor: Factor? = null,
  val deliveries: Int = 0,
)

internal class ConnectController(
  private val scope: CoroutineScope,
  private val engine: CloudAccountEngine,
  private val display: ConnectDisplayHttp,
  private val savedRoutes: () -> Collection<ConnectRoute>,
  private val onApplyCleanupPlan: suspend (ConnectPlan) -> Unit,
  private val onRouteConnected: suspend (CloudDial.Connected) -> Unit,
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
  var error by mutableStateOf<String?>(null)
    private set
  var busy by mutableStateOf(false)
    private set
  var cleanupFailed by mutableStateOf(false)
    private set
  var signingOut by mutableStateOf(false)
    private set
  var limited by mutableStateOf(false)
    private set
  private var work: Job? = null
  private var statuses: Job? = null
  private var limit: Job? = null

  private fun run(block: suspend () -> Unit) {
    if (busy || signingOut || limited || cleanupFailed) return
    busy = true
    error = null
    work = scope.launch {
      try {
        block()
      } catch (failure: CancellationException) {
        throw failure
      } catch (failure: Exception) {
        report(failure)
      } finally {
        busy = false
      }
    }
  }

  private fun report(failure: Exception) {
    error = ConnectWords.failure(failure)
    if (failure is CloudFailure && failure.status == 429) {
      limited = true
      limit?.cancel()
      limit = scope.launch {
        delay((failure.retryAfter?.toLongOrNull() ?: 60L).coerceIn(1, 86400) * 1000)
        limited = false
        error = null
      }
    }
  }

  fun restore() {
    if (restored) return
    run {
      val account = withContext(Dispatchers.IO) { engine.restore() }
      if (account == null) {
        val saved = savedRoutes()
        if (saved.any { it.membership != null }) onApplyCleanupPlan(ConnectPlanner.signOut(saved))
        restored = true
      } else {
        signedIn(account)
      }
    }
  }

  fun editEmail() {
    if (busy || signingOut) return
    login = Login()
    error = null
  }

  fun dismissLogin() {
    if (busy) return
    login = null
    error = null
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
      error = null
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
        if (choices.isEmpty()) error = ConnectWords.unsupported
      }
    }
  }

  private suspend fun signedIn(account: CloudAccount, email: String? = null) {
    login = null
    signedInAs = display.email(account) ?: email ?: account.userId
    restored = true
    load()
  }

  fun refresh() = run { load() }

  private suspend fun load() {
    statuses?.cancelAndJoin()
    try {
      val links = withContext(Dispatchers.IO) { engine.discover() }
      val direct = savedRoutes().filter { it.source == Provenance.Direct }.mapTo(hashSetOf()) { it.id }
      val previous = machines.orEmpty().associateBy { it.id }
      val managed = links.mapTo(hashSetOf()) { it.id }
      machines = buildList {
        for (link in links) {
          val old = previous[link.id]
          val dial = old?.dial?.takeIf {
            old.link?.linkedAtMs == link.linkedAtMs && old.link.origin == link.origin &&
              it !is CloudDial.Revoked && (it !is CloudDial.Connected || engine.isCurrent(it))
          }
          add(Machine(link.id, link.label, link, link.id in direct, dial = dial))
        }
        for ((id, label) in display.published) {
          if (id !in managed) add(Machine(id, label, null, id in direct))
        }
      }
      statuses = scope.launch { checkStatuses(links) }
    } catch (failure: CancellationException) {
      throw failure
    } catch (failure: Exception) {
      report(failure)
    }
    if (!limited) requests = withContext(Dispatchers.IO) { engine.requests() }.filter { it.status == "pending" }
  }

  private suspend fun checkStatuses(links: List<CloudEnvironment>) = coroutineScope {
    val slots = Semaphore(3)
    for (link in links) launch {
      slots.withPermit {
        if (limited) return@withPermit
        try {
          val status = withContext(Dispatchers.IO) { engine.status(link.id) }
          update(link.id) { it.copy(online = status.online) }
        } catch (failure: CancellationException) {
          throw failure
        } catch (failure: CloudFailure) {
          when {
            failure.status == 429 -> report(failure)
            failure.reason == "environment_link_not_found" || failure.status == 401 || failure.status == 403 ->
              update(link.id) { if (it.dial is CloudDial.Connected && engine.isCurrent(it.dial)) it else it.copy(dial = CloudDial.Revoked) }
          }
        } catch (_: Exception) {
          return@withPermit
        }
      }
    }
  }

  private fun update(id: EnvironmentId, change: (Machine) -> Machine) {
    machines = machines?.map { if (it.id == id) change(it) else it }
  }

  fun connect(id: EnvironmentId) = run {
    if (machines.orEmpty().none { it.id == id && it.link != null }) return@run
    val dial = withContext(Dispatchers.IO) { engine.connect(id) }
    if (dial is CloudDial.Connected) {
      check(engine.isCurrent(dial))
      onRouteConnected(dial)
    }
    update(id) { it.copy(dial = dial) }
  }

  fun decide(request: HostRequest, approve: Boolean) = run {
    if (requests?.contains(request) != true) return@run
    withContext(Dispatchers.IO) { if (approve) engine.approve(request) else engine.reject(request) }
    requests = requests?.minus(request)
    if (approve) load()
  }

  fun signOut() {
    if (signingOut) return
    signingOut = true
    scope.launch {
      try {
        work?.cancelAndJoin()
        statuses?.cancelAndJoin()
        limit?.cancel()
        limited = false
        error = null
        machines = null
        requests = null
        val saved = savedRoutes().toList()
        val plan = withContext(Dispatchers.IO) { engine.signOut(saved) }
        onApplyCleanupPlan(plan)
        display.clear()
        cleanupFailed = false
        signedInAs = null
        login = null
        restored = true
      } catch (failure: CancellationException) {
        throw failure
      } catch (failure: Exception) {
        cleanupFailed = true
        error = "Couldn’t finish signing out. Try signing out again."
      } finally {
        signingOut = false
      }
    }
  }
}
