package dev.deepu.fast.app.newthread

import android.net.Uri
import android.os.Bundle
import androidx.core.os.BundleCompat
import dev.deepu.fast.app.images.Pictures
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.newthread.Shared
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One window of the app, named by [id] also after the system rebuilds it, and the draft [writing] it shows on top. */
class ShareWindow(val id: String = "") {
  var writing: String? = null
}

/**
 * One share another app handed over. [id] names it for good, so handing it to core again never adds it twice. It came to the
 * window [window], opens there, and joins [into], the draft that window showed.
 */
class Share(val id: String, val text: String, val images: List<Uri>, val window: String = "", val into: String? = null, val seq: Long = 0) {
  fun toBundle() =
    Bundle().apply {
      putString("id", id)
      putString("text", text)
      putParcelableArrayList("images", ArrayList(images))
      putString("window", window)
      putString("into", into)
      putLong("seq", seq)
    }

  companion object {
    fun from(bundle: Bundle): Share? =
      bundle.getString("id")?.let {
        Share(it, bundle.getString("text").orEmpty(), BundleCompat.getParcelableArrayList(bundle, "images", Uri::class.java).orEmpty(), bundle.getString("window").orEmpty(), bundle.getString("into"), bundle.getLong("seq"))
      }
  }
}

/** The draft [draft] a share went into, for the window [window] to open. */
data class Arrival(val draft: String, val window: String, val seq: Long = 0)

/**
 * Shares on their way from another app to this device's storage. They go one after the other and do not depend on any screen.
 * One this device cannot store all of stays here and is tried again until it can.
 */
class Shares(private val core: T3Core, private val pictures: () -> Pictures?, private val scope: CoroutineScope) {
  private val offered = HashSet<String>()
  private val underWay = LinkedHashMap<Share, Job>()
  private val storing = Mutex()
  private val arrivals = MutableStateFlow<Arrival?>(null)
  private val stuck = MutableStateFlow<Set<String>>(emptySet())
  private val asks = MutableStateFlow(0)

  /** Where the newest share went, until [shown]. */
  val arrived: StateFlow<Arrival?> = arrivals.asStateFlow()

  /** Whether this device could not store all of a share the last time it tried. */
  val isStuck: Flow<Boolean> = stuck.map { it.isNotEmpty() }.distinctUntilChanged()

  /** Shares not wholly on this device's storage yet, for the system to hand back if it ends the app now. */
  val unstored: List<Share>
    get() = underWay.keys.toList()

  fun offer(share: Share) {
    if (!offered.add(share.id)) return
    val job = scope.launch(start = CoroutineStart.LAZY) {
      keep(share)
      underWay -= share
      stuck.update { it - share.id }
    }
    underWay[share] = job
    job.start()
  }

  internal suspend fun reset() {
    val jobs = underWay.values.toList()
    underWay.clear()
    jobs.forEach { it.cancel() }
    jobs.joinAll()
    arrivals.value = null
    stuck.value = emptySet()
  }

  fun tryAgain() {
    asks.update { it + 1 }
  }

  private suspend fun keep(share: Share) {
    val images = if (share.images.isEmpty()) null else pictures()
    val sources = images?.sharedSources(share.images).orEmpty()
    var wait = FIRST_WAIT_MS
    var again = false
    while (true) {
      val asked = asks.value
      val into = storing.withLock { store(share, sources) }
      if (!again) arrivals.value = Arrival(into.draft, share.window, share.seq)
      val intakes = into.images.awaitAll()
      for (intake in intakes) if (!again || intake.notKept == 0) images?.tell(intake)
      if (into.saved && intakes.all { it.notKept == 0 }) return
      stuck.update { it + share.id }
      withTimeoutOrNull(wait) { asks.first { it != asked } }
      wait = (wait * 2).coerceAtMost(LONGEST_WAIT_MS)
      again = true
    }
  }

  private suspend fun store(share: Share, images: List<ImageSource>): Shared {
    while (true) {
      core.startup.first { it is Startup.Ready }
      core.share(share.id, share.text, images, share.into)?.let { return it }
    }
  }

  fun shown(arrival: Arrival) {
    arrivals.compareAndSet(arrival, null)
  }

  private companion object {
    const val FIRST_WAIT_MS = 5_000L
    const val LONGEST_WAIT_MS = 60_000L
  }
}
