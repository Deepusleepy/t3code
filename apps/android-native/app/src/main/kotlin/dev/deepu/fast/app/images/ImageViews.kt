package dev.deepu.fast.app.images

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.PressFade
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.present.AttachmentChip
import kotlin.math.max

val LocalPictures = staticCompositionLocalOf<Pictures?> { null }

/** The host the shown thread lives on, so a message's images can be found. */
val LocalImageHost = staticCompositionLocalOf<EnvironmentId?> { null }

private val THUMB_CELL = 96.dp
private val TRAY_CELL = 56.dp
private const val MAX_FULL_EDGE = 4096

/**
 * One image drawn from [path], cut to a square of [size]. [path] runs once per [key] when the picture is not already held. One
 * that could not be had shows a retry mark, and a tap on it tries again instead of calling [onTap]. A file that was had but
 * could not be decoded goes to [onUnreadable] first, so the retry does not decode it again.
 */
@Composable
fun ImageThumb(key: String, size: Dp, label: String, onTap: () -> Unit, modifier: Modifier = Modifier, onUnreadable: suspend () -> Unit = {}, path: suspend () -> String?) {
  val pictures = LocalPictures.current
  val edge = with(LocalDensity.current) { size.roundToPx() }
  var tries by remember(key) { mutableIntStateOf(0) }
  var failed by remember(key) { mutableStateOf(false) }
  val bitmap by
    produceState(pictures?.cached(key), key, pictures, tries) {
      if (value != null || pictures == null) return@produceState
      val file = path()
      value = file?.let { pictures.thumb(key, it, edge) }
      if (file != null && value == null) onUnreadable()
      failed = value == null
    }
  val theme = Fast.theme
  Box(
    modifier.size(size).clip(theme.radius.bubbleShape).background(theme.colors.subtle).tap { if (failed) tries++ else onTap() }.semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
  ) {
    bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    if (failed) Icon(Glyphs.Refresh, theme.colors.foregroundMuted, theme.size.iconSmall)
  }
}

/** The images a composer holds, each with a way to take it out, then an empty cell for each one still being made ready. */
@Composable
fun ImageTray(images: List<LocalImage>, preparing: Int, onRemove: (String) -> Unit, modifier: Modifier = Modifier) {
  if (images.isEmpty() && preparing == 0) return
  val theme = Fast.theme
  var viewing by remember { mutableStateOf<String?>(null) }
  Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    for (image in images) {
      key(image.id) {
        Box {
          ImageThumb("local/${image.id}", TRAY_CELL, image.name, onTap = { viewing = image.id }) { image.thumbPath }
          PressFade(onClick = { onRemove(image.id) }, modifier = Modifier.align(Alignment.TopEnd).size(theme.size.iconSmall * 2), label = "Remove ${image.name}") {
            Box(Modifier.size(theme.size.iconSmall + 4.dp).background(theme.colors.floatingFill, theme.radius.bubbleShape), contentAlignment = Alignment.Center) {
              Icon(Glyphs.Close, theme.colors.foreground, theme.size.iconSmall)
            }
          }
        }
      }
    }
    repeat(preparing) { Box(Modifier.size(TRAY_CELL).clip(theme.radius.bubbleShape).background(theme.colors.subtle).semantics { contentDescription = "Preparing an image" }) }
  }
  images.firstOrNull { it.id == viewing }?.let { image -> ImageViewer(image.id, { image.path }, onClose = { viewing = null }) }
}

/**
 * The images of one message in the transcript, each known by the host's id for it, so an edit elsewhere that removes or
 * moves one never shows another in its place. Each opens full screen on a tap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MessageImages(messageId: String, chips: List<AttachmentChip>, modifier: Modifier = Modifier) {
  val pictures = LocalPictures.current ?: return
  val host = LocalImageHost.current ?: return
  if (chips.none { it.isImage }) return
  var viewing by rememberSaveable(messageId) { mutableStateOf<String?>(null) }
  var tapped by remember(messageId) { mutableStateOf(emptyList<AttachmentChip>()) }
  FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(Fast.space.unit * 2), verticalArrangement = Arrangement.spacedBy(Fast.space.unit * 2)) {
    for (chip in chips) {
      if (!chip.isImage) continue
      key(chip.id) {
        val ref = imageRef(messageId, chip)
        val open = {
          viewing = chip.id
          tapped = chips
        }
        ImageThumb(hostImageKey(host, chip.id), THUMB_CELL, chip.name, onTap = open, onUnreadable = { pictures.unreadable(host, ref) }) {
          pictures.file(host, ref)?.let { it.thumbPath ?: it.path }
        }
      }
    }
  }
  viewedImage(chips, viewing, tapped)?.let { chip ->
    val ref = imageRef(messageId, chip)
    ImageViewer(chip.id, { pictures.file(host, ref)?.path }, onClose = { viewing = null }, onUnreadable = { pictures.unreadable(host, ref) })
  }
}

private fun imageRef(messageId: String, chip: AttachmentChip) = ImageRef(messageId, chip.id, chip.name, chip.mimeType, chip.sizeBytes)

/**
 * The image the viewer shows: the one with id [viewing], or, when only the message's ids changed since it was opened from
 * [tapped] (a message landing on its host renames its images), the one in the same place. Null once that image left the
 * message.
 */
internal fun viewedImage(chips: List<AttachmentChip>, viewing: String?, tapped: List<AttachmentChip>): AttachmentChip? {
  if (viewing == null) return null
  chips.firstOrNull { it.id == viewing && it.isImage }?.let { return it }
  val place = tapped.indexOfFirst { it.id == viewing }
  val renamed = place >= 0 && chips.size == tapped.size && chips.indices.all { chips[it].sameImage(tapped[it]) }
  return if (renamed) chips[place] else null
}

private fun AttachmentChip.sameImage(other: AttachmentChip) = isImage == other.isImage && name == other.name && mimeType == other.mimeType && sizeBytes == other.sizeBytes

/** Image [key] across the whole screen. Pinch or double-tap to zoom, tap or back to close. */
@Composable
fun ImageViewer(key: String, path: suspend () -> String?, onClose: () -> Unit, onUnreadable: suspend () -> Unit = {}) {
  Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    val pictures = LocalPictures.current
    val configuration = LocalConfiguration.current
    val edge = with(LocalDensity.current) { max(configuration.screenWidthDp, configuration.screenHeightDp).dp.roundToPx() }.coerceAtMost(MAX_FULL_EDGE)
    val bitmap by
      produceState<ImageBitmap?>(null, pictures, key) {
        val file = path() ?: return@produceState
        value = pictures?.full(file, edge)
        if (value == null) onUnreadable()
      }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Box(
      Modifier
        .fillMaxSize()
        .background(Color.Black)
        .pointerInput(Unit) {
          detectTapGestures(
            onTap = { onClose() },
            onDoubleTap = {
              scale = if (scale > 1f) 1f else DOUBLE_TAP_SCALE
              offset = Offset.Zero
            },
          )
        }
        .pointerInput(Unit) {
          detectTransformGestures { _, pan, zoom, _ ->
            scale = (scale * zoom).coerceIn(1f, MAX_SCALE)
            offset = if (scale == 1f) Offset.Zero else offset + pan
          }
        },
      contentAlignment = Alignment.Center,
    ) {
      bitmap?.let {
        Image(
          it,
          null,
          Modifier.fillMaxSize().graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationX = offset.x
            translationY = offset.y
          },
          contentScale = ContentScale.Fit,
        )
      }
      PressFade(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).padding(Fast.space.unit * 8), label = "Close") {
        Icon(Glyphs.Close, Color.White, Fast.size.icon)
      }
    }
  }
}

private const val DOUBLE_TAP_SCALE = 2.5f
private const val MAX_SCALE = 6f
