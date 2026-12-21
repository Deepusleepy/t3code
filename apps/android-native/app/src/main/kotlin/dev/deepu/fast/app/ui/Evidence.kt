package dev.deepu.fast.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.thread.Reading
import dev.deepu.fast.app.thread.TranscriptActions
import dev.deepu.fast.core.evidence.BodySection
import dev.deepu.fast.core.evidence.Cut
import dev.deepu.fast.core.evidence.EvidenceHandle
import dev.deepu.fast.core.evidence.EvidenceModel
import dev.deepu.fast.core.evidence.EvidenceState
import dev.deepu.fast.core.evidence.LineTone
import dev.deepu.fast.core.evidence.SectionKind
import dev.deepu.fast.core.evidence.TextLines
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.present.WorkEntry

private const val INLINE_LINES = 16
private const val INLINE_LINE_CHARS = 240

private class OpenEvidence(val handle: EvidenceHandle?) : RememberObserver {
  override fun onRemembered() = Unit

  override fun onForgotten() {
    handle?.close()
  }

  override fun onAbandoned() {
    handle?.close()
  }
}

/** The body behind an open work entry: what the phone holds at once, the rest as the host answers. */
@Composable
fun Evidence(entry: WorkEntry, ref: EvidenceRef, title: String, actions: TranscriptActions) {
  val handle = remember(actions, entry.itemId) { OpenEvidence(actions.evidence(entry)) }.handle
  if (handle == null) {
    Note("This host is no longer connected here.")
    return
  }
  LaunchedEffect(handle, ref) { handle.follow(ref) }
  val model by handle.model.collectAsState()
  val theme = Fast.theme
  val context = LocalContext.current
  val sections = model.body?.sections.orEmpty()
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit)) {
    for (section in sections) EvidenceSection(section, ref, title, actions)
    model.body?.viewedImage?.let { Note("Viewed image: $it") }
    EvidenceWords.status(ref, model)?.let { Note(it, if (model.state == EvidenceState.Failed) theme.colors.dangerForeground else theme.colors.foregroundMuted) }
    Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 4)) {
      if (model.body?.isEmpty == false) Act("Copy") { model.body?.let { copyToClipboard(context, it.copyText()) } }
      EvidenceWords.again(ref, model)?.let { Act(it, handle::retry) }
    }
  }
}

@Composable
private fun EvidenceSection(section: BodySection, ref: EvidenceRef, title: String, actions: TranscriptActions) {
  val theme = Fast.theme
  val colors = theme.colors
  val lines = section.lines
  if (lines.count == 0) return
  val fromEnd = section.kind == SectionKind.Output && ref.kind == EvidenceKind.Command
  val shown = minOf(lines.count, INLINE_LINES)
  val from = if (fromEnd) lines.count - shown else 0
  if (section.cut == Cut.Earlier) Note("Earlier output not shown")
  val text = remember(section, colors) { lines.window(from, from + shown, colors) }
  val color = if (section.kind == SectionKind.Error) colors.dangerForeground else if (section.kind == SectionKind.Input) colors.foregroundMuted else colors.foreground
  BasicText(text, style = theme.type.captionMono, color = { color })
  val cut = EvidenceWords.cut(section)
  val clipped = remember(section) { shown < lines.count || (from until from + shown).any { lines.startOf(it + 1) - lines.startOf(it) > INLINE_LINE_CHARS + 1 } }
  if (clipped) {
    Act(if (shown < lines.count) "Show all ${"%,d".format(lines.count)} lines" else "Show full lines") {
      actions.onRead(Reading(title, listOfNotNull(EvidenceWords.name(section.kind), cut).joinToString(" · "), lines, mono = true, fromEnd = fromEnd))
    }
  }
  if (cut != null && section.cut == Cut.Host) Note(cut)
}

@Composable
private fun Note(text: String, color: Color = Fast.colors.foregroundMuted) = Txt(text, Fast.type.caption, color)

@Composable
private fun Act(label: String, onClick: () -> Unit) {
  val space = Fast.space.unit
  Txt(label, Fast.type.labelMedium, Fast.colors.primaryText, Modifier.tap(onClick = onClick).padding(vertical = space), maxLines = 1)
}

internal object EvidenceWords {
  fun name(kind: SectionKind): String =
    when (kind) {
      SectionKind.Output -> "Output"
      SectionKind.Patch -> "Changes"
      SectionKind.Results -> "Results"
      SectionKind.Input -> "Input"
      SectionKind.Error -> "Error"
    }

  private fun noun(kind: EvidenceKind): String =
    when (kind) {
      EvidenceKind.Command, EvidenceKind.Tool -> "output"
      EvidenceKind.FileChange -> "changes"
      EvidenceKind.FileSearch, EvidenceKind.WebSearch -> "results"
    }

  fun cut(section: BodySection): String? =
    when (section.cut) {
      Cut.None -> null
      Cut.Host -> if (section.kind == SectionKind.Input) "Input shortened by the host" else "Cut short by the host, too long to send"
      Cut.Earlier -> "Earlier output not shown"
    }

  /** What the body alone does not say, or null. */
  fun status(ref: EvidenceRef, model: EvidenceModel): String? {
    val noun = noun(ref.kind)
    val answered = model.body?.sections?.any { it.kind != SectionKind.Input } == true || model.body?.viewedImage != null
    return when (model.state) {
      EvidenceState.Loading -> if (answered) null else "Loading $noun…"
      EvidenceState.Live -> if (answered) "Running…" else "Running. No output yet."
      EvidenceState.Offline -> "The host is offline. ${noun.replaceFirstChar(Char::uppercase)} can load once it is back."
      EvidenceState.Failed -> listOfNotNull("Couldn't load $noun.", model.message).joinToString(" ")
      EvidenceState.Gone -> "${noun.replaceFirstChar(Char::uppercase)} no longer on the host."
      EvidenceState.NotPermitted -> "This device may not read $noun from the host."
      EvidenceState.Ready ->
        when {
          answered -> null
          ref.running -> "Running. No $noun yet."
          ref.kind == EvidenceKind.FileChange -> "No patch was recorded."
          else -> "No $noun."
        }
    }
  }

  fun again(ref: EvidenceRef, model: EvidenceModel): String? =
    when (model.state) {
      EvidenceState.Offline, EvidenceState.Failed -> "Retry"
      EvidenceState.Ready -> if (ref.running && ref.fetches) "Refresh" else null
      else -> null
    }
}

private fun FastColors.of(tone: LineTone): Color? =
  when (tone) {
    LineTone.Plain -> null
    LineTone.Added -> statusEmerald
    LineTone.Removed -> statusRose
    LineTone.Hunk -> statusSky
    LineTone.Heading -> null
    LineTone.Muted -> foregroundMuted
  }

/** The text in `[from, to)` with its lines colored by tone. */
fun TextLines.toned(from: Int, to: Int, colors: FastColors): AnnotatedString {
  val text = text.substring(from, to)
  if (!toned || text.isEmpty()) return AnnotatedString(text)
  val out = AnnotatedString.Builder(text)
  var line = lineAt(from)
  while (line < count && startOf(line) < to) {
    colors.of(tone(line))?.let { out.addStyle(SpanStyle(color = it), maxOf(startOf(line), from) - from, minOf(startOf(line + 1), to) - from) }
    line++
  }
  return out.toAnnotatedString()
}

/** Lines `[from, to)` for a glance, long lines clipped. */
private fun TextLines.window(from: Int, to: Int, colors: FastColors): AnnotatedString {
  val out = AnnotatedString.Builder()
  for (index in from until to) {
    if (index > from) out.append('\n')
    val start = out.length
    val length = startOf(index + 1) - startOf(index)
    if (length > INLINE_LINE_CHARS + 1) out.append(text, startOf(index), startOf(index) + INLINE_LINE_CHARS).append('…') else out.append(line(index))
    colors.of(tone(index))?.let { out.addStyle(SpanStyle(color = it), start, out.length) }
  }
  return out.toAnnotatedString()
}
