package dev.deepu.fast.app.palette

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import dev.deepu.fast.app.palette.TabDestination.*
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TabLayoutPrefsTest {
  @Test fun loadsOffMainAndReplaysEarlyEditsOverSavedOrder() = runBlocking {
    val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
      override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        assertNotSame(Looper.getMainLooper().thread, Thread.currentThread())
        return super.getSharedPreferences(name, mode)
      }
    }
    val prefs = TabLayoutPrefs()
    assertSame(TabLayout.Default, prefs.layout)
    prefs.load(context)
    prefs.move(Usage, true)
    val reopened = TabLayoutPrefs()
    reopened.setVisible(Inbox, false)
    assertFalse(Inbox in reopened.layout.visible)
    reopened.load(context)
    assertEquals(listOf(Chats, Usage, Pulls, Settings), reopened.layout.visible)
    val restored = TabLayoutPrefs()
    restored.load(context)
    assertEquals(reopened.layout.visible, restored.layout.visible)
    restored.arrange(listOf(Issues, Chats, Usage, Pulls), listOf(Issues, Usage, Pulls))
    assertEquals(listOf(Issues, Usage, Pulls, Settings), restored.layout.visible)
    val arranged = TabLayoutPrefs()
    arranged.load(context)
    assertEquals(restored.layout, arranged.layout)
    restored.reset()
    val reset = TabLayoutPrefs()
    reset.load(context)
    assertEquals(TabLayout.Default.visible, reset.layout.visible)
  }

  @Test fun corruptOrUnknownPreferencesRecoverWithoutLosingRequiredTabs() = runBlocking {
    val context = RuntimeEnvironment.getApplication()
    val store = context.getSharedPreferences("tabs", Context.MODE_PRIVATE)
    for (broken in listOf("{", "{}", """{"order":1,"hidden":[]}""")) {
      store.edit().putString("layout", broken).apply()
      val prefs = TabLayoutPrefs()
      prefs.load(context)
      assertSame(TabLayout.Default, prefs.layout)
    }
    store.edit().putString("layout", """{"order":["usage","usage",null,"old"],"hidden":["home","settings","pulls"]}""").apply()
    val prefs = TabLayoutPrefs()
    prefs.load(context)
    assertEquals(listOf(Usage, Chats, Inbox, Settings), prefs.layout.visible)
  }
}
