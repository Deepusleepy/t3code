package dev.deepu.fast.app.issues

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.issues.*
import kotlinx.coroutines.delay

@Composable
internal fun IssueEditor(editor: Editor, view: IssueView, detail: IssueDetail, store: IssuesStore, dismiss: () -> Unit) {
  val original = remember(view.ref, editor) { detail }
  var titleEdited by rememberSaveable(view.ref, editor) { mutableStateOf<String?>(null) }
  var descriptionEdited by rememberSaveable(view.ref, editor) { mutableStateOf<String?>(null) }
  var publicBody by rememberSaveable(view.ref, editor) { mutableStateOf("") }
  var publicReply by rememberSaveable(view.ref, editor) { mutableStateOf(false) }
  val audiences = rememberSaveable(view.ref, editor) { detail.commentAudiences }
  val saving = IssueSection.Write in view.loading
  FastSheet(true, { if (!saving) dismiss() }) {
    Column(Modifier.padding(horizontal = Fast.space.gutter).padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        val title = when (editor) {
          Editor.Edit -> "Edit issue"
          Editor.State -> "Change state"
          Editor.Comment -> "Add comment"
          else -> editor.name
        }
        Txt(title, Fast.type.bodyBold, Fast.colors.foreground, Modifier.weight(1f))
        if (saving) SteppedShimmer("Saving…", Fast.type.footnote) else Pressable(dismiss, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
          Txt("Cancel", Fast.type.footnoteBold, Fast.colors.primaryText)
        }
      }
      if (!view.online) Notice("Reconnecting… Your draft is still here.")
      else if (!view.canWrite && !view.busy) Notice("Can’t confirm write access. Refresh the issue to try again.")
      view.problems[IssueSection.Write]?.let { Notice(it.words()) }
      if (view.unconfirmed || view.online && !view.canWrite) {
        FastButton("Refresh issue", ButtonTone.Secondary, store::refreshDetail, Modifier.fillMaxWidth(), !view.busy)
      }
      when (editor) {
        Editor.Edit, Editor.Comment -> {
          val edit = editor == Editor.Edit
          val allowed = view.allows(if (edit) "edit" else "comment") && (edit || detail.commentAudiences == audiences)
          var titleSpacing by remember(detail.entry.title) { mutableStateOf<String?>(null) }
          val title = titleEdited ?: titleSpacing ?: detail.entry.title
          val body = if (publicReply) publicBody else descriptionEdited ?: if (edit) detail.body else ""
          Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val field = Modifier.fillMaxWidth().background(Fast.colors.groupedCard, Fast.radius.fieldShape)
            if (edit) {
              IssueField(title, "Title", field) { value ->
                if (!saving && value.length <= ISSUE_TITLE_LIMIT) {
                  titleEdited = value.takeUnless { it.trim() == detail.entry.title.trim() }
                  titleSpacing = value.takeIf { titleEdited == null }
                }
              }
            } else if (audiences) {
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice("Internal note", !publicReply) { if (!saving) publicReply = false }
                Choice("Public reply", publicReply) { if (!saving) publicReply = true }
              }
            }
            IssueField(body, if (edit) "Description" else "Write a comment", field.heightIn(min = 116.dp), 9) { value ->
              if (!saving && value.length <= ISSUE_BODY_LIMIT) {
                if (publicReply) publicBody = value
                else descriptionEdited = value.takeUnless { edit && it == detail.body }
              }
            }
          }
          val changed = if (edit) title.isNotBlank() && (title.trim() != detail.entry.title.trim() || body != detail.body) else body.isNotBlank()
          FastButton(if (edit) "Save changes" else "Post comment", ButtonTone.Primary, {
            store.submit(if (edit) IssueChange.Edit(titleEdited, descriptionEdited) else IssueChange.Comment(body, publicReply))
          }, Modifier.fillMaxWidth(), changed && allowed && !view.busy && !view.unconfirmed)
        }
        Editor.State -> LazyColumn {
          items(original.states.distinctBy { it.name }, key = { it.name }, contentType = { "state" }) { state ->
            val active = state.name == original.entry.state.name
            FastMenuItem(state.name, active, enabled = view.canWrite && !active && !view.busy && !view.unconfirmed) { store.submit(IssueChange.Move(state)) }
          }
        }
        Editor.Assignees, Editor.Labels -> Picker(editor == Editor.Assignees, original, view, store)
      }
    }
  }
}

@Composable
private fun ColumnScope.Picker(people: Boolean, detail: IssueDetail, view: IssueView, store: IssuesStore) {
  val entry = detail.entry
  var current by remember { mutableStateOf(entry.assignees) }
  var assignees by remember { mutableStateOf(current) }
  var labels by remember { mutableStateOf(entry.labels) }
  var query by remember { mutableStateOf("") }
  val candidates = view.candidates
  val loading = IssueSection.Candidates in view.loading
  val tracker = view.ref.scope.tracker
  fun displayLogin(person: Assignee) = (tracker == "jira" || tracker == "azure-devops") &&
    person.actor.login == person.actor.name?.trim()
  fun displayOnly(person: Assignee) = person.id == person.actor.login && displayLogin(person)
  fun personKey(person: Assignee) = if (displayOnly(person)) "display:${person.id}" else "person:${person.id}"
  LaunchedEffect(candidates) {
    if (people && candidates != null) {
      val byId = candidates.assignees.associateBy { it.id }
      val byLogin = candidates.assignees.groupBy { it.actor.login.lowercase() }
      fun resolve(person: Assignee): Assignee {
        if (displayOnly(person)) return person
        byId[person.id]?.let { return it }
        val login = person.actor.login
        if (person.id != login) return person
        return byLogin[login.lowercase()]?.singleOrNull()?.takeUnless(::displayLogin) ?: person
      }
      current = current.map(::resolve)
      assignees = assignees.map(::resolve)
    }
  }
  val saving = !view.canWrite || view.busy || view.unconfirmed
  val searchable = people && candidates?.assigneeSearch == true
  LaunchedEffect(query, searchable) {
    if (searchable && query != view.candidateQuery) {
      delay(300)
      store.candidates(query)
    }
  }
  IssueField(query, if (people) "Find people" else "Find labels",
    Modifier.fillMaxWidth().background(Fast.colors.groupedCard, Fast.radius.fieldShape)) { query = it.take(320) }
  if (loading) SteppedShimmer("Loading choices…", Fast.type.footnote)
  view.problems[IssueSection.Candidates]?.let {
    Notice(it.words())
    FastButton("Try again", ButtonTone.Secondary, { store.candidates(query) }, Modifier.fillMaxWidth())
  }
  if (candidates != null) {
    val users = remember(candidates, assignees, current, query, view.candidateQuery) {
      val matches = if (searchable && view.candidateQuery == query) candidates.assignees.mapTo(mutableSetOf()) { it.id } else emptySet()
      (candidates.assignees + assignees + current).distinctBy(::personKey)
        .filter { it.actor.login.contains(query, true) || it.actor.name?.contains(query, true) == true || it.id in matches }
    }
    val options = remember(candidates, query) {
      (candidates.labels + entry.labels).distinctBy { it.name }.filter { it.name.contains(query, true) }
    }
    LazyColumn(Modifier.weight(1f, fill = false)) {
      if (people) {
        items(users, key = ::personKey, contentType = { "person" }) { user ->
          val selected = assignees.any { personKey(it) == personKey(user) }
          val single = view.ref.singleAssignee
          FastMenuItem("@${user.actor.login}", selected, !saving && (single || selected || assignees.size < 25)) {
            assignees = when {
              selected -> assignees.filterNot { personKey(it) == personKey(user) }
              single -> listOf(user)
              else -> assignees + user
            }
          }
        }
      } else {
        items(options, key = { "label:${it.name}" }, contentType = { "label" }) { label ->
          val selected = labels.any { it.name == label.name }
          FastMenuItem(label.name, selected, !saving && (selected || labels.size < 50)) {
            labels = if (selected) labels.filterNot { it.name == label.name } else labels + label
          }
        }
      }
      if (!loading && (if (people) users.isEmpty() else options.isEmpty())) item("empty", "notice") { Notice("No matches") }
      if (candidates.truncated) item("truncated", "notice") { Notice("Some choices aren’t shown.") }
    }
  }
  val changed = if (people) assignees.map(::personKey).toSet() != current.map(::personKey).toSet()
    else labels.map { it.name }.toSet() != entry.labels.map { it.name }.toSet()
  FastButton("Save changes", ButtonTone.Primary, {
    store.submit(if (people) IssueChange.Assign(assignees) else IssueChange.Labels(labels))
  }, Modifier.fillMaxWidth(), changed && !saving)
}
