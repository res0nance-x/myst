package com.myst.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Grain
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.myst.app.camera.CameraPipeline
import com.myst.app.dsp.CarrierConfig
import com.myst.app.encoding.PosterMediaHelper
import com.myst.app.gl.LockInRenderer
import com.myst.app.ui.theme.MystAmber
import com.myst.app.ui.theme.MystCyan
import com.myst.app.ui.theme.MystEmerald
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

@Composable
fun ViewerScreen() {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    if (!hasCameraPermission) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.CameraAlt,
                        contentDescription = null,
                        tint = MystCyan,
                        modifier = Modifier.size(44.dp)
                    )
                    Text(
                        text = "Camera Access Required",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Myst captures screen-resolution snapshots and decodes hidden spatial-carrier layers in an OpenGL ES 3.0 shader.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("Grant Camera Permission")
                    }
                }
            }
        }
        return
    }

    SnapshotCameraViewerContent()
}

@Composable
private fun SnapshotCameraViewerContent() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var displayMode by remember { mutableStateOf(LockInRenderer.DisplayMode.DECODED) }
    var splitPos by remember { mutableFloatStateOf(0.5f) }
    var autoLock by remember { mutableStateOf(true) }
    var manualPeriodPx by remember { mutableFloatStateOf(12f) }
    var manualRotationDeg by remember { mutableFloatStateOf(0f) }
    var gain by remember { mutableFloatStateOf(1.15f) }
    var blurScale by remember { mutableFloatStateOf(0.55f) }
    var zoomRatio by remember { mutableFloatStateOf(1f) }
    var aeAfLocked by remember { mutableStateOf(false) }
    var isPaused by remember { mutableStateOf(false) }
    var showFftHud by remember { mutableStateOf(false) }
    var controlsExpanded by remember { mutableStateOf(true) }

    var isLocked by remember { mutableStateOf(false) }
    var detectedPeriod by remember { mutableFloatStateOf(0f) }
    var detectedRotation by remember { mutableFloatStateOf(0f) }
    var confidence by remember { mutableFloatStateOf(0f) }
    var capturedSize by remember { mutableStateOf(0 to 0) }
    var lastDecodeMs by remember { mutableLongStateOf(0L) }
    var captureGeneration by remember { mutableIntStateOf(0) }
    var spectrumBitmap by remember { mutableStateOf<Bitmap?>(null) }

    var cameraBound by remember { mutableStateOf(false) }
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val displayManager = remember(context) {
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }
    var displayRotation by remember {
        mutableIntStateOf(
            displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        )
    }

    val glViewHolder = remember { mutableStateOf<GLSurfaceView?>(null) }
    val autoLockRef = remember { AtomicBoolean(true) }

    fun readDisplayRotation(): Int {
        return glViewHolder.value?.display?.rotation
            ?: displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
            ?: Surface.ROTATION_0
    }

    val renderer = remember {
        LockInRenderer(
            onFrameRendered = { decodeMs ->
                glViewHolder.value?.post {
                    lastDecodeMs = decodeMs
                    captureGeneration++
                }
            }
        )
    }

    val cameraPipeline = remember {
        CameraPipeline(context) { rawRgbaBuffer, rawW, rawH, rotDeg, uprightW, uprightH, captureStartNs, carriers, spectrumArgb, patchSize ->
            if (autoLockRef.get() && carriers.isLocked) {
                renderer.updateParams { cur ->
                    cur.copy(
                        carrierRefYPerPx = carriers.refY.uCyclesPerPx to carriers.refY.vCyclesPerPx,
                        carrierCbPerPx = carriers.cb.uCyclesPerPx to carriers.cb.vCyclesPerPx,
                        carrierCrPerPx = carriers.cr.uCyclesPerPx to carriers.cr.vCyclesPerPx,
                        carrierPeriodPx = carriers.detectedPeriodPx
                    )
                }
            }
            renderer.submitFrame(rawRgbaBuffer, rawW, rawH, rotDeg, captureStartNs)
            glViewHolder.value?.requestRender()

            val bmp = spectrumArgb?.let { PosterMediaHelper.argbToBitmap(it, patchSize, patchSize) }
            glViewHolder.value?.post {
                isLocked = carriers.isLocked
                detectedPeriod = carriers.detectedPeriodPx
                detectedRotation = carriers.detectedRotationDeg
                confidence = carriers.confidence
                capturedSize = uprightW to uprightH
                if (bmp != null) {
                    spectrumBitmap = bmp
                }
            }
        }
    }

    // Refresh immediately after each decoded frame renders (when unpaused)
    LaunchedEffect(captureGeneration, isPaused) {
        if (isPaused || captureGeneration == 0) return@LaunchedEffect
        cameraPipeline.requestNextCapture()
    }

    // Push UI parameter changes to renderer & re-render current snapshot immediately
    LaunchedEffect(
        displayMode,
        splitPos,
        autoLock,
        manualPeriodPx,
        manualRotationDeg,
        gain,
        blurScale,
        showFftHud
    ) {
        autoLockRef.set(autoLock)
        cameraPipeline.autoLockEnabled = autoLock
        cameraPipeline.generateSpectrumHud = showFftHud
        if (!showFftHud) spectrumBitmap = null

        renderer.updateParams { cur ->
            var next = cur.copy(
                displayMode = displayMode,
                splitPos = splitPos,
                gain = gain,
                blurScale = blurScale
            )
            if (!autoLock) {
                val manual = CarrierConfig.defaultCarriersFor(manualPeriodPx, manualRotationDeg)
                next = next.copy(
                    carrierRefYPerPx = manual.refY.uCyclesPerPx to manual.refY.vCyclesPerPx,
                    carrierCbPerPx = manual.cb.uCyclesPerPx to manual.cb.vCyclesPerPx,
                    carrierCrPerPx = manual.cr.uCyclesPerPx to manual.cr.vCyclesPerPx,
                    carrierPeriodPx = manualPeriodPx
                )
            }
            next
        }
        glViewHolder.value?.requestRender()
    }

    DisposableEffect(displayManager) {
        val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    val rot = readDisplayRotation()
                    if (rot != displayRotation) {
                        displayRotation = rot
                        if (cameraBound) {
                            cameraPipeline.setTargetRotation(rot)
                        }
                    }
                }
            }
        }
        displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        onDispose {
            displayManager.unregisterDisplayListener(displayListener)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> glViewHolder.value?.onResume()
                Lifecycle.Event.ON_PAUSE -> glViewHolder.value?.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cameraPipeline.release()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(displayMode) {
                    detectHorizontalDragGestures { change, _ ->
                        if (displayMode == LockInRenderer.DisplayMode.SPLIT) {
                            change.consume()
                            val widthPx = size.width.toFloat().coerceAtLeast(1f)
                            splitPos = (change.position.x / widthPx).coerceIn(0.08f, 0.92f)
                        }
                    }
                },
            factory = { ctx ->
                GLSurfaceView(ctx).apply {
                    setEGLContextClientVersion(3)
                    setRenderer(renderer)
                    renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                    addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                        val rot = v.display?.rotation ?: readDisplayRotation()
                        displayRotation = rot
                        if (!cameraBound) {
                            cameraBound = true
                            cameraPipeline.bind(lifecycleOwner, rot)
                        } else {
                            cameraPipeline.setTargetRotation(rot)
                        }
                    }
                    glViewHolder.value = this
                }
            }
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (isLandscape) {
                        Modifier.windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.End
                            )
                        )
                    } else {
                        Modifier
                    }
                )
        ) {
        // Subtle center target reticle when searching or viewing FFT HUD
        if (!isLocked || showFftHud) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(96.dp)
                    .border(
                        width = 1.dp,
                        color = (if (isLocked) MystEmerald else MystAmber).copy(alpha = 0.55f),
                        shape = RoundedCornerShape(12.dp)
                    )
            )
        }

        // Top HUD bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = Color(0xCC0D131D),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(
                    1.dp,
                    if (!autoLock) MystCyan.copy(alpha = 0.5f)
                    else if (isLocked) MystEmerald.copy(alpha = 0.7f)
                    else MystAmber.copy(alpha = 0.6f)
                )
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(
                                if (!autoLock) MystCyan
                                else if (isLocked) MystEmerald
                                else MystAmber
                            )
                    )
                    val statusText = if (!autoLock) {
                        String.format(Locale.US, "MANUAL  %.1f px  %+.0f°", manualPeriodPx, manualRotationDeg)
                    } else if (isLocked) {
                        String.format(
                            Locale.US,
                            "LOCKED  %.1f px  %+.1f°  %d%%",
                            detectedPeriod,
                            detectedRotation,
                            (confidence * 100f).roundToInt()
                        )
                    } else {
                        "SEARCHING..."
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = Color(0xCC0D131D),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    val resBadge = when {
                        isPaused -> "PAUSED"
                        capturedSize.first > 0 -> "${capturedSize.first}×${capturedSize.second} • ${lastDecodeMs}ms"
                        else -> "LIVE"
                    }
                    Text(
                        text = resBadge,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isPaused) MystAmber else MystCyan
                    )
                }
                Surface(
                    onClick = { showFftHud = !showFftHud },
                    color = if (showFftHud) MystCyan.copy(alpha = 0.25f) else Color(0xCC0D131D),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, if (showFftHud) MystCyan else Color(0x44FFFFFF))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Grain,
                            contentDescription = "Toggle FFT HUD",
                            tint = MystCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "FFT",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White
                        )
                    }
                }
            }
        }

        // Optional floating 2D FFT Spectrum HUD
        if (showFftHud && spectrumBitmap != null) {
            Card(
                modifier = Modifier
                    .align(if (isLandscape) Alignment.BottomStart else Alignment.TopEnd)
                    .padding(
                        top = if (isLandscape) 0.dp else 60.dp,
                        start = if (isLandscape) 12.dp else 0.dp,
                        end = if (isLandscape) 0.dp else 14.dp,
                        bottom = if (isLandscape) 10.dp else 0.dp
                    )
                    .size(if (isLandscape) 128.dp else 144.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xDD0B1018)),
                border = BorderStroke(1.dp, MystCyan.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    modifier = Modifier.padding(6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Image(
                        bitmap = spectrumBitmap!!.asImageBitmap(),
                        contentDescription = "2D FFT Spectrum",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                    )
                    Text(
                        text = "2D FFT Peaks",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Control sheet (bottom full-width in portrait, docked bottom-end in landscape)
        Surface(
            modifier = Modifier
                .then(
                    if (isLandscape) {
                        if (controlsExpanded) Modifier.width(310.dp) else Modifier
                    } else {
                        Modifier.fillMaxWidth()
                    }
                )
                .align(if (isLandscape) Alignment.BottomEnd else Alignment.BottomCenter)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            color = Color(0xE00E141F),
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(1.dp, Color(0x33FFFFFF))
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                val displayChips = @Composable {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LockInRenderer.DisplayMode.entries.forEach { mode ->
                            FilterChip(
                                selected = displayMode == mode,
                                onClick = { displayMode = mode },
                                label = { Text(mode.label, style = MaterialTheme.typography.labelMedium) }
                            )
                        }
                    }
                }
                val actionButtons = @Composable {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                isPaused = !isPaused
                                cameraPipeline.isPaused = isPaused
                                if (!isPaused) {
                                    cameraPipeline.requestNextCapture()
                                }
                            }
                        ) {
                            Icon(
                                imageVector = if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                contentDescription = if (isPaused) "Resume capture" else "Pause snapshot",
                                tint = if (isPaused) MystAmber else Color.White
                            )
                        }
                        IconButton(
                            onClick = {
                                aeAfLocked = !aeAfLocked
                                cameraPipeline.setAeAfLock(aeAfLocked)
                            }
                        ) {
                            Icon(
                                imageVector = if (aeAfLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                                contentDescription = "Lock focus and exposure",
                                tint = if (aeAfLocked) MystAmber else Color.White
                            )
                        }
                        IconButton(onClick = { controlsExpanded = !controlsExpanded }) {
                            Icon(
                                imageVector = if (controlsExpanded) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                                contentDescription = "Toggle controls",
                                tint = Color.White
                            )
                        }
                    }
                }

                if (isLandscape && controlsExpanded) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            displayChips()
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            actionButtons()
                        }
                    }
                } else {
                    Row(
                        modifier = if (isLandscape) Modifier else Modifier.fillMaxWidth(),
                        horizontalArrangement = if (isLandscape) Arrangement.spacedBy(8.dp) else Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        displayChips()
                        actionButtons()
                    }
                }

                AnimatedVisibility(visible = controlsExpanded) {
                    Column(
                        modifier = Modifier
                            .then(
                                if (isLandscape) {
                                    Modifier
                                        .heightIn(max = 210.dp)
                                        .verticalScroll(rememberScrollState())
                                } else {
                                    Modifier
                                }
                            ),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Auto-Lock Carriers (2D FFT)",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Switch(
                                checked = autoLock,
                                onCheckedChange = { autoLock = it }
                            )
                        }

                        if (!autoLock) {
                            LabeledSlider(
                                label = "Carrier Period",
                                valueText = String.format(Locale.US, "%.1f px", manualPeriodPx),
                                value = manualPeriodPx,
                                range = 3f..36f,
                                onValueChange = { manualPeriodPx = it }
                            )
                            LabeledSlider(
                                label = "Rotation",
                                valueText = String.format(Locale.US, "%+.0f°", manualRotationDeg),
                                value = manualRotationDeg,
                                range = -180f..180f,
                                onValueChange = { manualRotationDeg = it }
                            )
                        }

                        LabeledSlider(
                            label = "Phase Contrast",
                            valueText = String.format(Locale.US, "%.2fx", gain),
                            value = gain,
                            range = 0.50f..3.0f,
                            onValueChange = { gain = it }
                        )
                        LabeledSlider(
                            label = "Filter Smoothness",
                            valueText = String.format(Locale.US, "%.2f", blurScale),
                            value = blurScale,
                            range = 0.35f..1.25f,
                            onValueChange = { blurScale = it }
                        )
                        LabeledSlider(
                            label = "Camera Zoom",
                            valueText = String.format(Locale.US, "%.1fx", zoomRatio),
                            value = zoomRatio,
                            range = 1.0f..4.0f,
                            onValueChange = {
                                zoomRatio = it
                                cameraPipeline.setZoomRatio(it)
                            }
                        )
                    }
                }
            }
        }
        }
    }
}

@Composable
internal fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MystCyan
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            modifier = Modifier.height(30.dp)
        )
    }
}
