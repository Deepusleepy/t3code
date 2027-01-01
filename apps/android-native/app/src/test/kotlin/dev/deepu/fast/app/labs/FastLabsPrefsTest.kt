package dev.deepu.fast.app.labs

import dev.deepu.fast.app.theme.AppearancePrefs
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
  private val storage = app.getSharedPreferences("appearance", Context.MODE_PRIVATE)

  @Test
  fun everyCombinationSurvivesReopeningTheStore() = runBlocking {
    for (inbox in listOf(true, false)) {
      val expected = FastLabsState(inbox)
      coroutineScope {
        val prefs = AppearancePrefs(app, this, null)
        prefs.updateLabs { it.copy(inboxEnabled = inbox) }
      }
      val restored = coroutineScope { AppearancePrefs(app, this, null) }
      assertEquals(expected, restored.state.value.labs)
    }
  }

  @Test
  fun noStorageUntilFirstFrameThenReplayEditsOnTheSavedStateOffMain() = runBlocking {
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
      val store = AppearancePrefs(context, this, frame)
      assertEquals(FastLabsState(true), store.state.value.labs)
      repeat(3) { store.updateLabs { it.copy(inboxEnabled = !it.inboxEnabled) } }
      assertEquals(FastLabsState(false), store.state.value.labs)
      assertFalse(opened)
      frame.complete(Unit)
      store
    }
    assertTrue(opened)
    assertEquals(FastLabsState(false), prefs.state.value.labs)
    assertEquals(prefs.state.value.labs, coroutineScope { AppearancePrefs(app, this, null) }.state.value.labs)
  }

  @Test
  fun badTypesFailClosedAndAnAbsentKeyDefaultsOn() = runBlocking {
    storage.edit().putString("inbox", "true").commit()
    assertEquals(FastLabsState(false), coroutineScope { AppearancePrefs(app, this, null) }.state.value.labs)
    storage.edit().remove("inbox").commit()
    assertEquals(FastLabsState(true), coroutineScope { AppearancePrefs(app, this, null) }.state.value.labs)
  }

  @Test
  fun rapidChangesAfterLoadingLeaveTheLastChoiceOnDisk() = runBlocking {
    storage.edit().putBoolean("inbox", false).commit()
    coroutineScope {
      val store = AppearancePrefs(app, this, null)
      store.state.first { !it.labs.inboxEnabled }
      repeat(101) { store.updateLabs { it.copy(inboxEnabled = !it.inboxEnabled) } }
    }
    assertEquals(FastLabsState(true), coroutineScope { AppearancePrefs(app, this, null) }.state.value.labs)
  }
}
