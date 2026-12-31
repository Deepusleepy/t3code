package dev.deepu.fast.app.prompt

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
fun PromptSuggestionInline(
  store: PromptSuggestionStore,
  draft: CharSequence,
  onFill: (String) -> Unit,
  onSend: (String) -> Boolean,
  modifier: Modifier = Modifier,
  editable: Boolean = true,
  busy: Boolean = false,
  queuedEdit: Boolean = false,
  freshSession: Boolean = false,
) {
  if (!editable || busy || queuedEdit || freshSession) return
  val suggestion by store.suggestion.collectAsStateWithLifecycle()
  val offer = suggestion ?: return
  PromptSuggestionStrip(
    offer, draft, onFill, { store.send(offer, onSend) }, { store.dismiss(offer.runId) }, modifier,
  )
}

fun promptSuggestionInput(offer: PromptSuggestion?) = InputTransformation {
  if (offer != null && originalText.isEmpty() && length == 1 && (asCharSequence()[0] == ' ' || asCharSequence()[0] == '　')) {
    replace(0, length, offer.text)
  }
}

@Composable
fun PromptSuggestionStrip(
  suggestion: PromptSuggestion?,
  draft: CharSequence,
  onFill: (String) -> Unit,
  onSend: (String) -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
) {
  if (draft.isNotEmpty() || suggestion == null || suggestion.text.isBlank()) return
  val dismiss by rememberUpdatedState(onDismiss)
  Row(
    modifier.fillMaxWidth().clip(Fast.radius.fieldShape).background(Fast.colors.secondary)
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
      onClick = { onFill(suggestion.text) },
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
    IconButton(Glyphs.ArrowUp, "Send suggested prompt", { onSend(suggestion.text) }, tint = Fast.colors.primaryText)
  }
}
