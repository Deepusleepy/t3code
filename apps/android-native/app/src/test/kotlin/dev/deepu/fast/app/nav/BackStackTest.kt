package dev.deepu.fast.app.nav

import androidx.compose.runtime.saveable.SaverScope
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackStackTest {
  @Test
  fun everyRouteRestoresItsExactIdsWhateverCharactersTheyHold() {
    val odd = ThreadRef(EnvironmentId("env\u001F/a\u0000"), ThreadId("\u001Fthread/\n%2F\u001F"))
    val routes = listOf(Route.Home("0"), Route.Thread("1", odd), Route.HostNotPaired("2", odd), Route.Host("3", odd.environmentId), Route.Unsupported("4", "a\u001Fb"), Route.Pair("5"), Route.Pair("6", odd))
    val saved = with(BackStack.Saver) { SaverScope { true }.save(BackStack(routes, 7)) }
    val restored = checkNotNull(BackStack.Saver.restore(checkNotNull(saved)))
    assertEquals(routes, restored.routes)
    assertEquals("7", restored.newId())
  }

  @Test
  fun aStackSavedByAnEarlierBuildStartsOverInsteadOfCrashing() {
    assertNull(BackStack.Saver.restore(listOf("2", "home\u001F0", "thread\u001F1\u001Fenv\u001Fthread")))
  }
}
