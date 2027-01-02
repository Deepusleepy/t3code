package dev.deepu.fast.app.prompt

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.PanelShape
import dev.deepu.fast.app.glass.glassSurface
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.prompt.PromptSuggestion
import dev.deepu.fast.core.prompt.PromptSuggestionStore
import kotlin.math.abs

@Composable
@NonRestartableComposable
fun PromptSuggestionInline(
  store: PromptSuggestionStore,
  offer: PromptSuggestion,
  draftEmpty: Boolean,
  isDraftEmpty: () -> Boolean,
  onFill: (String) -> Unit,
  onSend: (String) -> Boolean,
  modifier: Modifier = Modifier,
  hasAttachments: Boolean = false,
  onFocusComposer: () -> Unit = {},
) {
  if (hasAttachments) return
  PromptSuggestionStrip(
    offer, draftEmpty, { isDraftEmpty() && store.suggestion.value == offer }, onFill, { store.send(offer, onSend) },
    { store.dismiss(offer.runId) }, modifier, onFocusComposer,
  )
}

@Composable
fun promptSuggestionInput(offer: PromptSuggestion?, hasAttachments: Boolean = false): InputTransformation {
  val available = offer.takeUnless { hasAttachments }
  return remember(available) { PromptSuggestionInput(available) }
}

private data class PromptSuggestionInput(val offer: PromptSuggestion?) : InputTransformation {
  override fun TextFieldBuffer.transformInput() {
    if (offer == null || originalText.isNotEmpty() || length != 1) return
    val first = asCharSequence()[0]
    if (first == ' ' || first == '　') replace(0, length, offer.text)
  }
}

@Composable
fun PromptSuggestionStrip(
  suggestion: PromptSuggestion?,
  draftEmpty: Boolean,
  isDraftEmpty: () -> Boolean,
  onFill: (String) -> Unit,
  onSend: (String) -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
  onFocusComposer: () -> Unit = {},
  hasAttachments: Boolean = false,
) {
  if (!draftEmpty || hasAttachments || suggestion == null || suggestion.text.isBlank()) return
  val dismiss by rememberUpdatedState(onDismiss)
  Row(
    modifier.fillMaxWidth().padding(bottom = 8.dp).glassSurface(GlassStyle.Panel, 24.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp))
      .pointerInput(suggestion.runId) {
        var distance = 0f
        detectHorizontalDragGestures(
          onDragStart = { distance = 0f },
          onHorizontalDrag = { _, delta -> distance += delta },
          onDragEnd = { if (abs(distance) >= 48.dp.toPx()) dismiss() },
        )
      },
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Pressable(
      onClick = {
        if (isDraftEmpty()) {
          onFill(suggestion.text)
          onFocusComposer()
        }
      },
      modifier = Modifier.weight(1f).heightIn(min = 48.dp),
      label = "Edit suggested prompt: ${suggestion.text}",
    ) {
      Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(Glyphs.Sparkle, Fast.colors.primaryText, 16.dp)
        Txt(suggestion.text, Fast.type.footnote, Fast.colors.secondaryForeground, maxLines = 3)
      }
    }
    IconButton(Glyphs.Close, "Dismiss suggestion", onDismiss, tint = Fast.colors.foregroundMuted)
    IconButton(Glyphs.ArrowUp, "Send suggested prompt", {
      if (isDraftEmpty()) onSend(suggestion.text)
    }, tint = Fast.colors.primaryText)
  }
}
