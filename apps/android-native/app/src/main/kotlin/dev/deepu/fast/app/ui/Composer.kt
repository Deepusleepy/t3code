package dev.deepu.fast.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.images.ImageTray
import dev.deepu.fast.app.images.QueuedImageTray
import dev.deepu.fast.app.images.UnreadImages
import dev.deepu.fast.app.picker.LiveModelControl
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.runtime.ThreadAction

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
) {
  countComposition("Composer")
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val size = theme.size
  val pill = theme.radius.composerShape
  Box(
    modifier
      .fillMaxWidth()
      .background(colors.composerPanel)
      .padding(horizontal = theme.space.composerBandH)
      .padding(top = theme.space.composerBandTop, bottom = theme.space.composerBandBottom),
    contentAlignment = Alignment.Center,
  ) {
    Column(Modifier.widthIn(max = size.readableMaxWidth).fillMaxWidth()) {
      val field = composerField(text, rewrite?.text)
      if (takesMessages && liveModel != null) dev.deepu.fast.app.speech.Dictation(liveModel.core, liveModel.handle.ref, field)
      val switching = liveModel?.switching?.collectAsStateWithLifecycle(liveModel.blocked)?.value == true
      val notePadding = Modifier.padding(start = theme.space.unit * 3, bottom = theme.space.unit * 1.5f)
      val imagesNote = when {
        rewrite != null -> null
        feedback && images.images.isNotEmpty() -> ImagesNote("Remove images to send approval feedback.", isProblem = true)
        else -> imagesNote(images, takesImages, offer)
      }
      var waiting by remember(text) { mutableStateOf<WaitingSend?>(null) }
      var unsent by remember(text) { mutableStateOf<Unsent?>(null) }
      if (rewrite != null) {
        if (rewrite.unavailable != null) Txt(rewrite.unavailable, type.labelMedium, colors.warningForeground, notePadding, maxLines = 3)
        else if (rewrite.taken) Txt("This message no longer waits. Your words are kept here.", type.labelMedium, colors.warningForeground, notePadding, maxLines = 3)
        else Txt("Editing a queued message", type.labelMedium, colors.foregroundMuted, notePadding, maxLines = 1)
        if (rewrite.messageId != null) QueuedImageTray(rewrite.messageId, rewrite.images, rewrite.onDropImage, Modifier.padding(bottom = theme.space.unit * 2))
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
        ImageTray(images.images, images.preparing, onRemoveImage, Modifier.padding(bottom = theme.space.unit * 2))
      }
      val tooLong by remember(field) { derivedStateOf { field.text.length > CommandWire.MAX_TEXT_CHARS } }
      if (tooLong) Txt(Words.MESSAGE_TOO_LONG, type.labelMedium, colors.dangerForeground, notePadding, maxLines = 2)
      var focused by remember { mutableStateOf(false) }
      val hasText by remember(field) { derivedStateOf { field.text.isNotBlank() } }
      val hasImages = images.images.isNotEmpty() || images.preparing > 0
      val activeStop = liveModel?.activeStop()
      val stop = activeStop?.takeIf { rewrite == null && !hasText && !hasImages }
      val caption = rewrite == null && (hasText || (offer != SendOffer.Redirect && offer != SendOffer.Answer))
      Layout(
        modifier = Modifier
          .fillMaxWidth()
          .shadow(2.dp, pill)
          .background(colors.composerSurface, pill)
          .border(size.hairline, if (focused) colors.primaryText else colors.composerBorder, pill)
          .animateContentSize(tween(150), Alignment.BottomCenter)
          .padding(vertical = theme.space.composerPillPadV),
        content = {
          if (rewrite != null) {
            IconButton(Glyphs.Close, if (rewrite.taken) "Discard" else "Stop editing", onClick = rewrite.onClose, tint = colors.icon, iconSize = size.iconComposer, modifier = Modifier.size(size.touch))
          } else {
            IconButton(Glyphs.Plus, "Attach", onClick = { onAttach?.invoke() }, enabled = onAttach != null, tint = colors.icon, iconSize = size.iconComposer, modifier = Modifier.size(size.touch))
          }
          BasicTextField(
            state = field,
            enabled = takesMessages,
            modifier = Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused }.testTag(TEXT_BOX).heightIn(min = size.touch).padding(vertical = theme.space.composerFieldPadV),
            textStyle = theme.composerTextStyle,
            cursorBrush = theme.cursorBrush,
            lineLimits = TextFieldLineLimits.MultiLine(1, size.composerMaxLines),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            decorator = { inner ->
              Box(contentAlignment = Alignment.CenterStart) {
                if (field.text.isEmpty()) Txt(if (rewrite != null) "Edit message" else if (takesMessages) Words.placeholder(composer) else "This subagent takes no messages", type.body, colors.placeholder, maxLines = 2)
                inner()
              }
            },
          )
          Row(verticalAlignment = Alignment.CenterVertically) {
            if (caption) BoxCaption(offer, modelName.takeIf { liveModel == null })
            if (liveModel != null) LiveModelControl(liveModel, switching, running = activeStop != null)
          }
          if (stop != null) {
            key(stop.run) {
              Pressable(
                { liveModel.handle.act(ThreadAction.Stop(stop)) },
                Modifier.size(size.touch).clip(CircleShape),
                enabled = !stop.isUnderWay,
                label = if (stop.isUnderWay) "Stopping run" else "Stop run",
              ) {
                Box(Modifier.size(size.sendCircle).background(colors.foreground, CircleShape), contentAlignment = Alignment.Center) {
                  Icon(Glyphs.Stop, colors.screen, size.iconSmall)
                }
              }
            }
          } else if (rewrite != null) {
            key(rewrite.taken) {
              if (rewrite.taken) SendButton(rewrite.offer, enabled = !switching && hasText && !tooLong && rewrite.offer != SendOffer.Unavailable, emptyList()) { if (liveModel?.blocked != true) rewrite.onSend() }
              else SendButton(null, enabled = hasText && !tooLong && rewrite.unavailable == null, emptyList()) { rewrite.onSave() }
            }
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
      ) { (leading, input, controls, trailing), constraints ->
        val width = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val left = leading.measure(loose)
        val right = trailing.measure(loose)
        val middle = (width - left.width - right.width).coerceAtLeast(0)
        val compact = if (liveModel == null && modelName == null) 0 else
          (middle - 96.dp.roundToPx()).coerceIn(96.dp.roundToPx(), 156.dp.roundToPx()).coerceAtMost(middle)
        val value = field.text
        val expand =
          value.length > 100 || '\n' in value ||
            (hasText && caption && (offer == SendOffer.Redirect || offer == SendOffer.Answer)) ||
            input.maxIntrinsicWidth(Constraints.Infinity) > middle - compact
        val chips = controls.measure(loose.copy(maxWidth = if (expand) middle else compact))
        val actions = maxOf(left.height, right.height, chips.height)
        val inset = if (expand) 16.dp.roundToPx() else 0
        val line = if (expand) (width - 2 * inset).coerceAtLeast(0) else middle - chips.width
        val editor = input.measure(loose.copy(minWidth = line, maxWidth = line,
          maxHeight = if (expand) (loose.maxHeight - actions).coerceAtLeast(0) else loose.maxHeight))
        val height = if (expand) editor.height + actions else maxOf(actions, editor.height)
        layout(width, height) {
          val y = height - actions
          left.placeRelative(0, y + (actions - left.height) / 2)
          editor.placeRelative(if (expand) inset else left.width, if (expand) 0 else (height - editor.height) / 2)
          chips.placeRelative(if (expand) left.width else width - right.width - chips.width, y + (actions - chips.height) / 2)
          right.placeRelative(width - right.width, y + (actions - right.height) / 2)
        }
      }
    }
  }
}

const val TEXT_BOX = "text-box"

@Composable
private fun BoxCaption(offer: SendOffer, modelName: String?) {
  val theme = Fast.theme
  val declines = offer == SendOffer.Redirect
  val caption = when (offer) {
    SendOffer.Redirect -> "Declines"
    SendOffer.Answer -> "Answers"
    else -> modelName ?: return
  }
  Box(Modifier.heightIn(min = theme.size.composerRow).padding(start = theme.space.unit * 2).widthIn(max = theme.size.modelNameMaxWidth), contentAlignment = Alignment.Center) {
    Txt(caption, theme.type.label, if (declines) theme.colors.warningForeground else theme.colors.foregroundMuted, maxLines = 1)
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
    Box(Modifier.size(theme.size.sendCircle).background(if (enabled) colors.primary else colors.sendDisabledFill, CircleShape), contentAlignment = Alignment.Center) {
      Icon(if (offer == null) Glyphs.Check else offer.glyph(), if (enabled) colors.primaryForeground else colors.sendDisabledIcon, theme.size.iconSmall)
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
private fun SendChoices(offers: List<SendOffer>, onClose: () -> Unit, onPick: (SendOffer) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  BackHandler(onBack = onClose)
  Popup(alignment = Alignment.BottomEnd, offset = IntOffset(0, -with(LocalDensity.current) { theme.size.touch.roundToPx() }), onDismissRequest = onClose, properties = PopupProperties(focusable = false)) {
    Column(Modifier.width(IntrinsicSize.Max).background(colors.card, theme.radius.cardShape).border(theme.size.hairline, colors.border, theme.radius.cardShape).padding(vertical = theme.space.unit * 2)) {
      for (offer in offers) {
        Row(
          Modifier
            .fillMaxWidth()
            .clickable(interactionSource = null, indication = null, role = Role.Button) { onPick(offer) }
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
}

private class ImagesNote(val text: String, val isProblem: Boolean)

private fun imagesNote(images: HeldImages, takesImages: Boolean, offer: SendOffer): ImagesNote? =
  when {
    images.preparing > 0 -> ImagesNote(if (images.preparing == 1) "Preparing an image…" else "Preparing ${images.preparing} images…", isProblem = false)
    images.images.isEmpty() -> null
    !takesImages -> ImagesNote("This host does not take images. Remove them to send.", isProblem = true)
    images.tooLarge -> ImagesNote("These images are over 80 MB together. Remove some to send.", isProblem = true)
    offer == SendOffer.Answer -> ImagesNote("An answer is words only. Your images stay for the next message.", isProblem = false)
    else -> null
  }
