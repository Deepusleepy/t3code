package dev.deepu.fast.app.images

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.compositionLocalWithComputedDefaultOf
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
import dev.deepu.fast.app.ui.HostedOverlay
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

internal val LocalPicturesFactory = staticCompositionLocalOf<(() -> Pictures)?> { null }

val LocalPictures = compositionLocalWithComputedDefaultOf<Pictures?> {
  LocalPicturesFactory.currentValue?.invoke()
}

/** The host the shown thread lives on, so a message's images can be found. */
val LocalImageHost = staticCompositionLocalOf<EnvironmentId?> { null }

val LocalConserveData = staticCompositionLocalOf { false }

private val THUMB_CELL = 96.dp
private val TRAY_CELL = 96.dp
private const val MAX_FULL_EDGE = 4096
private const val LOW_DATA_AUTO_IMAGE_BYTES = 128L * 1024

@Composable
fun ImageThumb(
  key: String, size: Dp, label: String, onTap: () -> Unit, modifier: Modifier = Modifier,
  onUnreadable: suspend () -> Unit = {}, maxHeight: Dp = size, path: suspend () -> String?,
) {
  val pictures = LocalPictures.current
  val edge = with(LocalDensity.current) { maxHeight.roundToPx().coerceIn(1, ImagePrep.THUMB_EDGE) }
  var tries by remember(key) { mutableIntStateOf(0) }
  var failed by remember(key) { mutableStateOf(false) }
  var broken by remember(key) { mutableStateOf(false) }
  val bitmap by
    produceState(pictures?.cached(key), key, pictures, tries) {
      if (pictures == null) return@produceState
      value?.let { return@produceState pictures.rename(key, it) }
      failed = false
      if (broken) onUnreadable()
      val file = path()
      value = file?.let { pictures.thumb(key, it, edge) }
      broken = file != null && value == null
      failed = value == null
    }
  val theme = Fast.theme
  val ratio = bitmap?.let { it.width.toFloat() / it.height } ?: 1f
  val height = if (ratio < 1f) minOf(maxHeight, size / ratio) else size
  val width = if (height > size) (height * ratio).coerceIn(minOf(size, 48.dp), size) else size
  Box(
    modifier.size(width, height).clip(theme.radius.bubbleShape).background(theme.colors.subtle)
      .tap { if (failed) tries++ else onTap() }.semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
  ) {
    bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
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
        SteppedShimmer("Preparing…", theme.type.caption, Modifier.semantics { contentDescription = "Preparing an attachment" })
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
@NonRestartableComposable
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
@NonRestartableComposable
fun UnreadImages(onRetry: () -> Unit, modifier: Modifier = Modifier) {
  val theme = Fast.theme
  Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
    Txt("Could not read the attachments saved with this draft. They are kept and will not be sent.", theme.type.labelMedium, theme.colors.dangerForeground, Modifier.weight(1f), maxLines = 3)
    Txt("Try again", theme.type.labelMedium, theme.colors.foreground, Modifier.tap(onClick = onRetry).padding(vertical = theme.space.unit * 2), maxLines = 1)
  }
}

/** The images of one message in the transcript. Each opens full screen on a tap. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MessageImages(messageId: String, chips: List<AttachmentChip>, modifier: Modifier = Modifier) {
  val pictures = LocalPictures.current ?: return
  val host = LocalImageHost.current ?: return
  val conserveData = LocalConserveData.current
  if (chips.isEmpty()) return
  var viewing by rememberSaveable(messageId) { mutableStateOf<String?>(null) }
  FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(Fast.space.unit * 2), verticalArrangement = Arrangement.spacedBy(Fast.space.unit * 2)) {
    for (chip in chips) {
      key(chip.place) {
        if (chip.isPicture) {
          val ref = chip.refIn(messageId)
          val imageKey = hostImageKey(host, chip.id)
          val defer = conserveData && chip.sizeBytes > LOW_DATA_AUTO_IMAGE_BYTES && !ImageRules.isLocal(chip.id) && pictures.cached(imageKey) == null
          if (defer) {
            LowDataImageThumb(imageKey, host, ref, chip, pictures, onOpen = { viewing = chip.place })
          } else {
            ImageThumb(imageKey, THUMB_CELL, chip.name, onTap = { viewing = chip.place }, maxHeight = 144.dp, onUnreadable = { pictures.unreadable(host, ref) }) {
              pictures.file(host, ref)?.let { it.thumbPath ?: it.path }
            }
          }
        } else AttachmentChip(messageId, chip)
      }
    }
  }
  if (viewing != null) chips.firstOrNull { it.isPicture && it.place == viewing }?.let { chip ->
    val ref = chip.refIn(messageId)
    key(viewing) { ImageViewer({ pictures.file(host, ref)?.path }, onClose = { viewing = null }, onUnreadable = { pictures.unreadable(host, ref) }) }
  }
}

private val AttachmentChip.isPicture: Boolean
  get() = isImage && (!ImageRules.isLocal(id) || mimeType in ImageRules.MIME_TYPES)

@Composable
private fun LowDataImageThumb(
  key: String,
  host: EnvironmentId,
  ref: ImageRef,
  chip: AttachmentChip,
  pictures: Pictures,
  onOpen: () -> Unit,
) {
  var approved by rememberSaveable(key) { mutableStateOf(false) }
  val cachedPath by produceState<String?>(null, key, host, ref, approved) {
    if (!approved) {
      value = pictures.cachedFile(host, ref)?.let { it.thumbPath ?: it.path }
    }
  }
  if (approved || cachedPath != null) {
    ImageThumb(key, THUMB_CELL, chip.name, onTap = onOpen, maxHeight = 144.dp, onUnreadable = { pictures.unreadable(host, ref) }) {
      cachedPath ?: pictures.file(host, ref)?.let { it.thumbPath ?: it.path }
    }
    return
  }
  val theme = Fast.theme
  Box(
    Modifier
      .size(THUMB_CELL)
      .clip(theme.radius.bubbleShape)
      .background(theme.colors.subtle)
      .tap { approved = true }
      .semantics { contentDescription = chip.name },
    contentAlignment = Alignment.Center,
  ) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(theme.space.unit / 2)) {
      Txt(compactImageBytes(chip.sizeBytes), theme.type.labelMedium, theme.colors.foreground, maxLines = 1)
      Txt("Tap to load", theme.type.caption, theme.colors.foregroundMuted, maxLines = 1)
    }
  }
}

private fun compactImageBytes(bytes: Long): String =
  when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "${(bytes + 512L) / 1024L} KB"
    else -> "$bytes B"
  }

internal fun AttachmentChip.refIn(messageId: String) = ImageRef(messageId, id, name, mimeType, sizeBytes, sentAs)

/** Where this picture sits in its message: as sent while that is sure, so it keeps its cell and viewer when the host gives it another id. */
private val AttachmentChip.place: String
  get() = sentAs?.let { "sent/$it" } ?: "host/$id"

/** One image across the whole screen. Pinch or double-tap to zoom, tap or back to close. */
@Composable
fun ImageViewer(path: suspend () -> String?, onClose: () -> Unit, onUnreadable: suspend () -> Unit = {}) {
  HostedOverlay(true, onClose) {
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
