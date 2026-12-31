package dev.deepu.fast.app.home

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.core.domain.encodeOptions
import dev.deepu.fast.core.newthread.*
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import java.security.MessageDigest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

private const val REVIEW = "review"
private val fingerprint = Regex("[A-Za-z0-9+/]{43}=")

private val LaunchFailure.canRetryOffline get() = this == LaunchFailure.Offline

internal val NewThreadModel.queueEligible: Boolean
  get() = !locked && !unsaved && !imagesUnread && !elsewhere && arrived.isEmpty() &&
    (phase == LaunchPhase.Editing || (phase as? LaunchPhase.Failed)?.reason?.canRetryOffline == true)

internal fun NewThreadModel.launchSignature(text: String, scratchRoot: String?): String? {
  val destination = projects.firstOrNull { it.pick == project }
  val folder = when (project) {
    ProjectPick.Scratch -> scratchRoot?.takeUnless { it.isBlank() } ?: return null
    is ProjectPick.Existing -> destination?.path
    null -> return null
  }
  val values = JSONArray(listOf(
    host?.value, (project as? ProjectPick.Existing)?.id?.value, folder,
    model?.instanceId, model?.model, model?.options?.encodeOptions(), runtime.name, plan, workspace.name,
    base, baseFromRemote, text, JSONArray(images.map { it.id }),
  ))
  return Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(values.toString().toByteArray()), Base64.NO_WRAP)
}

internal class LaunchQueue {
  private var store by mutableStateOf<SharedPreferences?>(null)
  val loaded get() = store != null
  val preparing = mutableStateMapOf<String, UnsentThread>()
  var entries by mutableStateOf(emptyMap<String, String>())
    private set

  suspend fun observe(context: Context) = observePreferences(context, "queued-launches", { draft ->
    entries = if (draft == null) emptyMap() else entries - draft
  }, { data ->
    data.mapValues { (_, value) -> (value as? String)?.takeIf(fingerprint::matches) ?: REVIEW }
  }) { prefs, next ->
    store = prefs
    entries = next
  }

  fun enqueue(draft: String, signature: String) = store?.edit()?.putString(draft, signature)?.apply()
  fun cancel(draft: String) = store?.edit()?.remove(draft)?.apply()
  fun queued(draft: String) = entries[draft] != null && entries[draft] != REVIEW
  fun review(draft: String) = entries[draft] == REVIEW
}

@Composable
internal fun rememberLaunchQueue(): LaunchQueue {
  val context = LocalContext.current.applicationContext
  val queue = remember(context) { LaunchQueue() }
  LaunchedEffect(queue) { queue.observe(context) }
  return queue
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
internal fun ResumeLaunches(core: T3Core, queue: LaunchQueue, prefs: HomePrefs) {
  if (!prefs.visibilityKnown) return
  val hidden = prefs.options.disabledEnvironmentIds
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  for ((draft, signature) in queue.entries) key(draft) {
    if (signature != REVIEW) LaunchedEffect(core, lifecycle, prefs.visibilityVersion, signature) {
      lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        core.unsent.map { rows -> rows.firstOrNull { it.draft == draft } }.distinctUntilChanged().flatMapLatest { row ->
          val id = row?.environment
          val shell = id?.let(core::shell)
          if (id == null || shell == null || id.value in hidden) flowOf(row != null && id == null)
          else combine(core.environments, core.facts, shell) { hosts, facts, view ->
            hosts.any { it.id == id && it.link == LinkStatus.Online } &&
              view.confirmedSession != null && facts[id]?.confirmedSession === view.confirmedSession
          }
        }.first { it }
        if (queue.entries[draft] != signature) return@repeatOnLifecycle
        val row = core.unsent.value.firstOrNull { it.draft == draft } ?: return@repeatOnLifecycle
        if (row.environment != null && !prefs.allows(row.environment)) return@repeatOnLifecycle
        val editable = row.state == UnsentState.Draft || (row.state as? UnsentState.Failed)?.reason?.canRetryOffline == true
        if (!editable || row.environment == null || row.unsaved) {
          queue.enqueue(draft, REVIEW)
          return@repeatOnLifecycle
        }
        val handle = core.newThread(draft)
        try {
          if (StartBlocker.ImagesLoading in handle.model.value.blockers) queue.preparing[draft] = row
          val ready = withTimeoutOrNull(15_000) {
            handle.model.first { it.elsewhere || StartBlocker.ImagesLoading !in it.blockers }
          }
          if (queue.entries[draft] != signature || !prefs.allows(row.environment)) return@repeatOnLifecycle
          if (ready != null && ready.host == row.environment && ready.queueEligible && ready.canStart && ready.factsLive &&
            ready.launchSignature(ready.text, core.facts.value[ready.host]?.scratchRoot) == signature) {
            handle.start(ready, ready.text)
          }
          if (handle.model.value.phase.holdsDraft) queue.cancel(draft) else queue.enqueue(draft, REVIEW)
        } finally {
          queue.preparing.remove(draft)
          handle.close()
        }
      }
    }
  }
}
