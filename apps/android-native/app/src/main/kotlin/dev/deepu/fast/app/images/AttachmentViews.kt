package dev.deepu.fast.app.images

import android.net.Uri
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.ui.HostedOverlay
import dev.deepu.fast.app.files.FileGlyphs
import dev.deepu.fast.app.files.Notice
import dev.deepu.fast.app.files.RichPreview
import dev.deepu.fast.app.files.byteWords
import dev.deepu.fast.app.files.tell
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.rememberQuickSheet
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

internal class AttachmentPicker(
  val open: (() -> Unit)?,
  val limits: AttachmentLimits?,
  val photos: (() -> Unit)?,
  val camera: (() -> Unit)?,
  val files: (() -> Unit)?,
  private val busy: () -> Boolean,
) {
  val preparing get() = busy()
}

@Composable
internal fun rememberAttachmentPicker(core: T3Core, environment: EnvironmentId, draft: String, room: Int, ready: Boolean, attach: (List<ImageSource>) -> Deferred<Intake>): AttachmentPicker {
  val context = LocalContext.current
  val pictures = LocalPictures.current
  val scope = rememberCoroutineScope()
  val shell = core.shell(environment)
  val session = shell?.let { flow ->
    remember(flow) { flow.map { it.confirmedSession }.distinctUntilChanged() }
      .collectAsStateWithLifecycle(flow.value.confirmedSession).value
  }
  var capabilities by remember(core, environment, session) { mutableStateOf<AttachmentLimits?>(null) }
  var restoring by rememberSaveable { mutableStateOf(false) }
  var resultLimits by remember(environment, draft) { mutableStateOf<AttachmentLimits?>(null) }
  val limits = if (restoring) resultLimits else capabilities
  var pending by remember { mutableIntStateOf(0) }
  var validating by remember(environment, draft, session) { mutableStateOf(false) }
  val destination = arrayListOf(environment.value, draft)
  val current by rememberUpdatedState(Triple(environment, draft, ready && room > 0))
  fun refreshResult() {
    resultLimits = null
    restoring = true
  }
  BackHandler(restoring) { resultLimits = AttachmentLimits.NONE }
  LaunchedEffect(core, environment, draft, restoring) {
    if (restoring) {
      withContext(Dispatchers.IO) { delay(10_000) }
      if (resultLimits == null) resultLimits = AttachmentLimits.NONE
    }
  }
  LaunchedEffect(core, environment, draft, restoring, ready) {
    if (restoring && ready && resultLimits == null) {
      val policy = core.attachmentLimits(environment, waitForConnection = true)
      if (resultLimits == null) resultLimits = policy
    }
  }
  var refresh by remember { mutableIntStateOf(0) }
  LaunchedEffect(core, environment, session, ready, refresh) {
    if (ready && session != null && capabilities?.images != true) {
      capabilities = withTimeoutOrNull(10_000) { core.attachmentLimits(environment) } ?: AttachmentLimits.NONE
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
      if (!ready || !policy.images || pictures == null || room <= 0) tell(context, "Photos cannot be added to this message.")
      else {
        if (result.size > room) tell(context, "Only the first $room items fit in this message.")
        take(pictures.sharedSources(result.take(room), policy))
      }
    }
    selection = null
    restoring = false
  }
  val camera = rememberCameraCapture(room, limits, ::refreshResult, { restoring = false }, destination, ::take)
  val files = rememberDocumentPicker(room, limits, ::refreshResult, { restoring = false }, destination, ::take)
  val available = room > 0 && !restoring && pending == 0 && !validating
  fun verified(action: (() -> Unit)?, file: Boolean = false): (() -> Unit)? {
    if (!ready || !available || session == null || action == null) return null
    return {
      if (!validating) {
        validating = true
        scope.launch {
          try {
            val fresh = withTimeoutOrNull(10_000) { core.attachmentLimits(environment) } ?: AttachmentLimits.NONE
            if (shell.value.confirmedSession !== session || current != Triple(environment, draft, true)) return@launch
            capabilities = fresh
            if (fresh.images && (!file || fresh.fileBytes != null)) action()
            else tell(context, "This attachment source is no longer available.")
          } finally {
            validating = false
          }
        }
      }
    }
  }
  val photoAction = verified(photos)
  val cameraAction = verified(camera)
  val fileAction = verified(files, file = true)
  val show = rememberQuickSheet { close -> AttachmentRows(photoAction, cameraAction, fileAction, close) }
  val open = {
    if (capabilities?.images != true) refresh++
    show()
  }
  return AttachmentPicker(open.takeIf { available }, limits, photoAction, cameraAction, fileAction) {
    restoring || pending > 0 || validating
  }
}

@Composable
@NonRestartableComposable
internal fun AttachmentActions(photos: (() -> Unit)?, camera: (() -> Unit)?, files: (() -> Unit)?, onClose: () -> Unit) {
  @Composable
  fun option(label: String, action: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().tap(enabled = action != null) { onClose(); action?.invoke() }
      .heightIn(min = Fast.size.touch), verticalAlignment = Alignment.CenterVertically) {
      Txt(label, Fast.type.body, if (action == null) Fast.colors.foregroundMuted else Fast.colors.foreground)
    }
  }
  option("Photos", photos)
  option("Camera", camera)
  option("Files", files)
}

@Composable
@NonRestartableComposable
fun AttachmentActionSheet(photos: (() -> Unit)?, camera: (() -> Unit)?, files: (() -> Unit)?, onClose: () -> Unit) {
  dev.deepu.fast.app.ui.FastSheet(true, onClose) { AttachmentRows(photos, camera, files, onClose) }
}

@Composable
@NonRestartableComposable
private fun AttachmentRows(photos: (() -> Unit)?, camera: (() -> Unit)?, files: (() -> Unit)?, onClose: () -> Unit) {
  Column(Modifier.padding(horizontal = Fast.space.gutter)) {
    AttachmentActions(photos, camera, files, onClose)
    Row(Modifier.fillMaxWidth().tap(onClick = onClose).heightIn(min = Fast.size.touch),
      verticalAlignment = Alignment.CenterVertically) {
      Txt("Cancel", Fast.type.body, Fast.colors.foreground)
    }
  }
}

@Composable
@NonRestartableComposable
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
    HostedOverlay(true, close) {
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
