package dev.deepu.fast.app.pair

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val START_WITHIN_MS = 5_000L

fun canScan(context: Context): Boolean = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

/** Looks for a pairing QR code. [onText] gives why a code it read is no pairing code, or null once one is taken. */
@Composable
fun ScanPane(onText: (String) -> String?, onType: () -> Unit, onClose: () -> Unit) {
  val theme = Fast.theme
  val context = LocalContext.current
  val activity = LocalActivity.current
  var allowed by remember { mutableStateOf(cameraAllowed(context)) }
  var resumed by remember { mutableStateOf(false) }
  var asked by rememberSaveable { mutableStateOf(false) }
  var onlySettingsCanAllow by rememberSaveable { mutableStateOf(false) }
  val permission =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      allowed = granted
      onlySettingsCanAllow = !granted && activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) != true
    }
  LifecycleResumeEffect(Unit) {
    allowed = cameraAllowed(context)
    resumed = true
    onPauseOrDispose { resumed = false }
  }
  LaunchedEffect(Unit) {
    val ask = !allowed && !asked
    asked = true
    if (ask) {
      permission.launch(Manifest.permission.CAMERA)
    }
  }
  Column(Modifier.fillMaxSize().background(theme.colors.screen)) {
    AppBar(title = "Scan QR code", subtitle = null, onBack = onClose)
    Box(
      Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars),
      contentAlignment = Alignment.Center,
    ) {
      if (allowed) {
        if (resumed) Scanner(onText, onType)
      } else if (asked) {
        EmptyState("The camera is off for this app", "Allow it to scan the code, or type the address and code instead.", Modifier.verticalScroll(rememberScrollState())) {
          Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
            if (onlySettingsCanAllow) {
              FastButton("Open Android settings", ButtonTone.Primary, onClick = { activity?.let(::openAppSettings) })
            } else {
              FastButton("Allow camera", ButtonTone.Primary, onClick = { permission.launch(Manifest.permission.CAMERA) })
            }
            FastButton("Type it instead", ButtonTone.Secondary, onClick = onType)
          }
        }
      }
    }
  }
}

private fun cameraAllowed(context: Context) = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun openAppSettings(activity: Activity) =
  activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)))

@Composable
private fun Scanner(onText: (String) -> String?, onType: () -> Unit) {
  val theme = Fast.theme
  val context = LocalContext.current
  val currentOnText by rememberUpdatedState(onText)
  var camera by remember { mutableStateOf<QrCamera?>(null) }
  var failed by remember { mutableStateOf(false) }
  var tries by remember { mutableIntStateOf(0) }
  var refusal by remember { mutableStateOf<String?>(null) }
  LaunchedEffect(tries) {
    failed = false
    camera = null
    camera =
      try {
        withContext(Dispatchers.IO) { QrCamera.find(context) }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        null
      }
    failed = camera == null
  }
  if (failed) {
    EmptyState("The camera could not start", "Another app may be using it. Try again, or type the address and code instead.", Modifier.verticalScroll(rememberScrollState())) {
      Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
        FastButton("Try again", ButtonTone.Primary, onClick = { tries++ })
        FastButton("Type it instead", ButtonTone.Secondary, onClick = onType)
      }
    }
    return
  }
  val shown = camera ?: return
  val view = LocalView.current
  var started by remember(shown, tries) { mutableStateOf(false) }
  LaunchedEffect(shown, tries) {
    delay(START_WITHIN_MS)
    if (!started) failed = true
  }
  val displayDegrees = remember(LocalConfiguration.current) { (context.display?.rotation ?: 0) * 90 }
  Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(theme.space.cardGap)) {
    key(shown, tries) {
      AndroidExternalSurface(
        // A SurfaceView makes its surface just before a frame is drawn, and nothing else on this still screen asks for one.
        Modifier.weight(1f, fill = false).aspectRatio(shown.aspect(displayDegrees)).onPlaced { view.postInvalidateOnAnimation() }.semantics { contentDescription = "Camera" },
        surfaceSize = IntSize(shown.frame.width, shown.frame.height),
      ) {
        onSurface { surface, _, _ ->
          started = true
          try {
            shown.watch(surface) { text ->
              refusal = currentOnText(text)
              refusal == null
            }
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (_: Exception) {
            failed = true
          }
        }
      }
    }
    Txt(
      refusal ?: "Point the camera at the QR code on your computer.",
      theme.type.footnote,
      if (refusal != null) theme.colors.dangerForeground else theme.colors.foregroundMuted,
      Modifier.padding(horizontal = theme.space.gutter).padding(bottom = theme.space.gutter),
    )
  }
}
