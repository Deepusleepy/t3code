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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One share another app handed over. [id] names it for good, so handing it to core again never adds it twice. */
class Share(val id: String, val text: String, val images: List<Uri>) {
  fun toBundle() =
    Bundle().apply {
      putString("id", id)
      putString("text", text)
      putParcelableArrayList("images", ArrayList(images))
    }

  companion object {
    fun from(bundle: Bundle): Share? =
      bundle.getString("id")?.let { Share(it, bundle.getString("text").orEmpty(), BundleCompat.getParcelableArrayList(bundle, "images", Uri::class.java).orEmpty()) }
  }
}

/** Shares on their way from another app to this device's storage. They go one after the other and do not depend on any screen. */
class Shares(private val core: T3Core, private val pictures: () -> Pictures?, private val scope: CoroutineScope) {
  private val offered = HashSet<String>()
  private val underWay = LinkedHashMap<String, Share>()
  private val storing = Mutex()
  private val arrivals = MutableStateFlow<String?>(null)

  /** The draft the newest share went into, until [shown]. */
  val arrived: StateFlow<String?> = arrivals.asStateFlow()

  /** Shares not wholly on this device's storage yet, for the system to hand back if it ends the app now. */
  val unstored: List<Share>
    get() = underWay.values.toList()

  fun offer(share: Share) {
    if (!offered.add(share.id)) return
    underWay[share.id] = share
    scope.launch {
      val images = pictures().takeIf { share.images.isNotEmpty() }
      val into = storing.withLock { store(share, images?.sources(share.images).orEmpty()) }
      arrivals.value = into.draft
      into.images.forEach { images?.report(it) }
      into.images.forEach { it.join() }
      underWay -= share.id
    }
  }

  private suspend fun store(share: Share, images: List<ImageSource>): Shared {
    while (true) {
      core.startup.first { it is Startup.Ready }
      core.share(share.id, share.text, images)?.let { return it }
    }
  }

  fun shown(draft: String) {
    arrivals.compareAndSet(draft, null)
  }
}
