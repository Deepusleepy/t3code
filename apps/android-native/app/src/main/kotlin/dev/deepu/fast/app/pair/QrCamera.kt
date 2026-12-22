package dev.deepu.fast.app.pair

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import java.io.IOException
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** The camera that looks away from the user, showing itself on a surface and reading QR codes from what it sees. */
internal class QrCamera
private constructor(
  private val manager: CameraManager,
  private val id: String,
  private val sensorDegrees: Int,
  private val autofocuses: Boolean,
  val frame: Size,
) {
  /** Width over height of the picture as the user sees it on a display turned [displayDegrees]. */
  fun aspect(displayDegrees: Int): Float {
    val upright = (sensorDegrees - displayDegrees) % 180 == 0
    return if (upright) frame.width.toFloat() / frame.height else frame.height.toFloat() / frame.width
  }

  /**
   * Shows the camera on [preview] and gives [take] every code it reads, on the caller's thread, until one is taken. Throws when the
   * camera cannot start or is taken away. The camera is opened, read and closed on a thread of its own, gone when this returns.
   */
  suspend fun watch(preview: Surface, take: (String) -> Boolean) {
    val caller = checkNotNull(currentCoroutineContext()[ContinuationInterceptor])
    val thread = HandlerThread("qr-camera").apply { start() }
    try {
      val handler = Handler(thread.looper)
      withContext(handler.asCoroutineDispatcher()) { run(preview, handler) { text -> withContext(caller) { take(text) } } }
    } finally {
      thread.quitSafely()
    }
  }

  private suspend fun run(preview: Surface, handler: Handler, take: suspend (String) -> Boolean) = coroutineScope {
    val texts = Channel<String>(Channel.CONFLATED)
    val lost = CompletableDeferred<Unit>()
    var frames: ImageReader? = null
    var device: CameraDevice? = null
    try {
      val reading = ImageReader.newInstance(frame.width, frame.height, ImageFormat.YUV_420_888, 2).also { frames = it }
      reading.setOnImageAvailableListener(readInto(texts), handler)
      val opened = withContext(NonCancellable) { open(handler, lost) }.also { device = it }
      ensureActive()
      start(opened, preview, reading.surface, handler, lost)
      val losing = launch { lost.await() }
      for (text in texts) if (take(text)) break
      losing.cancel()
    } finally {
      device?.close()
      frames?.close()
    }
  }

  private fun readInto(texts: Channel<String>): ImageReader.OnImageAvailableListener {
    val reader = QrReader()
    var readAt = 0L
    return ImageReader.OnImageAvailableListener { source ->
      source.acquireLatestImage()?.use { image ->
        val now = SystemClock.elapsedRealtime()
        if (now - readAt < READ_EVERY_MS) return@use
        readAt = now
        val brightness = image.planes[0]
        reader.read(brightness.buffer, brightness.rowStride, image.width, image.height)?.let(texts::trySend)
      }
    }
  }

  @SuppressLint("MissingPermission")
  private suspend fun open(handler: Handler, lost: CompletableDeferred<Unit>): CameraDevice =
    suspendCancellableCoroutine { waiting ->
      fun failed(camera: CameraDevice, message: String) {
        camera.close()
        val failure = IOException(message)
        if (waiting.isActive) waiting.resumeWithException(failure) else lost.completeExceptionally(failure)
      }
      manager.openCamera(
        id,
        { handler.post(it) },
        object : CameraDevice.StateCallback() {
          override fun onOpened(camera: CameraDevice) = waiting.resume(camera) { _, unused, _ -> unused.close() }

          override fun onDisconnected(camera: CameraDevice) = failed(camera, "camera disconnected")

          override fun onError(camera: CameraDevice, error: Int) = failed(camera, "camera error $error")
        },
      )
    }

  private fun start(camera: CameraDevice, preview: Surface, reading: Surface, handler: Handler, lost: CompletableDeferred<Unit>) {
    val request =
      camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
        addTarget(preview)
        addTarget(reading)
        if (autofocuses) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
      }.build()
    camera.createCaptureSession(
      SessionConfiguration(
        SessionConfiguration.SESSION_REGULAR,
        listOf(OutputConfiguration(preview), OutputConfiguration(reading)),
        { handler.post(it) },
        object : CameraCaptureSession.StateCallback() {
          override fun onConfigured(session: CameraCaptureSession) {
            try {
              session.setRepeatingRequest(request, null, handler)
            } catch (failure: Exception) {
              lost.completeExceptionally(failure)
            }
          }

          override fun onConfigureFailed(session: CameraCaptureSession) {
            lost.completeExceptionally(IOException("camera session refused"))
          }
        },
      )
    )
  }

  companion object {
    private const val READ_EVERY_MS = 120L
    private const val MAX_WIDTH = 1280
    private const val MAX_HEIGHT = 960

    /** The device's back camera, else any other, or null when it has none that can show and read frames. */
    fun find(context: Context): QrCamera? {
      val manager = context.getSystemService(CameraManager::class.java) ?: return null
      val cameras = manager.cameraIdList.map { it to manager.getCameraCharacteristics(it) }
      val (id, facts) = cameras.firstOrNull { (_, facts) -> facts[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK } ?: cameras.firstOrNull() ?: return null
      val outputs = facts[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: return null
      val shown = outputs.getOutputSizes(SurfaceHolder::class.java).orEmpty().toSet()
      val both = outputs.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter { it in shown }
      val frame = both.filter { it.width <= MAX_WIDTH && it.height <= MAX_HEIGHT }.maxByOrNull { it.width * it.height } ?: both.minByOrNull { it.width * it.height } ?: return null
      val autofocuses = facts[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
      return QrCamera(manager, id, facts[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90, autofocuses, frame)
    }
  }
}
