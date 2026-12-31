package dev.deepu.fast.app.groups

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.actions.BarButton
import dev.deepu.fast.app.settings.Field
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.app.ui.GroupedDivider
import dev.deepu.fast.app.ui.GroupedRow
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.groups.GroupAccess
import dev.deepu.fast.core.groups.GroupMember
import dev.deepu.fast.core.groups.GroupReport
import dev.deepu.fast.core.groups.GroupTarget
import dev.deepu.fast.core.groups.GroupWriteController
import dev.deepu.fast.core.groups.groupName

@Composable
fun ThreadGroupSheet(
  thread: GroupMember,
  groups: List<GroupTarget>,
  access: (ThreadRef) -> GroupAccess?,
  onDismiss: () -> Unit,
) = key(thread.ref) {
  GroupSheet("Thread group", thread.title, access, onDismiss) { controller ->
    val current = thread.group
    val others = remember(groups, current?.id) {
      groups.filter { it.group.id != current?.id && it.members.any { member -> !member.settled } }
    }
    if (current != null) {
      GroupedCard {
        GroupedRow(current.name, subtitle = "Current group")
        GroupedDivider()
        GroupedRow("Leave group", onClick = { controller.leave(thread) })
      }
    }
    if (others.isNotEmpty()) {
      GroupedCard(header = if (current == null) "Join a group" else "Move to another group") {
        others.forEachIndexed { index, target ->
          if (index > 0) GroupedDivider()
          GroupedRow(target.group.name, subtitle = target.summary(), onClick = { controller.join(thread, target.group) })
        }
      }
    }
    NameEditor("", "Create group") { controller.create(it, listOf(thread)) }
  }
}

@Composable
fun ManageGroupSheet(
  target: GroupTarget,
  access: (ThreadRef) -> GroupAccess?,
  onDismiss: () -> Unit,
) = key(target.group.id) {
  val original = remember { target }
  var confirm by rememberSaveable { mutableStateOf(false) }
  GroupSheet(original.group.name, original.summary(), access, onDismiss) { controller ->
    if (confirm) {
      Txt("Dissolve this group?", Fast.type.headline, Fast.colors.foreground)
      Txt("All threads will leave the group. Their messages and projects will stay intact.", Fast.type.body, Fast.colors.foregroundMuted)
      FastButton("Confirm dissolve", ButtonTone.Danger, { controller.dissolve(original) }, Modifier.fillMaxWidth())
      FastButton("Cancel", ButtonTone.Secondary, { confirm = false }, Modifier.fillMaxWidth())
    } else {
      NameEditor(original.group.name, "Rename group") { controller.rename(original, it) }
      FastButton("Dissolve group", ButtonTone.Danger, { confirm = true }, Modifier.fillMaxWidth())
    }
  }
}

private fun GroupTarget.summary(): String {
  val count = if (members.size == 1) "1 thread" else "${members.size} threads"
  return count + " · " + members.distinctBy { it.ref.environmentId }.joinToString { it.host }
}

@Composable
private fun NameEditor(initial: String, action: String, submit: (String) -> Unit) {
  val field = rememberTextFieldState(initial)
  val raw = field.text.toString()
  val name = groupName(raw)
  val invalid = when {
    raw.isNotEmpty() && name == null -> "Enter a group name"
    raw.trim().length > 80 -> "Use 80 characters or fewer"
    else -> null
  }
  val enabled = invalid == null && name != null && name != initial
  val save = { if (enabled) submit(name) }
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Field(field, "Group name", Modifier.heightIn(min = 48.dp), label = "Group name", onKeyboardAction = save)
    if (invalid != null) Txt(invalid, Fast.type.footnote, Fast.colors.dangerForeground)
    Pressable(
      onClick = save,
      enabled = enabled,
      fadeWhenDisabled = false,
      modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(Fast.radius.buttonShape)
        .background(if (enabled) Fast.colors.primary else Fast.colors.groupedCard),
    ) {
      Txt(action, Fast.type.footnoteMedium, if (enabled) Fast.colors.primaryForeground else Fast.colors.foregroundMuted)
    }
  }
}

@Composable
private fun GroupSheet(
  title: String,
  subtitle: String,
  access: (ThreadRef) -> GroupAccess?,
  onDismiss: () -> Unit,
  editor: @Composable (GroupWriteController) -> Unit,
) {
  val scope = rememberCoroutineScope()
  val resolve by rememberUpdatedState(access)
  val controller = remember { GroupWriteController(scope) { resolve(it) } }
  val report by controller.report.collectAsState()
  val close by rememberUpdatedState(onDismiss)
  val result = report
  LaunchedEffect(result) {
    if (result != null && !result.inFlight && result.failures.isEmpty()) close()
  }
  FastSheet(true, { if (controller.report.value?.inFlight != true) close() }) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
          Txt(title, Fast.type.title, Fast.colors.foreground)
          Txt(subtitle, Fast.type.footnote, Fast.colors.foregroundMuted, maxLines = 3)
        }
        if (result?.inFlight != true) {
          Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp), contentAlignment = Alignment.Center) {
            BarButton("Close") { if (controller.report.value?.inFlight != true) close() }
          }
        }
      }
      when {
        result == null -> editor(controller)
        result.inFlight -> Txt("Updating group…", Fast.type.body, Fast.colors.foreground)
        result.failures.isNotEmpty() -> GroupFailures(result) { controller.retryFailed(result) }
      }
    }
  }
}

@Composable
private fun GroupFailures(report: GroupReport, retry: () -> Unit) {
  val failed = report.failures
  val total = report.outcomes.size
  GroupedCard(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
    val summary = if (total == 1) "Couldn’t update this thread" else "${failed.size} of $total updates failed"
    Txt(summary, Fast.type.footnoteBold, Fast.colors.dangerForeground, Modifier.padding(16.dp))
    for ((member, reason) in failed) {
      GroupedDivider()
      Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Txt("${member.host} · ${member.title}", Fast.type.bodyMedium, Fast.colors.foreground)
        Txt(reason, Fast.type.footnote, Fast.colors.foregroundMuted)
      }
    }
  }
  FastButton("Retry failed", ButtonTone.Primary, retry, Modifier.fillMaxWidth())
}
