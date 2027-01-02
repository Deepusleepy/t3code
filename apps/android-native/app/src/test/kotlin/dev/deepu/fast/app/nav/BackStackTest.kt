package dev.deepu.fast.app.nav

import androidx.compose.runtime.saveable.SaverScope
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.files.Workspace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackStackTest {
  @Test
  fun everyRouteRestoresItsExactIdsWhateverCharactersTheyHold() {
    val odd = ThreadRef(EnvironmentId("env\u001F/a\u0000"), ThreadId("\u001Fthread/\n%2F\u001F"))
    val folder = Workspace(odd.environmentId, odd.threadId, "/work/\u001Fapp")
    val routes = listOf(Route.Home("0"), Route.Thread("1", odd), Route.HostNotPaired("2", odd), Route.Host("3", odd.environmentId), Route.Unsupported("4", "a\u001Fb"), Route.Pair("5"), Route.Pair("6", odd), Route.Files("7", folder, null, "main"), Route.File("8", folder, "a\u001Fb.kt", "app", line = 3), Route.Labs("9"), Route.Usage("u", odd.environmentId, true), Route.Usage("v"), Route.Home("w", RootTab.Usage),
      Route.Host("linked", odd.environmentId, peers = true)) + Route.SettingsPage.entries.map { Route.Settings(it.key, it) }
    val saved = with(BackStack.Saver) { SaverScope { true }.save(BackStack(routes, 10)) }
    val restored = checkNotNull(BackStack.Saver.restore(checkNotNull(saved)))
    assertEquals(routes, restored.routes)
    assertEquals("10", restored.newId())
  }

  @Test
  fun aStackSavedByAnEarlierBuildStartsOverInsteadOfCrashing() {
    assertNull(BackStack.Saver.restore(listOf("2", "home\u001F0", "thread\u001F1\u001Fenv\u001Fthread")))
  }
}
