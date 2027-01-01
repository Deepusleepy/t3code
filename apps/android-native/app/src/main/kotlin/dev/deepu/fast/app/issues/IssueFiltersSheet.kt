package dev.deepu.fast.app.issues

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.issues.*

internal val Involvement.title get() = if (this == Involvement.Authored) "Created" else name

private enum class Picker { Labels, Assignee }

@Composable
internal fun IssueFiltersSheet(filter: IssueFilter, pages: List<IssuePage>, apply: (IssueFilter) -> Unit, close: () -> Unit, scope: @Composable (IssueFilter, (IssueFilter) -> Unit) -> Unit) {
  var draft by remember { mutableStateOf(filter) }
  var picker by remember { mutableStateOf<Picker?>(null) }
  fun cancel() {
    if (picker == null) close() else picker = null
  }
  FastSheet(true, ::cancel) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Fast.space.gutter).padding(bottom = 12.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(picker?.name ?: "Issue filters", Fast.type.bodyBold, Fast.colors.foreground, Modifier.weight(1f))
        Pressable(::cancel, Modifier.heightIn(min = 48.dp)) { Txt("Cancel", Fast.type.footnoteBold, Fast.colors.primaryText) }
      }
      val field = picker
      if (field != null) {
        FilterPicker(field, draft, pages, { draft = it }, { picker = null })
      } else {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
          scope(draft) { draft = it }
          Txt("Involvement", Fast.type.footnoteMedium, Fast.colors.foregroundMuted)
          Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Involvement.entries.forEach { value ->
              Choice(value.title, draft.involvement == value) { draft = draft.copy(involvement = value) }
            }
          }
          FastMenuItem("Labels" + if (draft.labels.isEmpty()) "" else " · ${draft.labels.joinToString()}") { picker = Picker.Labels }
          FastMenuItem(draft.assignee?.let { "Assignee · @$it" } ?: "Assignee") { picker = Picker.Assignee }
          Txt("Sort by", Fast.type.footnoteMedium, Fast.colors.foregroundMuted)
          Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IssueSort.entries.forEach { sort ->
              Choice(sort.name, draft.sort == sort) { draft = draft.copy(sort = sort) }
            }
          }
          if (draft.sort == IssueSort.Comments) Txt("Most comments first among loaded issues.", Fast.type.footnote, Fast.colors.foregroundMuted)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          FastButton("Reset", ButtonTone.Secondary, {
            draft = draft.copy(labels = emptySet(), assignee = null, involvement = Involvement.All, sort = IssueSort.Updated)
          }, Modifier.weight(1f))
          FastButton("Apply filters", ButtonTone.Primary, { apply(draft) }, Modifier.weight(1f))
        }
      }
    }
  }
}

@Composable
private fun ColumnScope.FilterPicker(
  field: Picker, draft: IssueFilter, pages: List<IssuePage>, update: (IssueFilter) -> Unit, done: () -> Unit,
) {
  val labels = field == Picker.Labels
  var input by remember { mutableStateOf("") }
  val known = remember(pages, field, draft.projectId, draft.project) {
    pages.flatMap { it.entries }.filter {
      (draft.projectId == null || it.ref.projectId == draft.projectId) &&
        (draft.project == null || it.ref.scope.canonical == draft.project?.canonical)
    }.flatMap { row -> if (labels) row.labels.map { it.name } else row.assignees.map { it.actor.login } }
      .filter { it.isNotBlank() && it.length <= if (labels) 200 else 320 }
      .distinctBy { it.lowercase() }.sortedBy { it.lowercase() }
  }
  val selected = if (labels) draft.labels else setOfNotNull(draft.assignee)
  val choices = remember(known, selected, input) {
    val query = input.trim().let { if (labels) it else it.removePrefix("@").trim() }
    val matching = (selected + known).filter { it.contains(query, true) }.distinctBy { it.lowercase() }
    if (query.isBlank() || matching.any { it.equals(query, true) }) matching else listOf(query) + matching
  }
  IssueField(input, if (labels) "Find or enter a label" else "Find or enter a login",
    Modifier.fillMaxWidth().background(Fast.colors.groupedCard, Fast.radius.fieldShape)) {
    input = it.take(if (labels) 200 else 320)
  }
  LazyColumn(Modifier.weight(1f, fill = false)) {
    item("clear", "clear") {
      FastMenuItem(if (labels) "All labels" else "Anyone", selected.isEmpty()) {
        update(if (labels) draft.copy(labels = emptySet()) else draft.copy(assignee = null))
        done()
      }
    }
    items(choices, key = { "choice:$it" }, contentType = { "choice" }) { option ->
      val active = option in selected
      FastMenuItem(if (labels) option else "@$option", active, !labels || active || selected.size < 20) {
        if (labels) {
          update(draft.copy(labels = if (active) selected - option else selected + option))
          input = ""
        } else {
          update(draft.copy(assignee = option))
          done()
        }
      }
    }
  }
  FastButton("Done", ButtonTone.Primary, done, Modifier.fillMaxWidth())
}
