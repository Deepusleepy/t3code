package dev.deepu.fast.app.views

import androidx.compose.foundation.border
import dev.deepu.fast.app.settings.DetailSheet

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import dev.deepu.fast.app.ui.ValueField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import dev.deepu.fast.app.design.FastPressFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.issues.IssueFilter
import dev.deepu.fast.core.pulls.PullSearch
import dev.deepu.fast.core.views.*
import java.util.UUID

@Composable
@NonRestartableComposable
fun SavedViewsBar(currentScope: PullSearch, onApply: (PullSearch) -> Unit, modifier: Modifier = Modifier) {
  ViewsBar(ViewScope.PullRequest(currentScope), modifier) { onApply((it as ViewScope.PullRequest).filter) }
}

@Composable
@NonRestartableComposable
fun SavedViewsBar(currentScope: IssueFilter, onApply: (IssueFilter) -> Unit, modifier: Modifier = Modifier) {
  ViewsBar(ViewScope.Issue(currentScope), modifier) { onApply((it as ViewScope.Issue).filter) }
}

internal val LocalCloseViews = compositionLocalOf<(() -> Unit)?> { null }

private enum class Editor { Save, Manage, Rename, Delete }

@Composable
private fun ViewsBar(current: ViewScope, modifier: Modifier, apply: (ViewScope) -> Unit) {
  val app = LocalContext.current.applicationContext
  val prefs = remember(app) { SavedViewsPrefs.get(app) }
  val store by prefs.state.collectAsStateWithLifecycle()
  val issues = current is ViewScope.Issue
  val views = remember(store, issues) { store.forScope(current) }
  var selectedId by rememberSaveable(issues) { mutableStateOf<String?>(null) }
  var managedId by remember(issues) { mutableStateOf<String?>(null) }
  val normalized = remember(current) { current.normalized() }
  val active = remember(views, selectedId, normalized) {
    views.find { it.id == selectedId } ?: views.find { it.scope == normalized }
  }
  val managed = remember(views, managedId) { views.find { it.id == managedId } }
  val modified = active != null && active.scope != normalized
  var editor by remember(issues) { mutableStateOf<Editor?>(null) }
  val displayed = editor
  var rejected by remember(displayed) { mutableStateOf(false) }
  fun manage(view: SavedView) {
    managedId = view.id
    editor = Editor.Manage
  }
  val chips = @Composable {
    if (views.isEmpty()) {
      Row(modifier.fillMaxWidth().padding(horizontal = Fast.space.gutter)) {
        ViewChip("＋ Save view", false, { editor = Editor.Save })
      }
    } else LazyRow(
      modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = Fast.space.gutter),
      horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
      item("save", "save") { ViewChip("＋ Save view", false, { editor = Editor.Save }) }
      if (active != null) item("manage", "manage") {
        IconButton(Glyphs.Dots, "Manage saved view", { manage(active) })
      }
      items(views, key = { "view:${it.id}" }, contentType = { "view" }) { view ->
        val focused = active?.id == view.id
        ViewChip(if (focused && modified) "${view.name} *" else view.name, focused && !modified, {
          selectedId = view.id
          apply(view.scope)
        }, {
          manage(view)
        })
      }
    }
  }
  val close = LocalCloseViews.current
  if (close == null) chips()
  if (editor == null) {
    if (close != null) DetailSheet("Views", close) { chips() }
    return
  }
  DetailSheet("Saved view", { editor = null }) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Fast.space.gutter).padding(bottom = 16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp)) {
      when (displayed) {
        Editor.Save, Editor.Rename -> {
          val existing = if (displayed == Editor.Rename) managed ?: return@DetailSheet else null
          var name by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
          val error = store.nameError(name, current, existing?.id)
          Txt(if (existing == null) "Save current view" else "Rename view", Fast.type.bodyBold, Fast.colors.foreground)
          ValueField(
            name, { name = it; rejected = false }, Modifier.fillMaxWidth().heightIn(min = 48.dp)
              .background(Fast.colors.choice, Fast.radius.fieldShape).border(Fast.size.hairline, Fast.colors.border, Fast.radius.fieldShape).padding(12.dp)
              .semantics { contentDescription = "View name" },
            textStyle = Fast.type.body.copy(color = Fast.colors.foreground),
            cursorBrush = SolidColor(Fast.colors.primaryText),
            decorator = { inner ->
              Box {
                if (name.isEmpty()) Txt("View name", Fast.type.body, Fast.colors.foregroundMuted)
                inner()
              }
            },
          )
          if (error != null && name.isNotEmpty()) Txt(error, Fast.type.footnote, Fast.colors.foreground)
          FastButton("Save", ButtonTone.Primary, {
            if (existing == null) {
              val id = UUID.randomUUID().toString()
              rejected = !prefs.save(id, name, normalized)
              if (!rejected) selectedId = id
            } else {
              rejected = !prefs.rename(existing, name)
            }
            if (!rejected) editor = null
          }, Modifier.fillMaxWidth(), enabled = error == null)
        }
        Editor.Manage -> if (managed != null) {
          Txt(managed.name, Fast.type.bodyBold, Fast.colors.foreground)
          if (managed.id == active?.id && modified) FastMenuItem("Update saved view") {
            rejected = !prefs.replace(managed, normalized)
            if (!rejected) editor = null
          }
          FastMenuItem("Rename view") { editor = Editor.Rename }
          FastMenuItem("Delete view") { editor = Editor.Delete }
        }
        Editor.Delete -> if (managed != null) {
          Txt("Delete “${managed.name}”?", Fast.type.bodyBold, Fast.colors.foreground)
          FastButton("Delete", ButtonTone.Danger, {
            prefs.update { it.delete(managed.id) }
            if (selectedId == managed.id) selectedId = null
            editor = null
          }, Modifier.fillMaxWidth())
        }
        null -> Unit
      }
      if (rejected) Txt("Shorten the filters or delete a saved view to make room.", Fast.type.footnote, Fast.colors.foreground)
    }
  }
}

@Composable
@NonRestartableComposable
private fun ViewChip(text: String, active: Boolean, click: () -> Unit, manage: (() -> Unit)? = null) {
  Box(
    Modifier.widthIn(max = 220.dp).heightIn(min = 48.dp).padding(vertical = 5.dp).clip(CircleShape)
      .background(if (active) Fast.colors.primary.copy(alpha = .16f) else Fast.colors.choice)
      .semantics { selected = active }
      .pressTarget(FastPressFeedback.Outline, true, click, manage, if (manage == null) null else "Manage saved view")
      .padding(horizontal = 10.dp, vertical = 7.dp),
    contentAlignment = Alignment.Center,
  ) {
    Txt(text, if (active) Fast.type.footnoteMedium else Fast.type.footnote, Fast.colors.foreground, maxLines = 1)
  }
}
