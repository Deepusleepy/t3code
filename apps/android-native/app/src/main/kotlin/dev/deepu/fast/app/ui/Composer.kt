package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import androidx.compose.runtime.key
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.StopControl
import dev.deepu.fast.app.actions.ForceStopOffer
import dev.deepu.fast.app.images.ImageTray
import dev.deepu.fast.app.images.UnreadImages
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.present.mayHaveLanded

enum class SendSlot { Send, Queue, Stop, Stopping, Disabled }

/** What the button is. With anything to send it is never Stop, even while that cannot go yet, so a tap meant to send never stops the agent. */
fun sendSlot(composer: ComposerModel, stop: StopControl?, hasContent: Boolean): SendSlot {
  if (hasContent && composer.offer == SendOffer.Send) return SendSlot.Send
  if (hasContent && composer.offer == SendOffer.Queue) return SendSlot.Queue
  if (stop == null) return SendSlot.Disabled
  val operation = stop.operation ?: return SendSlot.Stop
  return if (operation.mayHaveLanded && !operation.canRetry) SendSlot.Stopping else SendSlot.Stop
}

/** A tap of Send or Queue while the draft's images were still being read, with what it showed. */
private class WaitingSend(val text: String, val composer: ComposerModel, val claims: Int)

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

fun StopControl.failed(): Boolean = operation?.canRetry == true

@Composable
fun Composer(
  text: TextFieldState,
  claims: IntState,
  composer: ComposerModel,
  stop: StopControl?,
  forceStop: ForceStopOffer,
  onSend: () -> Unit,
  onStop: (StopControl) -> Unit,
  modifier: Modifier = Modifier,
  images: HeldImages = HeldImages.NONE,
  onAttach: (() -> Unit)? = null,
  onRemoveImage: (String) -> Unit = {},
  onRetryImages: () -> Unit = {},
  takesImages: Boolean = true,
  takesMessages: Boolean = true,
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
      val stopNote =
        when {
          forceStop.note != null -> forceStop.note
          stop?.unresponsive == true && forceStop.ask != null -> "The agent isn't responding to Stop."
          stop?.unresponsive == true -> "The agent isn't responding to Stop. Force stop it in T3 Code on the host."
          stop?.failed() == true -> Words.phase(stop.operation!!) + ". Tap Stop to try again."
          else -> null
        }
      val notePadding = Modifier.padding(start = theme.space.unit * 3, bottom = theme.space.unit * 1.5f)
      if (stopNote != null) {
        Row(
          notePadding,
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
        ) {
          Txt(
            stopNote,
            type.labelMedium,
            if (forceStop.note == null) colors.dangerForeground else colors.foregroundMuted,
            Modifier.weight(1f).then(forceStop.dismiss?.let { Modifier.tap(onClick = it) } ?: Modifier),
            maxLines = 3,
          )
          forceStop.ask?.let { ask -> Txt("Force stop", type.labelMedium, colors.dangerForeground, Modifier.tap(onClick = ask).padding(vertical = theme.space.unit * 2), maxLines = 1) }
        }
      }
      if (composer.releasesHeld > 0) Txt(Words.releases(composer.releasesHeld), type.labelMedium, colors.foregroundMuted, notePadding, maxLines = 2)
      val imagesNote = imagesNote(images, takesImages)
      imagesNote?.let { Txt(it, type.labelMedium, if (images.preparing > 0) colors.foregroundMuted else colors.dangerForeground, notePadding, maxLines = 2) }
      var waiting by remember(text) { mutableStateOf<WaitingSend?>(null) }
      var unsent by remember(text) { mutableStateOf<Unsent?>(null) }
      val stands by remember(text) { derivedStateOf { unsent?.let { text.text.contentEquals(it.text) } == true } }
      if (stands) unsent?.let { Txt(it.why, type.labelMedium, colors.dangerForeground, notePadding, maxLines = 3) }
      waiting?.let { tap ->
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { waiting = null }
        if (images.stored != StoredRead.Reading) {
          LaunchedEffect(tap) {
            waiting = null
            val shown = text.text.toString()
            val why = tap.unsent(shown, composer, claims.intValue, images)
            if (why == null) onSend() else unsent = Unsent(shown, why)
          }
        }
      }
      val tooLong by remember(text) { derivedStateOf { text.text.length > CommandWire.MAX_TEXT_CHARS } }
      if (tooLong) Txt(Words.MESSAGE_TOO_LONG, type.labelMedium, colors.dangerForeground, notePadding, maxLines = 2)
      if (images.stored == StoredRead.Failed) UnreadImages(onRetryImages, notePadding)
      ImageTray(images.images, images.preparing, onRemoveImage, Modifier.padding(bottom = theme.space.unit * 2))
      Row(
        Modifier
          .fillMaxWidth()
          .background(colors.composerSurface, pill)
          .border(size.hairline, colors.composerBorder, pill)
          .padding(vertical = theme.space.composerPillPadV),
        verticalAlignment = Alignment.Bottom,
      ) {
        IconButton(
          Glyphs.Plus,
          "Attach",
          onClick = { onAttach?.invoke() },
          enabled = onAttach != null,
          tint = colors.icon,
          iconSize = theme.size.iconComposer,
          modifier = Modifier.size(size.composerRow),
        )
        BasicTextField(
          state = text,
          enabled = takesMessages,
          modifier = Modifier.weight(1f).heightIn(min = size.composerRow).padding(vertical = theme.space.composerFieldPadV),
          textStyle = theme.composerTextStyle,
          cursorBrush = theme.cursorBrush,
          lineLimits = TextFieldLineLimits.MultiLine(1, size.composerMaxLines),
          keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
          decorator = { field ->
            Box(contentAlignment = Alignment.CenterStart) {
              if (text.text.isEmpty()) Txt(if (takesMessages) "Ask anything" else "This subagent takes no messages", type.body, colors.placeholder, maxLines = 1)
              field()
            }
          },
        )
        val hasText by remember(text) { derivedStateOf { text.text.isNotBlank() } }
        val slot = sendSlot(composer, stop, hasText || images.images.isNotEmpty() || images.preparing > 0)
        val seenClaims = claims.intValue
        val send = {
          unsent = null
          if (images.stored == StoredRead.Reading) waiting = WaitingSend(text.text.toString(), composer, seenClaims) else onSend()
        }
        key(stop?.run, slot, seenClaims) { SendButton(slot, blocked = imagesNote != null || tooLong, { if (claims.intValue == seenClaims) send() }) { if (stop != null) onStop(stop) } }
      }
    }
  }
}

@Composable
private fun SendButton(slot: SendSlot, blocked: Boolean, onSend: () -> Unit, onStop: () -> Unit) {
  countComposition("SendButton")
  val theme = Fast.theme
  val colors = theme.colors
  val sends = slot == SendSlot.Send || slot == SendSlot.Queue
  val (fill, tint) =
    when {
      slot == SendSlot.Stop || slot == SendSlot.Stopping -> colors.danger to colors.dangerForeground
      sends && !blocked -> colors.primary to colors.primaryForeground
      else -> colors.sendDisabledFill to colors.sendDisabledIcon
    }
  val glyph =
    when (slot) {
      SendSlot.Send, SendSlot.Disabled -> Glyphs.ArrowUp
      SendSlot.Queue -> Glyphs.Queue
      SendSlot.Stop, SendSlot.Stopping -> Glyphs.Stop
    }
  Pressable(
    onClick = {
      when (slot) {
        SendSlot.Stop -> onStop()
        SendSlot.Send, SendSlot.Queue -> onSend()
        SendSlot.Stopping, SendSlot.Disabled -> {}
      }
    },
    modifier = Modifier.size(theme.size.composerRow),
    enabled = slot == SendSlot.Stop || (sends && !blocked),
    fadeWhenDisabled = false,
    label =
      when (slot) {
        SendSlot.Send, SendSlot.Disabled -> "Send"
        SendSlot.Queue -> "Queue message"
        SendSlot.Stop -> "Stop"
        SendSlot.Stopping -> "Stopping"
      },
  ) {
    Box(Modifier.size(theme.size.sendCircle).background(fill, CircleShape), contentAlignment = Alignment.Center) {
      Icon(glyph, tint, theme.size.iconSmall)
    }
  }
}

/** Why the composer's images keep Send off now, or null when they do not. */
private fun imagesNote(images: HeldImages, takesImages: Boolean): String? =
  when {
    images.preparing > 0 -> if (images.preparing == 1) "Preparing an image…" else "Preparing ${images.preparing} images…"
    images.images.isEmpty() -> null
    !takesImages -> "This host does not take images. Remove them to send."
    images.tooLarge -> "These images are over 80 MB together. Remove some to send."
    else -> null
  }
