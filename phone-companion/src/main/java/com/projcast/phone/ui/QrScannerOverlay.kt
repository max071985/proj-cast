package com.projcast.phone.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.projcast.phone.data.PairingQrParser
import com.projcast.phone.data.PairingQrPayload
import com.projcast.phone.data.QrFrameDecoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

@Composable
fun QrScannerOverlay(
    onDismiss: () -> Unit,
    onQrScanned: (PairingQrPayload) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var torchEnabled by remember { mutableStateOf(false) }
    var torchSupported by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("Point camera at the QR code on your projector") }
    var errorText by remember { mutableStateOf<String?>(null) }

    val controller = remember {
        QrCameraController(
            context = context,
            mainHandler = mainHandler,
            onTorchSupport = { torchSupported = it },
            onNonProjCastQr = {
                statusText = "Not a ProjCast QR code — scan the projector pairing QR"
            },
            onError = { errorText = it },
            onDecoded = onQrScanned
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                controller.stopCamera()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.release()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                surface: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                controller.startCamera(this@apply, width, height)
                            }

                            override fun onSurfaceTextureSizeChanged(
                                surface: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                controller.updatePreviewTransform(this@apply, width, height)
                            }

                            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                controller.stopCamera()
                                return true
                            }

                            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            // Viewfinder cutout + corner brackets
            Canvas(modifier = Modifier.fillMaxSize()) {
                val boxSize = (size.minDimension * 0.66f).coerceIn(220f, 760f)
                val left = (size.width - boxSize) / 2f
                val top = (size.height - boxSize) / 2f
                val right = left + boxSize
                val bottom = top + boxSize
                val corner = 28.dp.toPx()

                val hole = Path().apply {
                    addRoundRect(
                        RoundRect(
                            rect = Rect(left, top, right, bottom),
                            cornerRadius = CornerRadius(corner, corner)
                        )
                    )
                }

                clipPath(hole, clipOp = ClipOp.Difference) {
                    drawRect(Color.Black.copy(alpha = 0.62f))
                }

                drawRoundRect(
                    color = Color.White.copy(alpha = 0.35f),
                    topLeft = Offset(left, top),
                    size = androidx.compose.ui.geometry.Size(boxSize, boxSize),
                    cornerRadius = CornerRadius(corner, corner),
                    style = Stroke(width = 2.dp.toPx())
                )

                val bracketLen = 34.dp.toPx()
                val strokeW = 4.dp.toPx()
                val accent = Color(0xFFA970FF)

                // Top-left
                drawLine(accent, Offset(left, top + bracketLen), Offset(left, top + corner * 0.35f), strokeW, StrokeCap.Round)
                drawLine(accent, Offset(left + corner * 0.35f, top), Offset(left + bracketLen, top), strokeW, StrokeCap.Round)
                // Top-right
                drawLine(accent, Offset(right - bracketLen, top), Offset(right - corner * 0.35f, top), strokeW, StrokeCap.Round)
                drawLine(accent, Offset(right, top + corner * 0.35f), Offset(right, top + bracketLen), strokeW, StrokeCap.Round)
                // Bottom-left
                drawLine(accent, Offset(left, bottom - bracketLen), Offset(left, bottom - corner * 0.35f), strokeW, StrokeCap.Round)
                drawLine(accent, Offset(left + corner * 0.35f, bottom), Offset(left + bracketLen, bottom), strokeW, StrokeCap.Round)
                // Bottom-right
                drawLine(accent, Offset(right - bracketLen, bottom), Offset(right - corner * 0.35f, bottom), strokeW, StrokeCap.Round)
                drawLine(accent, Offset(right, bottom - corner * 0.35f), Offset(right, bottom - bracketLen), strokeW, StrokeCap.Round)
            }

            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalIconButton(
                    onClick = onDismiss,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = Color.Black.copy(alpha = 0.55f),
                        contentColor = Color.White
                    )
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close scanner")
                }

                Surface(
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.55f)
                ) {
                    Text(
                        text = "Scan Projector QR",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }

                if (torchSupported) {
                    FilledTonalIconButton(
                        onClick = {
                            torchEnabled = !torchEnabled
                            controller.setTorch(torchEnabled)
                        },
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = Color.Black.copy(alpha = 0.55f),
                            contentColor = if (torchEnabled) Color(0xFFFACC15) else Color.White
                        )
                    ) {
                        Icon(
                            imageVector = if (torchEnabled) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                            contentDescription = "Toggle flashlight"
                        )
                    }
                } else {
                    Box(modifier = Modifier.padding(24.dp))
                }
            }

            // Bottom status / error pill
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (errorText != null) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    Color.Black.copy(alpha = 0.72f)
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 24.dp, vertical = 40.dp)
            ) {
                Text(
                    text = errorText ?: statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (errorText != null) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        Color.White
                    },
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp)
                )
            }
        }
    }
}

private class QrCameraController(
    private val context: Context,
    private val mainHandler: Handler,
    private val onTorchSupport: (Boolean) -> Unit,
    private val onNonProjCastQr: () -> Unit,
    private val onError: (String) -> Unit,
    private val onDecoded: (PairingQrPayload) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val cameraLock = Any()

    @Volatile
    private var cameraActive: Boolean = false
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var previewSize: Size = Size(1280, 720)
    private var sensorOrientation: Int = 90
    private var lastDecodeAttemptMs: Long = 0L
    private val decodedOnce = AtomicBoolean(false)

    @Volatile
    private var torchOn: Boolean = false

    fun startCamera(textureView: TextureView, viewWidth: Int, viewHeight: Int) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            mainHandler.post { onError("Camera permission not granted.") }
            return
        }
        val manager = cameraManager
        if (manager == null) {
            mainHandler.post { onError("Camera service unavailable on this device.") }
            return
        }

        ensureBackgroundThread()
        synchronized(cameraLock) {
            cameraActive = true
        }

        val selected = selectBackCamera(manager)
        if (selected == null) {
            mainHandler.post { onError("No back camera found on this device.") }
            return
        }
        val (cameraId, characteristics) = selected
        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val hasFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        mainHandler.post { onTorchSupport(hasFlash) }

        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val previewChoices = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val yuvChoices = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        previewSize = chooseBestSize(previewChoices, 1280, 720)
        val analysisSize = chooseBestSize(yuvChoices, 1280, 720)

        updatePreviewTransform(textureView, viewWidth, viewHeight)

        imageReader?.close()
        imageReader = ImageReader.newInstance(
            analysisSize.width,
            analysisSize.height,
            ImageFormat.YUV_420_888,
            2
        ).apply {
            setOnImageAvailableListener({ reader ->
                val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (decodedOnce.get()) return@setOnImageAvailableListener
                    val now = System.currentTimeMillis()
                    if (now - lastDecodeAttemptMs < 140L) return@setOnImageAvailableListener
                    lastDecodeAttemptMs = now

                    val yPlane = image.planes.firstOrNull() ?: return@setOnImageAvailableListener
                    val yBytes = QrFrameDecoder.extractTightYPlane(
                        planeBuffer = yPlane.buffer,
                        width = image.width,
                        height = image.height,
                        rowStride = yPlane.rowStride,
                        pixelStride = yPlane.pixelStride
                    )
                    val rawText = QrFrameDecoder.decodeLuminance(yBytes, image.width, image.height)
                        ?: return@setOnImageAvailableListener
                    val payload = PairingQrParser.parse(rawText)
                    if (payload != null) {
                        if (decodedOnce.compareAndSet(false, true)) {
                            mainHandler.post { onDecoded(payload) }
                        }
                    } else {
                        mainHandler.post { onNonProjCastQr() }
                    }
                } finally {
                    image.close()
                }
            }, bgHandler)
        }

        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    synchronized(cameraLock) {
                        if (!cameraActive) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                    }
                    createCaptureSession(camera, textureView)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    synchronized(cameraLock) {
                        camera.close()
                        if (cameraDevice === camera) {
                            cameraDevice = null
                        }
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    synchronized(cameraLock) {
                        camera.close()
                        if (cameraDevice === camera) {
                            cameraDevice = null
                        }
                    }
                    mainHandler.post { onError("Unable to open camera (error $error).") }
                }
            }, bgHandler)
        } catch (se: SecurityException) {
            mainHandler.post { onError("Camera permission denied.") }
        } catch (t: Throwable) {
            mainHandler.post { onError("Camera error: ${t.message ?: "unknown"}") }
        }
    }

    fun setTorch(enabled: Boolean) {
        torchOn = enabled
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val handler = bgHandler ?: return
        builder.set(
            CaptureRequest.FLASH_MODE,
            if (enabled) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
        )
        runCatching {
            session.setRepeatingRequest(builder.build(), null, handler)
        }
    }

    fun updatePreviewTransform(textureView: TextureView, viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val displayRotation = currentDisplayRotation()
        val matrix = Matrix()
        val centerX = viewWidth / 2f
        val centerY = viewHeight / 2f

        val rotated = sensorOrientation == 90 || sensorOrientation == 270
        val bufferW = (if (rotated) previewSize.height else previewSize.width).toFloat()
        val bufferH = (if (rotated) previewSize.width else previewSize.height).toFloat()

        // Scale to fill TextureView cleanly without stretching
        val scale = max(viewWidth / bufferW, viewHeight / bufferH)
        val scaleX = (bufferW * scale) / viewWidth
        val scaleY = (bufferH * scale) / viewHeight
        matrix.setScale(scaleX, scaleY, centerX, centerY)

        if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
            val rotationDegrees = 90f * (displayRotation - 2)
            matrix.postRotate(rotationDegrees, centerX, centerY)
        }
        mainHandler.post {
            textureView.setTransform(matrix)
        }
    }

    fun stopCamera() {
        synchronized(cameraLock) {
            cameraActive = false
            runCatching { captureSession?.close() }
            captureSession = null
            previewRequestBuilder = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null
            runCatching { imageReader?.close() }
            imageReader = null
            runCatching { previewSurface?.release() }
            previewSurface = null
        }
    }

    fun release() {
        stopCamera()
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
    }

    private fun createCaptureSession(camera: CameraDevice, textureView: TextureView) {
        val surfaceTexture = textureView.surfaceTexture ?: return
        surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(surfaceTexture)
        val analysisSurface = synchronized(cameraLock) {
            if (!cameraActive || cameraDevice !== camera) {
                surface.release()
                return
            }
            previewSurface?.release()
            previewSurface = surface
            imageReader?.surface
        } ?: run {
            surface.release()
            return
        }

        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                addTarget(analysisSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (torchOn) {
                    set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                }
            }
            previewRequestBuilder = builder

            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(surface, analysisSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(cameraLock) {
                            if (!cameraActive || cameraDevice !== camera) {
                                runCatching { session.close() }
                                return
                            }
                            captureSession = session
                        }
                        runCatching {
                            session.setRepeatingRequest(builder.build(), null, bgHandler)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        mainHandler.post { onError("Camera preview configuration failed.") }
                    }
                },
                bgHandler
            )
        } catch (t: Throwable) {
            mainHandler.post { onError("Camera session error: ${t.message ?: "unknown"}") }
        }
    }

    private fun ensureBackgroundThread() {
        if (bgThread == null) {
            val thread = HandlerThread("projcast-qr-scanner").apply { start() }
            bgThread = thread
            bgHandler = Handler(thread.looper)
        }
    }

    private fun selectBackCamera(manager: CameraManager): Pair<String, CameraCharacteristics>? {
        var fallback: Pair<String, CameraCharacteristics>? = null
        for (id in manager.cameraIdList) {
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id to chars
            }
            if (fallback == null) {
                fallback = id to chars
            }
        }
        return fallback
    }

    private fun chooseBestSize(choices: List<Size>, targetW: Int, targetH: Int): Size {
        val bounded = choices.filter { it.width <= 1920 && it.height <= 1080 }
        val pool = bounded.ifEmpty { choices }
        return pool.minByOrNull { abs(it.width - targetW) + abs(it.height - targetH) }
            ?: Size(targetW, targetH)
    }

    @Suppress("DEPRECATION")
    private fun currentDisplayRotation(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display?.rotation ?: Surface.ROTATION_0
        } else {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        }
    }
}
