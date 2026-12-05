package com.docuscan.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.PointF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.MotionEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.docuscan.app.A11y
import com.docuscan.app.DocViewModel
import com.docuscan.app.scan.BitmapUtil
import com.docuscan.app.scan.Cleanup
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

@Composable
fun CameraScreen(vm: DocViewModel, snackbar: SnackbarHostState) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
    }

    if (!hasPermission) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    AppIcons.Camera,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(56.dp)
                )
                Text(
                    "Camera permission is required to scan documents",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 16.dp, bottom = 16.dp)
                )
                Surface(
                    onClick = { permLauncher.launch(Manifest.permission.CAMERA) },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ) {
                    Text("Grant permission", Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
                }
            }
        }
        return
    }

    val captureExecutor = remember { Executors.newSingleThreadExecutor() }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }
    val scope = rememberCoroutineScope()

    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .build()
    }

    var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    // 0=Off, 1=Flash, 2=Torch
    var flashMode by remember { mutableIntStateOf(0) }
    var batchMode by remember { mutableStateOf(vm.settings.batchScanDefault || vm.returnToEditor) }
    var autoCrop by remember { mutableStateOf(vm.settings.autoCropOnCapture) }
    var autoCapture by remember { mutableStateOf(vm.settings.autoCapture) }
    var splitSpread by remember { mutableStateOf(vm.settings.bookSplitMode) }
    var showGrid by remember { mutableStateOf(true) }
    var capturing by remember { mutableStateOf(false) }

    val previewViewRef = remember { mutableStateOf<PreviewView?>(null) }
    val providerRef = remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val cameraRef = remember { mutableStateOf<Camera?>(null) }
    var previewSize by remember { mutableStateOf(IntSize.Zero) }

    // Normalized [0..1] detected corners in upright preview-frame coordinates
    var liveQuad by remember { mutableStateOf<List<PointF>?>(null) }
    var steadyFrames by remember { mutableIntStateOf(0) }
    var lastAutoCaptureMs by remember { mutableLongStateOf(0L) }
    var lastAnalysisMs by remember { mutableLongStateOf(0L) }

    // Phone tilt degrees from horizontal (0° = held flat overhead)
    var tiltDegrees by remember { mutableFloatStateOf(0f) }

    DisposableEffect(Unit) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                val xy = sqrt(ax * ax + ay * ay)
                val deg = Math.toDegrees(atan2(xy.toDouble(), abs(az).toDouble())).toFloat()
                tiltDegrees = tiltDegrees * 0.8f + deg * 0.2f
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (accel != null) {
            sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI)
        }
        onDispose { sm?.unregisterListener(listener) }
    }

    fun capture() {
        if (capturing) return
        capturing = true
        steadyFrames = 0
        A11y.buzz(view)
        imageCapture.flashMode = if (flashMode == 1) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        imageCapture.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                val rot = image.imageInfo.rotationDegrees
                image.close()

                A11y.speak("Page captured")
                mainExecutor.execute {
                    capturing = false
                    lastAutoCaptureMs = System.currentTimeMillis()
                    vm.enqueueCameraCapture(
                        bytes = bytes,
                        rotationDeg = rot,
                        autoCrop = autoCrop,
                        splitSpread = splitSpread,
                        batchMode = batchMode
                    )
                }
            }

            override fun onError(exception: ImageCaptureException) {
                A11y.speak("Capture failed")
                mainExecutor.execute {
                    capturing = false
                    scope.launch { snackbar.showSnackbar("Capture failed") }
                }
            }
        })
    }

    fun bind() {
        val pv = previewViewRef.value ?: return
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val provider = future.get()
                provider.unbindAll()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                analysis.setAnalyzer(analysisExecutor) { img ->
                    try {
                        val now = System.currentTimeMillis()
                        if (now - lastAnalysisMs < 140L) {
                            img.close()
                            return@setAnalyzer
                        }
                        lastAnalysisMs = now
                        val rot = img.imageInfo.rotationDegrees
                        val rawBmp = runCatching { img.toBitmap() }.getOrNull()
                        img.close()
                        if (rawBmp == null) return@setAnalyzer

                        val upright = if (rot != 0) {
                            val r = BitmapUtil.rotate(rawBmp, rot)
                            if (r !== rawBmp) rawBmp.recycle()
                            r
                        } else {
                            rawBmp
                        }
                        val detected = Cleanup.detectCornersFast(upright)
                        val w = upright.width.toFloat().coerceAtLeast(1f)
                        val h = upright.height.toFloat().coerceAtLeast(1f)
                        upright.recycle()

                        val norm = detected?.map { PointF(it.x / w, it.y / h) }
                        mainExecutor.execute {
                            val prev = liveQuad
                            liveQuad = norm
                            if (autoCapture && norm != null && prev != null && !capturing) {
                                var maxDrift = 0f
                                for (i in 0..3) {
                                    val dx = abs(norm[i].x - prev[i].x)
                                    val dy = abs(norm[i].y - prev[i].y)
                                    maxDrift = max(maxDrift, max(dx, dy))
                                }
                                if (maxDrift < 0.025f) {
                                    steadyFrames++
                                    if (steadyFrames >= 4 && now - lastAutoCaptureMs > 2200L) {
                                        lastAutoCaptureMs = now
                                        capture()
                                    }
                                } else {
                                    steadyFrames = 0
                                }
                            } else {
                                steadyFrames = 0
                            }
                        }
                    } catch (_: Throwable) {
                        runCatching { img.close() }
                    }
                }

                val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
                val cam = provider.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture, analysis)
                cam.cameraControl.enableTorch(flashMode == 2)
                cameraRef.value = cam
                providerRef.value = provider
            } catch (e: Exception) {
                scope.launch { snackbar.showSnackbar("Camera error: ${e.message}") }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    DisposableEffect(lensFacing) {
        bind()
        onDispose {}
    }

    DisposableEffect(flashMode) {
        cameraRef.value?.cameraControl?.enableTorch(flashMode == 2)
        onDispose {}
    }

    DisposableEffect(Unit) {
        onDispose {
            providerRef.value?.unbindAll()
            captureExecutor.shutdown()
            analysisExecutor.shutdown()
        }
    }

    DisposableEffect(Unit) {
        A11y.captureHandler = { capture() }
        A11y.active = vm.settings.accessibilityEnabled
        if (vm.settings.accessibilityEnabled) {
            A11y.speak("Camera open. Press the volume button to capture.")
        }
        onDispose {
            A11y.active = false
            A11y.captureHandler = null
        }
    }

    val accent = MaterialTheme.colorScheme.primary
    val levelGood = tiltDegrees <= 6f

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { previewSize = it }
    ) {
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    setOnTouchListener { v, event ->
                        if (event.action == MotionEvent.ACTION_UP) {
                            val pt = meteringPointFactory.createPoint(event.x, event.y)
                            cameraRef.value?.cameraControl?.startFocusAndMetering(
                                FocusMeteringAction.Builder(pt).build()
                            )
                            v.performClick()
                        }
                        true
                    }
                    previewViewRef.value = this
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Live document edge overlay + optional 3x3 framing grid
        Canvas(Modifier.fillMaxSize()) {
            if (showGrid) {
                val gridColor = Color.White.copy(alpha = 0.20f)
                for (i in 1..2) {
                    val x = size.width * i / 3f
                    drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
                    val y = size.height * i / 3f
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
                }
            }

            // Center 2-page spread divider guide when Split mode is active
            if (splitSpread) {
                drawLine(
                    Color(0xFF00E5C4).copy(alpha = 0.7f),
                    Offset(size.width * 0.5f, size.height * 0.12f),
                    Offset(size.width * 0.5f, size.height * 0.84f),
                    strokeWidth = 2.dp.toPx()
                )
            }

            val q = liveQuad
            if (q != null && q.size == 4) {
                val pts = q.map { p ->
                    val px = if (lensFacing == CameraSelector.LENS_FACING_FRONT) 1f - p.x else p.x
                    Offset(px * size.width, p.y * size.height)
                }
                val path = Path().apply {
                    moveTo(pts[0].x, pts[0].y)
                    lineTo(pts[1].x, pts[1].y)
                    lineTo(pts[2].x, pts[2].y)
                    lineTo(pts[3].x, pts[3].y)
                    close()
                }
                val edgeColor = if (steadyFrames >= 2) Color(0xFF00E5C4) else accent
                drawPath(path, edgeColor.copy(alpha = 0.18f))
                drawPath(
                    path,
                    edgeColor,
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
                for (pt in pts) {
                    drawCircle(Color.White, radius = 6.dp.toPx(), center = pt)
                    drawCircle(edgeColor, radius = 4.dp.toPx(), center = pt)
                }
            }
        }

        // Top HUD
        Column(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { vm.closeCamera() }) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Close", tint = Color.White)
                }

                // Overhead level indicator pill
                Surface(
                    shape = CircleShape,
                    color = if (levelGood) Color(0xFF00B894).copy(alpha = 0.75f) else Color.Black.copy(alpha = 0.55f),
                    contentColor = Color.White
                ) {
                    Text(
                        if (levelGood) "Level ✓" else "Tilt ${tiltDegrees.toInt()}°",
                        Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val flashLabel = when (flashMode) {
                        1 -> "Flash"
                        2 -> "Torch"
                        else -> "Off"
                    }
                    PillButton(flashLabel, active = flashMode != 0) { flashMode = (flashMode + 1) % 3 }
                    PillButton("Grid", active = showGrid) { showGrid = !showGrid }
                    PillButton("Flip") {
                        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                            CameraSelector.LENS_FACING_FRONT
                        } else {
                            CameraSelector.LENS_FACING_BACK
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            // Pro scanner mode chips
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                PillButton(if (batchMode) "Batch Book" else "Single", active = batchMode) {
                    batchMode = !batchMode
                }
                Spacer(w = 6)
                PillButton("Auto-Crop", active = autoCrop) { autoCrop = !autoCrop }
                Spacer(w = 6)
                PillButton("Auto-Snap", active = autoCapture) { autoCapture = !autoCapture }
                Spacer(w = 6)
                PillButton("2-Page", active = splitSpread) { splitSpread = !splitSpread }
            }
        }

        // Bottom shutter deck
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left: live captured pages counter / quick Done button
            Box(Modifier.width(96.dp), contentAlignment = Alignment.CenterStart) {
                if (vm.pages.isNotEmpty() || vm.pendingCaptureJobs > 0) {
                    Surface(
                        onClick = { vm.openEditor() },
                        shape = RoundedCornerShape(18.dp),
                        color = Color.White.copy(alpha = 0.2f),
                        contentColor = Color.White
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (vm.pendingCaptureJobs > 0) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = Color.White
                                )
                                Spacer(w = 6)
                            } else {
                                Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(w = 4)
                            }
                            Text(
                                "${vm.pages.size}p",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            // Center: Shutter button
            Box(
                Modifier
                    .size(76.dp)
                    .background(Color.White.copy(alpha = 0.25f), CircleShape)
                    .border(
                        width = if (steadyFrames >= 2 && autoCapture) 3.dp else 0.dp,
                        color = Color(0xFF00E5C4),
                        shape = CircleShape
                    )
                    .padding(7.dp)
                    .background(if (capturing) Color.Gray else Color.White, CircleShape)
                    .clickableCapture { capture() },
                contentAlignment = Alignment.Center
            ) {
                if (capturing) {
                    Text("…", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            }

            // Right: Done / Open Editor in batch mode
            Box(Modifier.width(96.dp), contentAlignment = Alignment.CenterEnd) {
                if (batchMode && vm.pages.isNotEmpty()) {
                    Surface(
                        onClick = { vm.openEditor() },
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = Color.White
                    ) {
                        Text(
                            "Done",
                            Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Spacer(w: Int) {
    androidx.compose.foundation.layout.Spacer(Modifier.size(w.dp))
}

@Composable
private fun PillButton(label: String, active: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.85f) else Color.Black.copy(alpha = 0.45f),
        contentColor = Color.White
    ) {
        Text(
            label,
            Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

private fun Modifier.clickableCapture(onClick: () -> Unit): Modifier = this.then(
    clickable(onClick = onClick)
)
