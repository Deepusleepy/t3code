package dev.deepu.fast.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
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
import dev.deepu.fast.core.evidence.GLANCE_LINES
import dev.deepu.fast.core.evidence.GLANCE_LINE_CHARS
import dev.deepu.fast.core.evidence.LineTone
import dev.deepu.fast.core.evidence.SectionKind
import dev.deepu.fast.core.evidence.TextLines
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.present.WorkEntry
import kotlinx.coroutines.launch

private class OpenEvidence(val handle: EvidenceHandle?) : RememberObserver {
  private var onScreen = false
  private var covered = false

  init {
    tell()
  }

  fun placed(at: LayoutCoordinates) {
    onScreen = at.size.height == 0 || !at.boundsInWindow().isEmpty
    tell()
  }

  fun covered(covered: Boolean) {
    this.covered = covered
    tell()
  }

  private fun tell() {
    handle?.watch(onScreen && !covered)
  }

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
  val opened = remember(actions, entry.itemId) { OpenEvidence(actions.evidence(entry)) }
  val handle = opened.handle
  if (handle == null) {
    Note("This host is no longer connected here.")
    return
  }
  val covered = actions.covered()
  SideEffect { opened.covered(covered) }
  LaunchedEffect(handle, ref) { handle.follow(ref) }
  val model by handle.model.collectAsState()
  val theme = Fast.theme
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val sections = model.body?.sections.orEmpty()
  Column(Modifier.onGloballyPositioned(opened::placed), verticalArrangement = Arrangement.spacedBy(theme.space.unit)) {
    for (section in sections) {
      EvidenceSection(section, ref) {
        scope.launch {
          val whole = handle.whole()?.section(section.kind) ?: return@launch
          val note = listOfNotNull(EvidenceWords.name(section.kind), EvidenceWords.cut(whole), if (ref.running) "as it was when opened" else null)
          actions.onRead(Reading(title, note.joinToString(" · "), whole.lines, mono = true, fromEnd = ref.endsMatter(section), sensitive = true))
        }
      }
    }
    model.body?.viewedImage?.let { Note("Viewed image: $it") }
    EvidenceWords.status(ref, model)?.let { Note(it, if (model.state == EvidenceState.Failed) theme.colors.dangerForeground else theme.colors.foregroundMuted) }
    Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 4)) {
      if (model.body?.isEmpty == false) Act("Copy") { scope.launch { handle.whole()?.let { copyToClipboard(context, it.copyText(), sensitive = true) } } }
      EvidenceWords.again(model)?.let { Act(it, handle::retry) }
    }
  }
}

private fun EvidenceRef.endsMatter(section: BodySection) = section.kind == SectionKind.Output && kind == EvidenceKind.Command

@Composable
private fun EvidenceSection(section: BodySection, ref: EvidenceRef, onOpen: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val lines = section.lines
  if (lines.count == 0) return
  val shown = minOf(lines.count, GLANCE_LINES)
  val from = if (ref.endsMatter(section)) lines.count - shown else 0
  if (section.cut == Cut.Earlier) Note("Earlier output not shown")
  val text = remember(section, colors) { lines.window(from, from + shown, colors) }
  val color = if (section.kind == SectionKind.Error) colors.dangerForeground else if (section.kind == SectionKind.Input) colors.foregroundMuted else colors.foreground
  BasicText(text, style = theme.type.captionMono, color = { color })
  val more = section.count > shown
  val clipped = remember(section) { more || section.partial || (from until from + shown).any { lines.startOf(it + 1) - lines.startOf(it) > GLANCE_LINE_CHARS + 1 } }
  if (clipped) Act(if (more) "Show all ${"%,d".format(section.count)} lines" else "Show full lines", onOpen)
  if (section.cut == Cut.Host) EvidenceWords.cut(section)?.let { Note(it) }
}

@Composable
@NonRestartableComposable
private fun Note(text: String, color: Color = Fast.colors.foregroundMuted) = Txt(text, Fast.type.caption, color)

@Composable
@NonRestartableComposable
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
      EvidenceKind.Reasoning -> "reasoning"
    }

  fun cut(section: BodySection): String? =
    when (section.cut) {
      Cut.None -> null
      Cut.Host -> if (section.kind == SectionKind.Input) "Input shortened by the host" else "The end is missing. It was too long for the host to send"
      Cut.Earlier -> "Earlier output not shown"
    }

  /** What the body alone does not say, or null. */
  fun status(ref: EvidenceRef, model: EvidenceModel): String? {
    if (ref.outputExpired) return "Output expired."
    val noun = noun(ref.kind)
    val title = noun.replaceFirstChar(Char::uppercase)
    val answered = model.body?.sections?.any { it.kind != SectionKind.Input } == true || model.body?.viewedImage != null
    return when (model.state) {
      EvidenceState.Loading -> if (answered) "Loading the latest $noun…" else "Loading $noun…"
      EvidenceState.Live -> if (answered) "Running…" else "Running. No output yet."
      EvidenceState.Snapshot ->
        when {
          !ref.running -> "The host has a newer version than this row."
          answered -> "Still running when this was read."
          else -> "Running. No $noun yet."
        }
      EvidenceState.Offline -> if (answered) "The host is offline. This is what was last seen, not the end." else "The host is offline. $title will load once it is back."
      EvidenceState.Failed -> listOfNotNull(if (answered) "Couldn't load the latest $noun." else "Couldn't load $noun.", model.message).joinToString(" ")
      EvidenceState.Gone -> "$title no longer on the host."
      EvidenceState.NotPermitted -> "This device may not read $noun from the host."
      EvidenceState.Ready ->
        when {
          answered -> null
          ref.kind == EvidenceKind.FileChange -> "No patch was recorded."
          ref.kind == EvidenceKind.Command && ref.fetches && !ref.running -> "The host sent no output."
          else -> "No $noun."
        }
    }
  }

  fun again(model: EvidenceModel): String? =
    when (model.state) {
      EvidenceState.Offline, EvidenceState.Failed, EvidenceState.Gone -> "Retry"
      EvidenceState.Snapshot -> "Refresh"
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

private fun TextLines.window(from: Int, to: Int, colors: FastColors): AnnotatedString {
  val out = AnnotatedString.Builder()
  for (index in from until to) {
    if (index > from) out.append('\n')
    val start = out.length
    val length = startOf(index + 1) - startOf(index)
    if (length > GLANCE_LINE_CHARS + 1) out.append(text, startOf(index), startOf(index) + GLANCE_LINE_CHARS).append('…') else out.append(line(index))
    colors.of(tone(index))?.let { out.addStyle(SpanStyle(color = it), start, out.length) }
  }
  return out.toAnnotatedString()
}

@Composable
internal fun ApprovalEvidence(text: String, edit: Boolean) {
  val colors = Fast.colors
  val code = Fast.type.footnoteMono.copy(fontSize = 14.sp, lineHeight = 21.sp)
  val evidence = androidx.compose.runtime.remember(text, edit, colors) {
    androidx.compose.ui.text.buildAnnotatedString {
      append(text)
      if (edit) {
        var start = 0
        while (start < text.length) {
          val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
          val tint = when (text[start]) {
            '+' -> colors.statusDone
            '-' -> colors.dangerForeground
            else -> null
          }
          if (tint != null) addStyle(androidx.compose.ui.text.SpanStyle(color = tint), start, end)
          start = end + 1
        }
      }
    }
  }
  androidx.compose.foundation.text.BasicText(evidence, style = code.copy(color = colors.foreground))
}
