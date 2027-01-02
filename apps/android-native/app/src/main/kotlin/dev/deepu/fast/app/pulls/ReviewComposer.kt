package dev.deepu.fast.app.pulls

import dev.deepu.fast.app.settings.DetailSheet

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import dev.deepu.fast.app.ui.ValueField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import dev.deepu.fast.app.projects.SheetButton
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.pulls.*

internal fun LazyListScope.reviewActions(store: PullRequestsStore, view: PullRequestView) {
  val access = view.access
  if (!access.comment && access.verdicts.isEmpty()) return
  item("compose", contentType = "compose") {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      if (access.comment) FastButton("Add comment", ButtonTone.Secondary, { store.compose(PullWrite.Comment) },
        Modifier.weight(1f), !view.writing)
      val verdict = access.verdicts.firstOrNull()
      if (verdict != null) ReviewButton(store, view, verdict, Modifier.weight(1f))
    }
  }
}

@Composable
@NonRestartableComposable
internal fun ReviewButton(store: PullRequestsStore, view: PullRequestView, verdict: Verdict, modifier: Modifier) {
  val comments = view.inlineComments
  FastButton(if (comments.isEmpty()) "Review" else "Review (${comments.size})", ButtonTone.Secondary, {
    store.compose(PullWrite.Review(verdict, view.detail?.headSha, comments))
  }, modifier, !view.writing)
}

@Composable
@NonRestartableComposable
internal fun PullTextField(label: String, text: String, change: (String) -> Unit, enabled: Boolean = true) {
  ValueField(
    text, change, Modifier.fillMaxWidth().background(Fast.colors.choice, Fast.radius.fieldShape).border(1.dp, Fast.colors.border, Fast.radius.fieldShape)
      .padding(12.dp).semantics { contentDescription = label },
    enabled = enabled, minLines = 3, maxLines = 7,
    textStyle = Fast.type.body.copy(color = Fast.colors.foreground), cursorBrush = SolidColor(Fast.colors.primaryText),
  )
}

@Composable
@NonRestartableComposable
internal fun TargetSummary(target: PullTarget) {
  val key = target.ref.key
  Txt("${key.repository} #${key.number}", Fast.type.titleBold, Fast.colors.foreground)
  Txt("${target.headBranch} → ${target.baseBranch}", Fast.type.footnoteMono, Fast.colors.foreground)
  val viewer = target.viewer?.let { "@$it · " }.orEmpty()
  Txt("$viewer${key.host} · ${target.headSha.take(10)}", Fast.type.footnote, Fast.colors.foregroundMuted)
}

internal fun PullRequestProblem.writeMessage() = if (this == PullRequestProblem.Failed)
  "Couldn’t save. Refresh before trying again." else words()

@Composable
@NonRestartableComposable
internal fun WriteBanner(message: String) {
  Banner(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

private val Verdict.label get() = if (this == Verdict.RequestChanges) "Request changes" else name

@Composable
internal fun ReviewComposer(store: PullRequestsStore, view: PullRequestView, refresh: () -> Unit) {
  val draft = view.draft ?: return
  val title = when (draft) {
    PullWrite.Comment -> "Post comment"
    is PullWrite.Reply -> "Post reply"
    is PullWrite.Review -> "Submit review"
    else -> return
  }
  var body by rememberSaveable(view.ref.environment.value, view.ref.projectId.value, view.ref.key.canonical, view.draftTarget) {
    mutableStateOf(view.body)
  }
  val pullsModel = LocalPullsModel.current ?: LocalView.current.findViewTreeViewModelStoreOwner()?.let {
    remember(it) { ViewModelProvider(it)[PullsModel::class.java] }
  }
  fun sync() {
    val current = store.state.value.selected ?: return
    if (current.draftTarget == view.draftTarget && current.body != body) store.edit(body)
  }
  DisposableEffect(store, pullsModel, view.draftTarget) {
    val flusher = { sync() }
    pullsModel?.flushDraft = flusher
    onDispose {
      sync()
      if (pullsModel?.flushDraft === flusher) pullsModel.flushDraft = null
    }
  }
  val close = {
    sync()
    store.compose(null)
  }
  DetailSheet("Review pull request", close) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)) {
      view.draftTarget?.let { TargetSummary(it) }
      if (draft is PullWrite.Reply) {
        val thread = remember(view.activity, draft.thread) { view.activity?.thread(draft.thread) }
        if (thread != null) Heading(thread.heading())
      }
      if (draft is PullWrite.Review) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          view.access.verdicts.forEach { verdict ->
            Pill(verdict.label, draft.verdict == verdict) {
              store.compose(draft.copy(verdict = verdict))
            }
          }
        }
      }
      if (draft is PullWrite.Review && draft.comments.isNotEmpty()) {
        Heading("Inline comments · ${draft.comments.size}")
        draft.comments.forEach {
          Txt(it.anchor.label, Fast.type.footnoteMono, Fast.colors.foregroundMuted)
          Txt(it.body, Fast.type.body, Fast.colors.foreground, maxLines = 3)
        }
      }
      val optional = draft is PullWrite.Review && (draft.verdict == Verdict.Approve || draft.comments.isNotEmpty())
      Txt(if (optional) "Message (optional)" else "Message", Fast.type.footnoteMedium, Fast.colors.foreground)
      PullTextField("Message", body, { if (it.length <= 65536) body = it }, !view.writing)
      val allowed = remember(draft, view.detail, view.activity, view.access) { draft.allowed(view) }
      val refreshing = PullRequestSection.Detail in view.loading || PullRequestSection.Activity in view.loading
      if (view.target != view.draftTarget && !refreshing) {
        WriteBanner("This draft belongs to an earlier head or account. Cancel and review the latest changes.")
      } else if (!allowed && !refreshing) {
        val issue = view.problems[PullRequestSection.Detail] ?: view.problems[PullRequestSection.Activity]
        WriteBanner(issue?.words() ?: "This review has changed. Check the latest details before posting.")
      }
      if (view.draftStatus == DraftStatus.AlreadyPosted) WriteBanner("Already posted. Your edits are still here.")
      view.writeError?.let { WriteBanner(it.writeMessage()) }
      if (!allowed || view.needsRefresh) {
        SheetButton(if (refreshing) "Refreshing…" else "Refresh", { sync(); refresh() }, ButtonTone.Secondary,
          enabled = !refreshing && !view.writing)
      }
      SheetButton(if (view.writing) "Sending…" else title, {
        sync()
        store.write(view.ref, draft, body)
      },
        enabled = allowed && !view.needsRefresh && !view.writing && draft.validBody(body))
      if (view.writeError == PullRequestProblem.Unconfirmed) SheetButton("View PR", close, ButtonTone.Secondary, !view.writing)
    }
  }
}
