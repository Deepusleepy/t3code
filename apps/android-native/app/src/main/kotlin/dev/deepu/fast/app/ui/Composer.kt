package dev.deepu.fast.app.ui

import dev.deepu.fast.app.prompt.PromptSuggestionInline
import dev.deepu.fast.app.prompt.promptSuggestionInput
import dev.deepu.fast.core.prompt.PromptSuggestionStore
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.LocalGlass
import dev.deepu.fast.app.glass.glassSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import dev.deepu.fast.app.design.PressInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.picker.composerAnchor
import dev.deepu.fast.app.design.FastGeometry
import androidx.compose.runtime.DisposableEffect
import dev.deepu.fast.app.picker.LocalPickerLayer
import dev.deepu.fast.app.images.ImageThumb
import dev.deepu.fast.app.images.QueuedThumb
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.images.ImageTray
import dev.deepu.fast.app.images.QueuedImageTray
import dev.deepu.fast.app.images.UnreadImages
import dev.deepu.fast.app.picker.LiveModelControl
import dev.deepu.fast.app.picker.horizontalSwipe
import dev.deepu.fast.app.speech.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.access.speechService
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.isDocument
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.ThreadAction
import dev.deepu.fast.core.speech.*

internal val ComposerRadius = 26.dp
private val ComposerShape = RoundedCornerShape(ComposerRadius)

class QueuedRewrite(
  val text: TextFieldState,
  val messageId: String?,
  val images: List<AttachmentChip>,
  val taken: Boolean,
  val offer: SendOffer,
  val unavailable: String?,
  val onDropImage: (String) -> Unit,
  val onSave: () -> Unit,
  val onSend: () -> Unit,
  val onClose: () -> Unit,
  val model: ModelPick? = null,
  val onPick: ((ModelPick) -> Unit)? = null,
  val saving: Boolean = false,
)

internal fun composerField(text: TextFieldState, rewrite: TextFieldState?) = rewrite ?: text

private class WaitingSend(val text: String, val composer: ComposerModel, val offer: SendOffer, val claims: Int, val approvalKey: String?)

/** Why a [WaitingSend] sent nothing. It stands while the field still shows [text]. */
private class Unsent(val text: String, val why: String)

/** Null when [images] hold nothing the tap did not show and the draft and thread are still what it showed. */
private fun WaitingSend.unsent(text: String, composer: ComposerModel, claims: Int, images: HeldImages): String? =
  when {
    images.stored == StoredRead.Failed -> "This draft's images could not be read, so nothing was sent. Send again to send only your text."
    images.images.isNotEmpty() || images.preparing > 0 -> "This draft has images you had not seen yet, so nothing was sent. Check them and send again."
    text != this.text || composer != this.composer || claims != this.claims -> "The draft or thread changed just before it was sent. Nothing was sent. Check it and send again."
    else -> null
  }

@Composable
fun Composer(
  text: TextFieldState,
  claims: IntState,
  composer: ComposerModel,
  offer: SendOffer,
  onSend: (SendOffer) -> Unit,
  modifier: Modifier = Modifier,
  modelName: String? = null,
  images: HeldImages = HeldImages.NONE,
  onAttach: (() -> Unit)? = null,
  onRemoveImage: (String) -> Unit = {},
  onRetryImages: () -> Unit = {},
  takesImages: Boolean = true,
  takesMessages: Boolean = true,
  rewrite: QueuedRewrite? = null,
  redirecting: Boolean = false,
  approvalKey: String? = null,
  feedback: Boolean = false,
  focus: FocusRequester = remember { FocusRequester() },
  liveModel: LiveModelControl? = null,
  suggestions: PromptSuggestionStore? = null,
  draftEmpty: () -> Boolean = { text.text.isEmpty() && images == HeldImages.NONE },
  sendSuggestion: (String) -> Boolean = { false },
) {
  countComposition("Composer")
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val size = theme.size
  Box(
    modifier
      .fillMaxWidth()
      .padding(horizontal = theme.space.composerBandH)
      .padding(top = theme.space.composerBandTop, bottom = theme.space.composerBandBottom),
    contentAlignment = Alignment.Center,
  ) {
    Column(Modifier.widthIn(max = size.readableMaxWidth).fillMaxWidth()) {
      val field = composerField(text, rewrite?.text)
      val attachmentCount = rewrite?.images?.size ?: (images.images.size + images.preparing)
      val folded = attachmentCount > 0 && LocalPickerLayer.current?.foldAttachments == true
      val dictate = if (takesMessages && liveModel != null) compactDictation(liveModel, field) else null
      val switching = liveModel?.switching?.collectAsStateWithLifecycle(liveModel.blocked)?.value == true
      val notePadding = Modifier.padding(start = theme.space.unit * 3, bottom = theme.space.unit * 1.5f)
      val imagesNote = when {
        rewrite != null -> null
        feedback && images.images.isNotEmpty() -> ImagesNote("Remove attachments to send approval feedback.", isProblem = true)
        else -> imagesNote(images, takesImages, offer)
      }
      var waiting by remember(text) { mutableStateOf<WaitingSend?>(null) }
      var unsent by remember(text) { mutableStateOf<Unsent?>(null) }
      if (rewrite != null) {
        if (rewrite.saving) Txt("Saving queued message…", type.labelMedium, colors.foregroundMuted, notePadding)
        else if (rewrite.unavailable != null) Txt(rewrite.unavailable, type.labelMedium, colors.warningForeground, notePadding, maxLines = 3)
        else if (rewrite.taken) Txt("This message no longer waits. Your words are kept here.", type.labelMedium, colors.warningForeground, notePadding, maxLines = 3)
        else Txt("Editing a queued message", type.labelMedium, colors.foregroundMuted, notePadding, maxLines = 1)
        if (!folded && rewrite.messageId != null) QueuedImageTray(rewrite.messageId, rewrite.images, rewrite.onDropImage, Modifier.padding(bottom = theme.space.unit * 2))
      } else {
        if (composer.releasesHeld > 0 && (offer == SendOffer.Send || offer == SendOffer.Queue)) Txt(Words.releases(composer.releasesHeld), type.labelMedium, colors.foregroundMuted, notePadding, maxLines = 2)
        imagesNote?.let { Txt(it.text, type.labelMedium, if (it.isProblem) colors.dangerForeground else colors.foregroundMuted, notePadding, maxLines = 2) }
        val stands by remember(text) { derivedStateOf { unsent?.let { text.text.contentEquals(it.text) } == true } }
        if (stands) unsent?.let { Txt(it.why, type.labelMedium, colors.dangerForeground, notePadding, maxLines = 3) }
        waiting?.let { tap ->
          LifecycleEventEffect(Lifecycle.Event.ON_STOP) { waiting = null }
          if (switching) {
            LaunchedEffect(tap) { waiting = null }
          } else if (tap.offer == SendOffer.Redirect && tap.approvalKey != approvalKey) {
            LaunchedEffect(tap) {
              waiting = null
              unsent = Unsent(tap.text, "The approval changed. Nothing was sent.")
            }
          } else if (images.stored != StoredRead.Reading) {
            LaunchedEffect(tap) {
              waiting = null
              val shown = text.text.toString()
              val why = tap.unsent(shown, composer, claims.intValue, images)
              if (why != null) unsent = Unsent(shown, why) else if (liveModel?.blocked != true) onSend(tap.offer)
            }
          }
        }
        if (images.stored == StoredRead.Failed) UnreadImages(onRetryImages, notePadding)
        if (!folded) ImageTray(images.images, images.preparing, onRemoveImage, Modifier.padding(bottom = theme.space.unit * 2))
      }
      val tooLong by remember(field) { derivedStateOf { field.text.length > CommandWire.MAX_TEXT_CHARS } }
      if (tooLong) Txt(Words.MESSAGE_TOO_LONG, type.labelMedium, colors.dangerForeground, notePadding, maxLines = 2)
      var focused by remember { mutableStateOf(false) }
      val hasText by remember(field) { derivedStateOf { field.text.isNotBlank() } }
      val hasImages = images.images.isNotEmpty() || images.preparing > 0
      val activeStop = liveModel?.activeStop()
      val stopPresses = remember(activeStop?.run) { MutableInteractionSource() }
      val holdingStop by key(activeStop?.run) { stopPresses.collectIsPressedAsState() }
      val stop = activeStop?.takeIf { holdingStop || (rewrite == null && !hasText && !hasImages) }
      androidx.compose.runtime.SideEffect { liveModel?.composerStop = stop?.run }
      val caption = rewrite == null && (hasText || liveModel == null)
      val empty by remember(field) { derivedStateOf { field.text.isEmpty() } }
      val prompts = suggestions?.takeIf { offer == SendOffer.Send && takesMessages && rewrite == null && !switching && !redirecting && images.stored == StoredRead.Done }
      val suggestion = prompts?.suggestion?.collectAsStateWithLifecycle()?.value
      if (prompts != null && suggestion != null) {
        PromptSuggestionInline(
          prompts, suggestion, empty, draftEmpty, field::setTextAndPlaceCursorAtEnd, sendSuggestion,
          hasAttachments = hasImages, onFocusComposer = { focus.requestFocus() },
        )
      }
      val placeholder = if (!colors.isDark && LocalGlass.current.tier.capturesBackdrop) colors.glassMuted else colors.placeholder
      val resting = !focused && empty && !hasImages && rewrite == null && !switching && liveModel != null && !liveModel.open
      ComposerRow(field, !folded && attachmentCount > 0,
        separateActions = hasText && (offer == SendOffer.Redirect || offer == SendOffer.Answer),
        modifier = Modifier
          .fillMaxWidth()
          .composerAnchor()
          .horizontalSwipe(resting || holdingStop, beforeChildren = true) { if (resting && liveModel.swipe == 0) liveModel.swipe = it }
          .heightIn(min = FastGeometry.composerHeight).glassSurface(GlassStyle.Composer, ComposerRadius).clip(ComposerShape)
          .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
            if (takesMessages && rewrite?.saving != true) focus.requestFocus()
          }
          .padding(vertical = 2.dp),
        content = { expanded, measured ->
          if (folded) {
            Box(Modifier.size(size.touch).semantics { contentDescription = "$attachmentCount attachments" },
              contentAlignment = Alignment.Center) {
              val chip = rewrite?.images?.firstOrNull { it.isImage && (!ImageRules.isLocal(it.id) || it.mimeType in ImageRules.MIME_TYPES) }
              val image = images.images.firstOrNull { !it.isDocument }
              when {
                chip != null && rewrite.messageId != null -> QueuedThumb(rewrite.messageId, chip, 32.dp)
                rewrite == null && image != null -> ImageThumb("local/${image.id}", 32.dp, image.name, {}) { image.thumbPath }
                else -> Icon(Glyphs.Folder, colors.icon, 22.dp)
              }
              Txt(attachmentCount.toString(), type.caption, colors.screen, Modifier.align(Alignment.BottomEnd)
                .background(colors.foreground, CircleShape).padding(horizontal = 5.dp, vertical = 1.dp))
            }
          } else if (rewrite != null) {
            IconButton(Glyphs.Close, if (rewrite.taken) "Discard" else "Stop editing", onClick = rewrite.onClose, enabled = !rewrite.saving, tint = colors.icon, iconSize = size.iconComposer, modifier = Modifier.size(size.touch))
          } else {
            IconButton(Glyphs.Plus, "Attach", onClick = { onAttach?.invoke() }, enabled = onAttach != null, tint = colors.icon, iconSize = size.iconComposer, modifier = Modifier.size(size.touch))
          }
          BasicTextField(
            state = field,
            onTextLayout = { measured(it) },
            inputTransformation = if (suggestion == null) null else promptSuggestionInput(suggestion, hasImages),
            enabled = takesMessages && rewrite?.saving != true,
            modifier = Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused }.testTag(TEXT_BOX).heightIn(min = size.touch).padding(vertical = theme.space.composerFieldPadV),
            textStyle = theme.composerTextStyle,
            cursorBrush = theme.cursorBrush,
            lineLimits = TextFieldLineLimits.MultiLine(1, size.composerMaxLines),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            decorator = { inner ->
              Box(contentAlignment = Alignment.CenterStart) {
                if (field.text.isEmpty()) Txt(if (rewrite != null) "Edit message" else if (takesMessages) {
                  if (activeStop != null && (offer == SendOffer.Steer || offer == SendOffer.Queue)) "Send a follow-up" else Words.placeholder(composer)
                } else "This subagent takes no messages", type.body, placeholder, maxLines = 1)
                inner()
              }
            },
          )
          Row(verticalAlignment = Alignment.CenterVertically) {
            if (caption) BoxCaption(offer, modelName.takeIf { liveModel == null })
            if (liveModel != null && (rewrite == null || rewrite.onPick != null || rewrite.taken)) {
              if (stop != null && dictate != null) {
                LiveModelControl(liveModel, switching, running = true, expanded = expanded)
                IconButton(Microphone, "Dictate", dictate, iconSize = 19.dp)
              } else LiveModelControl(liveModel, switching || rewrite?.saving == true, running = activeStop != null,
                queued = rewrite?.model, onQueuePick = rewrite?.onPick, expanded = expanded)
            }
          }
          if (stop != null) {
            key(stop.run) {
              Box(
                Modifier.size(size.touch).clip(CircleShape).then(PressInput)
                  .clickable(stopPresses, FastPress, enabled = !stop.isUnderWay, role = Role.Button) {
                    liveModel.handle.act(ThreadAction.Stop(stop))
                  }
                  .semantics { contentDescription = if (stop.isUnderWay) "Stopping" else "Stop" },
                contentAlignment = Alignment.Center,
              ) {
                Box(Modifier.size(size.sendCircle).background(colors.foreground, CircleShape), contentAlignment = Alignment.Center) {
                  Icon(Glyphs.Stop, colors.screen, size.iconSmall)
                }
              }
            }
          } else if (rewrite != null) {
            key(rewrite.taken) {
              if (rewrite.taken) SendButton(rewrite.offer, enabled = !switching && hasText && !tooLong && rewrite.offer != SendOffer.Unavailable, emptyList()) { if (liveModel?.blocked != true) rewrite.onSend() }
              else SendButton(null, enabled = !rewrite.saving && hasText && !tooLong && rewrite.unavailable == null, emptyList()) { rewrite.onSave() }
            }
          } else if (dictate != null && !hasText && !hasImages) {
            IconButton(Microphone, "Dictate", dictate)
          } else {
            val seenClaims = claims.intValue
            key(offer, seenClaims, approvalKey) {
              SendButton(
                offer,
                enabled = !switching && !redirecting && !tooLong && offer != SendOffer.Unavailable && imagesNote?.isProblem != true && images.preparing == 0 && (hasText || (hasImages && offer != SendOffer.Answer)),
                others = composer.offers.filter { it != offer },
              ) { chosen ->
                if (claims.intValue == seenClaims && liveModel?.blocked != true) {
                  unsent = null
                  if (images.stored == StoredRead.Reading) waiting = WaitingSend(text.text.toString(), composer, chosen, seenClaims, approvalKey) else onSend(chosen)
                }
              }
            }
          }
        },
      )
    }
  }
}

@Composable
internal fun ComposerRow(
  field: TextFieldState,
  hasAttachments: Boolean,
  modifier: Modifier,
  separateActions: Boolean = false,
  content: @Composable (Boolean, (() -> androidx.compose.ui.text.TextLayoutResult?) -> Unit) -> Unit,
) {
  var wrapped by remember(field) { mutableStateOf(false) }
  val compactWidth = remember(field) { IntArray(1) }
  val tolerance = with(LocalDensity.current) { 8.dp.toPx() }
  val long by remember(field) { derivedStateOf { '\n' in field.text } }
  val expand = hasAttachments || long || wrapped || separateActions
  Layout(modifier = modifier, content = {
    content(expand) { result ->
      val layout = result() ?: return@content
      wrapped = field.text.isNotEmpty() && (layout.lineCount > 1 ||
        compactWidth[0] > 0 && layout.multiParagraph.intrinsics.maxIntrinsicWidth > compactWidth[0] - (if (wrapped) tolerance else 0f))
    }
  }) { (leading, input, controls, trailing), constraints ->
    val width = constraints.maxWidth
    val loose = constraints.copy(minWidth = 0, minHeight = 0)
    val left = leading.measure(loose)
    val right = trailing.measure(loose)
    val middle = (width - left.width - right.width).coerceAtLeast(0)
    val chips = controls.measure(loose.copy(maxWidth = if (expand) middle else (middle - 48.dp.roundToPx()).coerceAtLeast(0)))
    compactWidth[0] = middle - minOf(chips.width, (middle - 48.dp.roundToPx()).coerceAtLeast(0))
    val actions = maxOf(left.height, right.height, chips.height)
    val inset = if (expand) 14.dp.roundToPx() else 0
    val line = if (expand) (width - 2 * inset).coerceAtLeast(0) else middle - chips.width
    val editor = input.measure(loose.copy(minWidth = line, maxWidth = line,
      maxHeight = if (expand) (loose.maxHeight - actions).coerceAtLeast(0) else loose.maxHeight))
    val height = if (expand) editor.height + actions else maxOf(actions, editor.height)
    layout(width, height) {
      val y = height - actions
      left.placeRelative(0, y + (actions - left.height) / 2)
      editor.placeRelative(if (expand) inset else left.width, if (expand) 0 else (height - editor.height) / 2)
      val end = width - right.width
      chips.placeRelative(end - chips.width, y + (actions - chips.height) / 2)
      right.placeRelative(end, y + (actions - right.height) / 2)
    }
  }
}

const val TEXT_BOX = "text-box"

@Composable
@NonRestartableComposable
private fun BoxCaption(offer: SendOffer, modelName: String?) {
  val theme = Fast.theme
  val declines = offer == SendOffer.Redirect
  val caption = when (offer) {
    SendOffer.Redirect -> "Declines"
    SendOffer.Answer -> "Answers"
    SendOffer.Steer -> "Steer"
    else -> modelName ?: return
  }
  Box(Modifier.heightIn(min = theme.size.composerRow).padding(start = theme.space.unit * 2).widthIn(max = theme.size.modelNameMaxWidth), contentAlignment = Alignment.Center) {
    val badge = if (offer == SendOffer.Steer) Modifier.background(theme.colors.selectedRow, CircleShape).padding(horizontal = 8.dp, vertical = 3.dp) else Modifier
    val color = when {
      declines -> theme.colors.warningForeground
      !theme.colors.isDark && LocalGlass.current.tier.capturesBackdrop -> theme.colors.glassMuted
      else -> theme.colors.foregroundMuted
    }
    Txt(caption, theme.type.label, color, badge, maxLines = 1)
  }
}

@Composable
private fun SendButton(offer: SendOffer?, enabled: Boolean, others: List<SendOffer>, onSend: (SendOffer) -> Unit) {
  countComposition("SendButton")
  val theme = Fast.theme
  val colors = theme.colors
  val label = if (offer == null) "Save" else Words.offer(offer)
  var choosing by remember { mutableStateOf(false) }
  Box(
    Modifier
      .size(theme.size.touch)
      .clip(CircleShape)
      .combinedClickable(
        interactionSource = null,
        indication = FastPress,
        enabled = enabled,
        role = Role.Button,
        onLongClickLabel = if (others.isEmpty()) null else "Other ways to send",
        onLongClick = if (others.isEmpty()) null else ({ choosing = true }),
        onClick = { onSend(offer ?: SendOffer.Send) },
      )
      .semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
  ) {
    Box(Modifier.size(theme.size.sendCircle).background(if (enabled) colors.foreground else colors.sendDisabledFill, CircleShape), contentAlignment = Alignment.Center) {
      Icon(if (offer == null) Glyphs.Check else offer.glyph(), if (enabled) colors.screen else colors.sendDisabledIcon, theme.size.iconSmall)
    }
    if (choosing && offer != null) {
      SendChoices(listOf(offer) + others, onClose = { choosing = false }) { chosen ->
        choosing = false
        onSend(chosen)
      }
    }
  }
}

private fun SendOffer.glyph(): Glyph = if (this == SendOffer.Queue) Glyphs.Queue else Glyphs.ArrowUp

@Composable
@NonRestartableComposable
private fun SendChoices(offers: List<SendOffer>, onClose: () -> Unit, onPick: (SendOffer) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  FastMenu(true, onClose) {
    for (offer in offers) {
      Row(
        Modifier
          .fillMaxWidth()
          .clickable(interactionSource = null, indication = FastPress, role = Role.Button) { onPick(offer) }
          .heightIn(min = theme.size.touch)
          .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
      ) {
        Icon(offer.glyph(), colors.icon, theme.size.projectIcon)
        Column {
          Txt(Words.offer(offer), theme.type.body, colors.foreground, maxLines = 1)
          Words.offerDetail(offer)?.let { Txt(it, theme.type.label, colors.foregroundMuted, maxLines = 1) }
        }
      }
    }
  }
}

private class ImagesNote(val text: String, val isProblem: Boolean)

private fun imagesNote(images: HeldImages, takesImages: Boolean, offer: SendOffer): ImagesNote? =
  when {
    images.preparing > 0 -> ImagesNote(if (images.preparing == 1) "Preparing attachment…" else "Preparing ${images.preparing} attachments…", isProblem = false)
    images.images.isEmpty() -> null
    !takesImages -> ImagesNote("This host does not take attachments. Remove them to send.", isProblem = true)
    images.tooLarge -> ImagesNote("Attachments exceed the 80 MiB photo or 100 MiB file limit. Remove some to send.", isProblem = true)
    offer == SendOffer.Answer -> ImagesNote("An answer is words only. Your attachments stay for the next message.", isProblem = false)
    else -> null
  }

internal val Microphone = Glyph("M9 5a3 3 0 1 1 6 0v7a3 3 0 1 1 -6 0z M5 11v1a7 7 0 0 0 14 0v-1 M12 19v3")

@Composable
private fun compactDictation(control: LiveModelControl, field: TextFieldState): (() -> Unit)? {
  val app = LocalContext.current.applicationContext as? FastApp ?: return null
  val prefs by produceState<SpeechPrefs?>(if (app.firstFrame.isCompleted) app.speech else null, app) {
    app.firstFrame.await()
    value = app.speech
  }
  val settings = prefs?.state?.collectAsStateWithLifecycle()?.value?.takeIf { it.enabled } ?: return null
  val ref = control.handle.ref
  val core = control.core
  val input = remember(core) { AndroidDictation(app) { checkNotNull(core.speechService(it)) } }
  val host = if (settings.hostId == null) remember(input) { input.device() } else {
    val environments by core.environments.collectAsStateWithLifecycle()
    val facts by core.facts.collectAsStateWithLifecycle()
    val remote = environments.firstOrNull { it.id == settings.hostId } ?: return null
    val config = facts[remote.id]
    TranscriptionHost.remote(remote.id, remote.label, remote.link == LinkStatus.Online && config?.confirmedSession != null,
      config?.abilities?.voiceTranscription == true, status = Availability.Ready)
  }
  val controller = rememberDictationController(ref, field, input)
  DisposableEffect(control, controller) {
    control.finishDictation = controller::stop
    onDispose { control.finishDictation = null }
  }
  val state by controller.state.collectAsStateWithLifecycle()
  LifecycleStartEffect(controller, host) { onStopOrDispose { controller.cancel() } }
  if (state != DictationState.Idle || host.availability != Availability.Ready) {
    DictationBar(ref, settings, listOf(host), controller)
    return null
  }
  return { if (!control.open) controller.start(ref, settings, listOf(host)) }
}
