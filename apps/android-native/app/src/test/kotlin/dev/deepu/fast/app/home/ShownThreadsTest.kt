package dev.deepu.fast.app.home

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShownThreadsTest {
  @get:Rule val compose = createComposeRule()

  @Test
  fun theThreadsOnScreenAreReportedAsTheListScrollsAndChangesItsOrder() {
    val list = LazyListState()
    var items by mutableStateOf(List(40) { thread("t$it") })
    var shown = emptyList<ThreadRef>()
    compose.setContent {
      ReportShownThreads(list, items) { shown = it }
      LazyColumn(Modifier.height(300.dp), list) { items(items, key = { it.key }) { Spacer(Modifier.height(100.dp)) } }
    }
    fun reported() = compose.runOnIdle { shown.map { it.threadId.value } }
    assertEquals(listOf("t0", "t1", "t2"), reported())
    compose.runOnIdle { runBlocking { list.scrollToItem(20) } }
    assertEquals(listOf("t20", "t21", "t22"), reported())
    items = items.take(20) + items.drop(20).let { it.take(1) + it.drop(1).reversed() }
    assertEquals(listOf("t20", "t39", "t38"), reported())
  }

  private fun thread(id: String) =
    HomeItem.Thread(
      ThreadListRow(
        ref = ThreadRef(EnvironmentId("host"), ThreadId(id)),
        section = ThreadListSection.entries.first(),
        sortKey = id,
        title = id,
        projectId = ProjectId("p"),
        projectTitle = "p",
        environmentLabel = null,
        providerInstanceId = null,
        providerLabel = null,
        status = RowStatus.entries.first(),
        statusSinceEpochMs = null,
        updatedAtEpochMs = 0,
        settledAtEpochMs = null,
        snoozedUntilEpochMs = null,
        pinned = false,
        unread = false,
        errorText = null,
        groupName = null,
        previewText = null,
      ),
      slim = false,
    )
}
