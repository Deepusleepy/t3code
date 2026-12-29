package dev.deepu.fast.app.thread

import androidx.compose.runtime.saveable.SaverScope
import dev.deepu.fast.app.nav.BackStack
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.core.*
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.present.*
import org.junit.Assert.*
import org.junit.Test

class AnchorTest {
  @Test
  fun typedAnchorsSurviveRestorationOnceAndOldRoutesStillOpenAtBottom() {
    val ref = ThreadRef(EnvironmentId("a/b"), ThreadId("a\u001Fb"))
    val root = Route.Home("0", RootTab.Inbox)
    for (anchor in listOf(ThreadAnchor.Message(MessageId("m/\u001F")), ThreadAnchor.Item(ItemId("i/\u001F")))) {
      val thread = Route.Thread("1", ref, anchor)
      val saved = with(BackStack.Saver) { SaverScope { true }.save(BackStack(listOf(root, thread), 2)) }
      val restored = checkNotNull(BackStack.Saver.restore(checkNotNull(saved)))
      assertEquals(thread, restored.top)
      restored.change(thread.copy(anchor = null))
      assertEquals(Route.decode(listOf("thread", "1", "a/b", "a\u001Fb")), restored.top)
      assertTrue(restored.pop())
      assertEquals(root, restored.top)
    }
    assertNull(Route.decode(listOf("thread", "1", "a", "b", "message")))
  }

  @Test
  fun lookupUsesTheActualMessageAndRestoresUnrelatedFoldsAfterPaging() {
    val user = UserMessageRow("u-item", null, MessageId("u-message"), "Hi", emptyList(), 0, Delivery.Sent)
    val answer = AssistantMessageRow("a-item", "fold", MessageId("a-message"), TextChunks.of("reply"), null, false)
    val notice = NoticeRow("notice", null, ItemId("a-message"), NoticeLevel.Info, "Info")
    val message = ThreadAnchor.Message(answer.messageId)
    val folded = listOf(user, notice)
    assertNull(folded.firstOrNull(message::matches))
    assertFalse(ThreadAnchor.Message(MessageId(answer.key)).matches(answer))
    assertTrue(ThreadAnchor.Message(user.messageId).matches(user))
    val rows = listOf(notice, user, answer)
    assertSame(notice, rows.single(ThreadAnchor.Item(ItemId("a-message"))::matches))
    val target = rows.single(message::matches)
    assertEquals(2, TranscriptItems(rows, null).indexOfKey(target.key))
    val held = setOf("previous", "working")
    val keys = setOf("fold", "working")
    assertEquals(setOf("previous", "fold"), held.flip(keys))
    assertEquals(held + "fold", held.flip(setOf(checkNotNull(target.foldKey))))
  }
}
