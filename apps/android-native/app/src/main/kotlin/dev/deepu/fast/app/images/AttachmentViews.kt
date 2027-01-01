package dev.deepu.fast.app.images

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.deepu.fast.app.files.FileGlyphs
import dev.deepu.fast.app.files.Notice
import dev.deepu.fast.app.files.RichPreview
import dev.deepu.fast.app.files.byteWords
import dev.deepu.fast.app.files.tell
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.Sheet
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.AttachmentLimits
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.attachmentLimits
import dev.deepu.fast.core.present.AttachmentChip as Chip
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

internal class AttachmentPicker(val open: (() -> Unit)?, private val busy: () -> Boolean) {
  val preparing get() = busy()
}

@Composable
internal fun rememberAttachmentPicker(core: T3Core, environment: EnvironmentId, draft: String, room: Int, ready: Boolean, attach: (List<ImageSource>) -> Deferred<Intake>): AttachmentPicker {
  val context = LocalContext.current
  val pictures = LocalPictures.current
  val scope = rememberCoroutineScope()
  var open by remember(environment) { mutableStateOf(false) }
  var limits by remember(environment) { mutableStateOf<AttachmentLimits?>(null) }
  var restoring by rememberSaveable(environment) { mutableStateOf(false) }
  var pending by remember { mutableIntStateOf(0) }
  var checking by remember(environment) { mutableStateOf(false) }
  fun refreshResult() {
    limits = null
    restoring = true
  }
  LaunchedEffect(open, environment, restoring) {
    if (open || restoring) {
      checking = true
      limits = core.attachmentLimits(environment, waitForConnection = restoring)
      checking = false
    }
  }
  fun take(sources: List<ImageSource>): Deferred<Intake> {
    val intake = attach(sources)
    pending++
    scope.launch {
      try {
        val result = intake.await()
        if (result.unusable + result.noRoom + result.notKept > 0) tell(context, "Some attachments could not be read, were too large or no longer fit.")
      } finally {
        pending--
      }
    }
    return intake
  }
  var photoHost by rememberSaveable { mutableStateOf<String?>(null) }
  var photoDraft by rememberSaveable { mutableStateOf<String?>(null) }
  var selection by rememberSaveable { mutableStateOf<ArrayList<Uri>?>(null) }
  val pickPhotos = rememberImagePicker(if (limits?.images == true && pictures != null) room else 0, video = limits?.fileBytes != null) { uris ->
    selection = ArrayList(uris.take(ImageRules.MAX_PER_MESSAGE + 1))
    refreshResult()
  }
  val photos = pickPhotos?.let { launch ->
    {
      photoHost = environment.value
      photoDraft = draft
      launch()
    }
  }
  LaunchedEffect(selection, environment, draft, limits, ready, room, pictures) {
    val result = selection ?: return@LaunchedEffect
    if (photoHost != environment.value || photoDraft != draft) {
      tell(context, "The destination changed. Pick the photos again.")
    } else {
      val policy = limits ?: return@LaunchedEffect
      if (!ready) return@LaunchedEffect
      if (!policy.images || pictures == null || room <= 0) tell(context, "Photos cannot be added to this message.")
      else {
        if (result.size > room) tell(context, "Only the first $room items fit in this message.")
        take(pictures.sharedSources(result.take(room), policy))
      }
    }
    selection = null
    restoring = false
  }
  val camera = rememberCameraCapture(room, limits, ::refreshResult, { restoring = false }, ::take)
  val files = rememberDocumentPicker(room, limits, ::refreshResult, { restoring = false }, ::take)
  if (open) AttachmentActionSheet(photos, camera, files, onClose = { open = false }, checking = checking)
  val launch: (() -> Unit)? = if (room <= 0 || restoring || pending > 0) null else ({
    checking = true
    open = true
  })
  return AttachmentPicker(launch) { restoring || pending > 0 }
}

@Composable
fun AttachmentActionSheet(photos: (() -> Unit)?, camera: (() -> Unit)?, files: (() -> Unit)?, onClose: () -> Unit, checking: Boolean = false) {
  dev.deepu.fast.app.ui.FastSheet(true, onClose) {
    Column(Modifier.padding(horizontal = Fast.space.gutter)) {
      @Composable
      fun option(label: String, action: (() -> Unit)?) {
        if (action == null) return
        Row(Modifier.fillMaxWidth().tap { onClose(); action() }.heightIn(min = Fast.size.touch), verticalAlignment = Alignment.CenterVertically) {
          Txt(label, Fast.type.body, Fast.colors.foreground)
        }
      }
      when {
        checking -> Txt("Checking available attachments…", Fast.type.body, Fast.colors.foregroundMuted)
        photos == null && camera == null && files == null -> Txt("Attachments are unavailable on this host.", Fast.type.body, Fast.colors.foregroundMuted)
        else -> {
          option("Photos", photos)
          option("Camera", camera)
          option("Files", files)
        }
      }
      option("Cancel") {}
    }
  }
}

@Composable
fun AttachmentChip(messageId: String, chip: Chip, modifier: Modifier = Modifier) {
  val pictures = LocalPictures.current
  val host = LocalImageHost.current
  DocumentChip(chip.id, chip.name, chip.mimeType, chip.sizeBytes, modifier) {
    if (host == null) null else pictures?.file(host, chip.refIn(messageId))?.path
  }
}

@Composable
internal fun DocumentChip(id: String, name: String, mime: String, bytes: Long, modifier: Modifier = Modifier, file: suspend () -> String?) {
  var viewing by rememberSaveable(id) { mutableStateOf(false) }
  Row(
    modifier.widthIn(max = Fast.space.unit * 64).background(Fast.colors.subtle, Fast.radius.bubbleShape)
      .tap { viewing = true }.heightIn(min = Fast.size.touch).padding(Fast.space.unit * 3),
    Arrangement.spacedBy(Fast.space.unit * 2),
    Alignment.CenterVertically,
  ) {
    Icon(FileGlyphs.File, Fast.colors.iconMuted, Fast.size.iconSmall)
    Column(Modifier.weight(1f, fill = false)) {
      Txt(name, Fast.type.labelMedium, Fast.colors.foreground, maxLines = 2)
      Txt(byteWords(bytes), Fast.type.caption, Fast.colors.foregroundMuted)
    }
  }
  if (viewing) {
    val close = { viewing = false }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
      var path by remember(id) { mutableStateOf<String?>(null) }
      var failed by remember(id) { mutableStateOf(false) }
      var attempt by remember { mutableIntStateOf(0) }
      LaunchedEffect(id, attempt) {
        failed = false
        path = file()
        failed = path == null
      }
      Column(Modifier.fillMaxSize().background(Fast.colors.screen)) {
        AppBar(name, byteWords(bytes), close)
        val local = path
        when {
          local != null -> RichPreview(File(local), name, mime = mime)
          failed -> Notice("Could not load this attachment.", action = "Try again") { attempt++ }
          else -> Notice("Loading…")
        }
      }
    }
  }
}
