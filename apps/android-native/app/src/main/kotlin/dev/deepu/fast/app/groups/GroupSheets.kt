package dev.deepu.fast.app.groups

import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.groups.groupAccess
import dev.deepu.fast.core.groups.groupMembers
import dev.deepu.fast.core.groups.groupTargets
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.ThreadRef
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.SideEffect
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
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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
import dev.deepu.fast.core.groups.Group
import dev.deepu.fast.core.groups.GroupHosts
import dev.deepu.fast.core.groups.GroupMember
import dev.deepu.fast.core.groups.GroupReport
import dev.deepu.fast.core.groups.GroupTarget
import dev.deepu.fast.core.groups.GroupWriteController
import dev.deepu.fast.core.groups.groupName
import kotlinx.coroutines.cancel

@Composable
fun ThreadGroupSheet(
  thread: GroupMember,
  groups: List<GroupTarget>,
  access: GroupHosts,
  onDismiss: () -> Unit,
) = key(thread.ref) {
  GroupSheet("Thread group", thread.title, access, onDismiss) { controller ->
    val current = thread.group
    val others = remember(groups, current?.id) {
      groups.filter { it.group.id != current?.id && it.active }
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
          key(target.group.id) {
            if (index > 0) GroupedDivider()
            GroupedRow(target.group.name, subtitle = target.summary(), onClick = { controller.join(thread, target.group) })
          }
        }
      }
    }
    NameEditor("", "Create group", groups) { name, existing ->
      if (existing == null) controller.create(name, listOf(thread)) else controller.join(thread, existing)
    }
  }
}

@Composable
fun ManageGroupSheet(
  target: GroupTarget,
  access: GroupHosts,
  onDismiss: () -> Unit,
) = key(target.group.id) {
  var incomplete by remember { mutableStateOf(false) }
  var confirmation by rememberSaveable { mutableStateOf<Map<String, Long>?>(null) }
  GroupSheet(target.group.name, target.summary(), access, onDismiss) { controller ->
    if (incomplete) GroupError("Couldn’t check all members. Reconnect offline hosts. Load older settled threads and reopen the group.")
    fun stillPaired() = confirmation?.let { access.generations(target).entries.containsAll(it.entries) } == true
    if (stillPaired()) {
      Txt("Dissolve this group?", Fast.type.headline, Fast.colors.foreground)
      Txt("All threads will leave the group. Their messages and projects will stay intact.", Fast.type.body, Fast.colors.foregroundMuted)
      FastButton("Confirm dissolve", ButtonTone.Danger, {
        if (stillPaired()) incomplete = !controller.dissolve(target) else confirmation = null
      }, Modifier.fillMaxWidth())
      FastButton("Cancel", ButtonTone.Secondary, { confirmation = null }, Modifier.fillMaxWidth())
    } else {
      if (confirmation != null) SideEffect { confirmation = null }
      NameEditor(target.group.name, "Rename group") { name, _ -> incomplete = !controller.rename(target, name) }
      FastButton("Dissolve group", ButtonTone.Danger, { confirmation = access.generations(target) }, Modifier.fillMaxWidth())
    }
  }
}

@Composable
private fun GroupTarget.summary() = remember(this) {
  val count = if (members.size == 1) "1 thread" else "${members.size} threads"
  count + " · " + members.distinctBy { it.ref.environmentId }.joinToString { it.host }
}

@Composable
private fun GroupError(message: String) {
  Txt(message, Fast.type.footnote, Fast.colors.dangerForeground, Modifier.semantics {
    error(message)
    liveRegion = LiveRegionMode.Polite
  })
}

@Composable
private fun NameEditor(initial: String, action: String, groups: List<GroupTarget> = emptyList(), submit: (String, Group?) -> Unit) {
  val field = rememberTextFieldState(initial)
  val raw = field.text.toString()
  val name = groupName(raw)
  val invalid = when {
    raw.isNotEmpty() && name == null -> "Enter a group name"
    raw.trim().length > 80 -> "Use 80 characters or fewer"
    else -> null
  }
  val enabled = invalid == null && name != null && name != initial
  val existing = groups.firstOrNull { it.active && it.group.name.equals(name, ignoreCase = true) }?.group
  val save = { if (enabled) submit(name, existing) }
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Field(field, "Group name", Modifier.heightIn(min = 48.dp), label = "Group name", onKeyboardAction = save)
    if (invalid != null) GroupError(invalid)
    Pressable(
      onClick = save,
      enabled = enabled,
      fadeWhenDisabled = false,
      modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(Fast.radius.buttonShape)
        .background(if (enabled) Fast.colors.primary else Fast.colors.groupedCard),
    ) {
      Txt(if (existing == null) action else "Join group", Fast.type.footnoteMedium, if (enabled) Fast.colors.primaryForeground else Fast.colors.foregroundMuted)
    }
  }
}

@Composable
private fun GroupSheet(
  title: String,
  subtitle: String,
  access: GroupHosts,
  onDismiss: () -> Unit,
  editor: @Composable (GroupWriteController) -> Unit,
) {
  val scope = rememberCoroutineScope()
  val hosts by rememberUpdatedState(access)
  val controller = remember {
    GroupWriteController(scope, access = object : GroupHosts {
      override fun invoke(ref: ThreadRef) = hosts(ref)
      override fun latest(target: GroupTarget) = hosts.latest(target)
    })
  }
  val report by controller.report.collectAsState()
  val close by rememberUpdatedState(onDismiss)
  val result = report
  LaunchedEffect(result) {
    if (result != null && !result.inFlight && result.failures.isEmpty()) close()
  }
  val dismiss = {
    scope.cancel()
    close()
  }
  FastSheet(true, dismiss) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
          Txt(title, Fast.type.title, Fast.colors.foreground)
          Txt(subtitle, Fast.type.footnote, Fast.colors.foregroundMuted, maxLines = 3)
        }
        Pressable(dismiss, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
          Txt(if (result?.inFlight == true) "Cancel" else "Close", Fast.type.footnoteBold, Fast.colors.primaryText)
        }
      }
      when {
        result == null -> editor(controller)
        result.inFlight -> {
          Txt("Updating group…", Fast.type.body, Fast.colors.foreground, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
          Txt("Updates already sent may still apply.", Fast.type.footnote, Fast.colors.foregroundMuted)
        }
        result.failures.isNotEmpty() -> GroupFailures(result) { controller.retryFailed(result) }
      }
    }
  }
}

@Composable
private fun GroupFailures(report: GroupReport, retry: () -> Unit) {
  val failed = report.failures
  val total = report.outcomes.size
  val summary = if (total == 1) "Couldn’t update this thread" else "${failed.size} of $total updates failed"
  GroupedCard(Modifier.semantics {
    error(summary)
    liveRegion = LiveRegionMode.Polite
  }) {
    Txt(summary, Fast.type.footnoteBold, Fast.colors.dangerForeground, Modifier.padding(16.dp))
    for ((member, reason) in failed) key(member.ref) {
      GroupedDivider()
      Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Txt("${member.host} · ${member.title}", Fast.type.bodyMedium, Fast.colors.foreground)
        Txt(reason, Fast.type.footnote, Fast.colors.foregroundMuted)
      }
    }
  }
  FastButton("Retry failed", ButtonTone.Primary, retry, Modifier.fillMaxWidth())
}

@Composable
internal fun GroupDestination(core: T3Core, ref: ThreadRef, dismiss: () -> Unit) {
  val members = remember(core, ref) { core.groupMembers(ref) }
  val thread = members.find { it.ref == ref }
  if (thread == null) androidx.compose.runtime.LaunchedEffect(ref) { dismiss() }
  else ThreadGroupSheet(thread, remember(members) { groupTargets(members) }, remember(core) { core.groupAccess() }, dismiss)
}

@Composable
internal fun NewGroupSheet(core: T3Core, members: List<GroupMember>, dismiss: () -> Unit) {
  var selected by remember { mutableStateOf(emptySet<ThreadRef>()) }
  GroupSheet("New group", "Choose chats to include", remember(core) { core.groupAccess() }, dismiss) { controller ->
    if (selected.isNotEmpty()) NameEditor("", "Create group") { name, _ ->
      controller.create(name, members.filter { it.ref in selected })
    }
    if (members.isEmpty()) Txt("No available chats", Fast.type.body, Fast.colors.foregroundMuted)
    GroupedCard {
      for (member in members) key(member.ref) {
        GroupedRow(member.title, subtitle = member.host, trailing = {
          Icon(if (member.ref in selected) Glyphs.CheckCircle else Glyphs.Circle, Fast.colors.icon, 20.dp)
        }) {
          selected = if (member.ref in selected) selected - member.ref else selected + member.ref
        }
      }
    }
  }
}
