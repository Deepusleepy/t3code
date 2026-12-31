package dev.deepu.fast.app.labs

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FastLabsPrefsTest {
  private val app = RuntimeEnvironment.getApplication()
  private val storage = app.getSharedPreferences("fastLabs", Context.MODE_PRIVATE)

  @Test
  fun everyCombinationSurvivesReopeningTheStore() = runBlocking {
    for (inbox in listOf(true, false)) for (quick in listOf(true, false)) {
      val expected = FastLabsState(inbox, quick)
      coroutineScope {
        val prefs = FastLabsPrefs(app, this, null)
        prefs.update { it.copy(inboxEnabled = inbox) }
        prefs.update { it.copy(quickComposeEnabled = quick) }
      }
      val restored = coroutineScope { FastLabsPrefs(app, this, null) }
      assertEquals(expected, restored.state.value)
    }
  }

  @Test
  fun noStorageUntilFirstFrameThenReplayEditsOnTheSavedStateOffMain() = runBlocking {
    storage.edit().putBoolean("quickComposeEnabled", false).commit()
    val frame = CompletableDeferred<Unit>()
    var opened = false
    val context = object : ContextWrapper(app) {
      override fun getApplicationContext() = this
      override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        assertTrue(frame.isCompleted)
        assertFalse(Looper.getMainLooper().isCurrentThread)
        opened = true
        return super.getSharedPreferences(name, mode)
      }
    }
    val prefs = coroutineScope {
      val store = FastLabsPrefs(context, this, frame)
      assertEquals(FastLabsState(true, true), store.state.value)
      repeat(3) { store.update { it.copy(inboxEnabled = !it.inboxEnabled) } }
      assertEquals(FastLabsState(false, true), store.state.value)
      assertFalse(opened)
      frame.complete(Unit)
      store
    }
    assertTrue(opened)
    assertEquals(FastLabsState(false, false), prefs.state.value)
    assertEquals(prefs.state.value, coroutineScope { FastLabsPrefs(app, this, null) }.state.value)
  }

  @Test
  fun badTypesFailClosedAndAnAbsentKeyDefaultsOn() = runBlocking {
    storage.edit().putString("inboxEnabled", "true").commit()
    assertEquals(FastLabsState(false, true), coroutineScope { FastLabsPrefs(app, this, null) }.state.value)
    storage.edit().putInt("quickComposeEnabled", 1).commit()
    assertEquals(FastLabsState(false, false), coroutineScope { FastLabsPrefs(app, this, null) }.state.value)
  }

  @Test
  fun rapidChangesAfterLoadingLeaveTheLastChoiceOnDisk() = runBlocking {
    storage.edit().putBoolean("inboxEnabled", false).commit()
    coroutineScope {
      val store = FastLabsPrefs(app, this, null)
      store.state.first { !it.inboxEnabled }
      repeat(101) { store.update { it.copy(quickComposeEnabled = !it.quickComposeEnabled) } }
    }
    assertEquals(FastLabsState(false, false), coroutineScope { FastLabsPrefs(app, this, null) }.state.value)
  }
}
