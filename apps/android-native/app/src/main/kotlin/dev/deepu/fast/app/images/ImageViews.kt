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
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.SteppedShimmer
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.isDocument
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.present.AttachmentChip
import kotlin.math.max

val LocalPictures = staticCompositionLocalOf<Pictures?> { null }

/** The host the shown thread lives on, so a message's images can be found. */
val LocalImageHost = staticCompositionLocalOf<EnvironmentId?> { null }

private val THUMB_CELL = 96.dp
private val TRAY_CELL = 96.dp
private const val MAX_FULL_EDGE = 4096

/**
 * One image drawn from [path], cut to a square of [size]. [path] runs once per [key] when the picture is not already held. One
 * that could not be had shows a retry mark, and a tap on it tries again instead of calling [onTap]. When there was a file that
 * could not be decoded, the tap gives it to [onUnreadable] first, so only a tap replaces it and scrolling never does. A new
 * [key] in the same place is the same picture under a new name; another picture needs its own place.
 */
@Composable
fun ImageThumb(key: String, size: Dp, label: String, onTap: () -> Unit, modifier: Modifier = Modifier, onUnreadable: suspend () -> Unit = {}, path: suspend () -> String?) {
  val pictures = LocalPictures.current
  val edge = with(LocalDensity.current) { size.roundToPx().coerceIn(1, ImagePrep.THUMB_EDGE) }
  var tries by remember(key) { mutableIntStateOf(0) }
  var failed by remember(key) { mutableStateOf(false) }
  var broken by remember(key) { mutableStateOf(false) }
  val bitmap by
    produceState(pictures?.cached(key), key, pictures, tries) {
      if (pictures == null) return@produceState
      value?.let { return@produceState pictures.rename(key, it) }
      if (broken) onUnreadable()
      val file = path()
      value = file?.let { pictures.thumb(key, it, edge) }
      broken = file != null && value == null
      failed = value == null
    }
  val theme = Fast.theme
  Box(
    modifier.size(size).clip(theme.radius.bubbleShape).background(theme.colors.subtle).tap { if (failed) tries++ else onTap() }.semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
  ) {
    bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    if (failed) Icon(Glyphs.Refresh, theme.colors.foregroundMuted, theme.size.iconSmall)
    else if (bitmap == null && size >= THUMB_CELL) SteppedShimmer("Loading…", theme.type.caption)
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
          if (image.isDocument) DocumentChip(image.id, image.name, image.mimeType, image.sizeBytes, Modifier.padding(end = theme.space.unit * 4)) { image.path }
          else ImageThumb("local/${image.id}", TRAY_CELL, image.name, onTap = { viewing = image.id }) { image.thumbPath }
          RemoveImage(image.name, Modifier.align(Alignment.TopEnd)) { onRemove(image.id) }
        }
      }
    }
    repeat(preparing) {
      Box(Modifier.size(TRAY_CELL).clip(theme.radius.bubbleShape).background(theme.colors.subtle), contentAlignment = Alignment.Center) {
        SteppedShimmer("Preparing…", theme.type.caption, Modifier.semantics { contentDescription = "Preparing an image" })
      }
    }
  }
  images.firstOrNull { it.id == viewing }?.let { image -> key(image.id) { ImageViewer({ image.path }, onClose = { viewing = null }) } }
}

@Composable
fun QueuedImageTray(messageId: String, chips: List<AttachmentChip>, onRemove: (String) -> Unit, modifier: Modifier = Modifier) {
  if (chips.isEmpty()) return
  Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Fast.space.unit * 2)) {
    for (chip in chips) {
      key(chip.id) {
        Box {
          if (chip.isPicture) QueuedThumb(messageId, chip, TRAY_CELL)
          else AttachmentChip(messageId, chip, Modifier.padding(end = Fast.space.unit * 4))
          RemoveImage(chip.name, Modifier.align(Alignment.TopEnd)) { onRemove(chip.id) }
        }
      }
    }
  }
}

@Composable
fun QueuedThumb(messageId: String, chip: AttachmentChip, size: Dp, modifier: Modifier = Modifier) {
  val pictures = LocalPictures.current ?: return
  val host = LocalImageHost.current ?: return
  val ref = chip.refIn(messageId)
  var viewing by remember(chip.id) { mutableStateOf(false) }
  ImageThumb(hostImageKey(host, chip.id), size, chip.name, onTap = { viewing = true }, modifier = modifier, onUnreadable = { pictures.unreadable(host, ref) }) { pictures.file(host, ref)?.let { it.thumbPath ?: it.path } }
  if (viewing) ImageViewer({ pictures.file(host, ref)?.path }, onClose = { viewing = false }, onUnreadable = { pictures.unreadable(host, ref) })
}

@Composable
private fun RemoveImage(name: String, modifier: Modifier, onRemove: () -> Unit) {
  val theme = Fast.theme
  Pressable(onClick = onRemove, modifier = modifier.size(theme.size.iconSmall * 2), label = "Remove $name") {
    Box(Modifier.size(theme.size.iconSmall + 4.dp).background(theme.colors.floatingFill, theme.radius.bubbleShape), contentAlignment = Alignment.Center) {
      Icon(Glyphs.Close, theme.colors.foreground, theme.size.iconSmall)
    }
  }
}

/** Says that images stored for a draft could not be read and are kept, with a way to try again. */
@Composable
fun UnreadImages(onRetry: () -> Unit, modifier: Modifier = Modifier) {
  val theme = Fast.theme
  Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
    Txt("Could not read the images saved with this draft. They are kept and will not be sent.", theme.type.labelMedium, theme.colors.dangerForeground, Modifier.weight(1f), maxLines = 3)
    Txt("Try again", theme.type.labelMedium, theme.colors.foreground, Modifier.tap(onClick = onRetry).padding(vertical = theme.space.unit * 2), maxLines = 1)
  }
}

/** The images of one message in the transcript. Each opens full screen on a tap. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MessageImages(messageId: String, chips: List<AttachmentChip>, modifier: Modifier = Modifier) {
  val pictures = LocalPictures.current ?: return
  val host = LocalImageHost.current ?: return
  val images = chips.filter { it.isImage }
  if (images.isEmpty()) return
  var viewing by rememberSaveable(messageId) { mutableStateOf<String?>(null) }
  FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(Fast.space.unit * 2), verticalArrangement = Arrangement.spacedBy(Fast.space.unit * 2)) {
    for (chip in images) {
      key(chip.place) {
        if (chip.isPicture) {
          val ref = chip.refIn(messageId)
          ImageThumb(hostImageKey(host, chip.id), THUMB_CELL, chip.name, onTap = { viewing = chip.place }, onUnreadable = { pictures.unreadable(host, ref) }) {
            pictures.file(host, ref)?.let { it.thumbPath ?: it.path }
          }
        } else AttachmentChip(messageId, chip)
      }
    }
  }
  images.firstOrNull { it.isPicture && it.place == viewing }?.let { chip ->
    val ref = chip.refIn(messageId)
    key(viewing) { ImageViewer({ pictures.file(host, ref)?.path }, onClose = { viewing = null }, onUnreadable = { pictures.unreadable(host, ref) }) }
  }
}

private val AttachmentChip.isPicture: Boolean
  get() = isImage && (!ImageRules.isLocal(id) || mimeType in ImageRules.MIME_TYPES)

internal fun AttachmentChip.refIn(messageId: String) = ImageRef(messageId, id, name, mimeType, sizeBytes, sentAs)

/** Where this picture sits in its message: as sent while that is sure, so it keeps its cell and viewer when the host gives it another id. */
private val AttachmentChip.place: String
  get() = sentAs?.let { "sent/$it" } ?: "host/$id"

/** One image across the whole screen. Pinch or double-tap to zoom, tap or back to close. */
@Composable
fun ImageViewer(path: suspend () -> String?, onClose: () -> Unit, onUnreadable: suspend () -> Unit = {}) {
  Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    val pictures = LocalPictures.current
    val configuration = LocalConfiguration.current
    val edge = with(LocalDensity.current) { max(configuration.screenWidthDp, configuration.screenHeightDp).dp.roundToPx() }.coerceAtMost(MAX_FULL_EDGE)
    val bitmap by
      produceState<ImageBitmap?>(null, pictures) {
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
      Pressable(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).padding(Fast.space.unit * 8), label = "Close") {
        Icon(Glyphs.Close, Color.White, Fast.size.icon)
      }
    }
  }
}

private const val DOUBLE_TAP_SCALE = 2.5f
private const val MAX_SCALE = 6f
