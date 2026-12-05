package com.myst.app.ui

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.myst.app.dsp.CarrierTracker
import com.myst.app.dsp.CpuLockInDemodulator
import com.myst.app.dsp.EncodeParams
import com.myst.app.dsp.PosterEncoder
import com.myst.app.dsp.SamplePatterns
import com.myst.app.encoding.ExportPreset
import com.myst.app.encoding.PosterMediaHelper
import com.myst.app.ui.theme.MystCyan
import com.myst.app.ui.theme.MystEmerald
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.roundToInt

private enum class PreviewTab(val label: String) {
    ENCODED("Encoded Poster"),
    MICRO_ZOOM("4× Micro-Zoom"),
    SIMULATED_DECODE("Simulated Decode")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreatorScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var hiddenPreset by remember { mutableStateOf(SamplePatterns.HiddenPreset.NEON_SHAPES) }
    var hiddenUri by remember { mutableStateOf<Uri?>(null) }
    var sourceSize by remember {
        mutableStateOf(ExportPreset.DEFAULT_PRESET_SIZE to ExportPreset.DEFAULT_PRESET_SIZE)
    }

    var exportPreset by remember { mutableStateOf(ExportPreset.HD_1920) }
    var carrierPeriodPx by remember { mutableFloatStateOf(12f) }
    var carrierStrength by remember { mutableFloatStateOf(0.45f) }

    var selectedPreviewTab by remember { mutableStateOf(PreviewTab.ENCODED) }
    var isEncoding by remember { mutableStateOf(false) }
    var isExporting by remember { mutableStateOf(false) }
    var exportStatus by remember { mutableStateOf("") }
    var exportProgress by remember { mutableStateOf<Float?>(null) }

    var encodedPreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var zoomPreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var decodedPreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var simLockStatus by remember { mutableStateOf("") }

    val hiddenPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) hiddenUri = uri
    }

    LaunchedEffect(hiddenUri) {
        sourceSize = if (hiddenUri != null) {
            withContext(Dispatchers.IO) {
                PosterMediaHelper.readImageDimensions(context, hiddenUri!!)
            } ?: (ExportPreset.DEFAULT_PRESET_SIZE to ExportPreset.DEFAULT_PRESET_SIZE)
        } else {
            ExportPreset.DEFAULT_PRESET_SIZE to ExportPreset.DEFAULT_PRESET_SIZE
        }
    }

    // Re-encode interactive preview when source image or carrier parameters change
    LaunchedEffect(
        hiddenPreset,
        hiddenUri,
        sourceSize,
        carrierPeriodPx,
        carrierStrength
    ) {
        delay(120)
        isEncoding = true
        val (pw, ph) = ExportPreset.previewDimensionsFor(sourceSize.first, sourceSize.second)
        val params = EncodeParams(
            carrierPeriodPx = carrierPeriodPx,
            carrierStrength = carrierStrength
        )

        val result = withContext(Dispatchers.Default) {
            val hiddenArgb = hiddenUri?.let { uri ->
                PosterMediaHelper.decodeBitmapCenterCrop(context, uri, pw, ph)?.let { bmp ->
                    PosterMediaHelper.bitmapToArgb(bmp).also { bmp.recycle() }
                }
            } ?: SamplePatterns.generateHidden(hiddenPreset, pw, ph)

            val encodedArgb = PosterEncoder.encode(hiddenArgb, pw, ph, params)
            val encodedBmp = PosterMediaHelper.argbToBitmap(encodedArgb, pw, ph)

            // 4x micro-zoom crop from center
            val zw = (pw / 4).coerceAtLeast(16)
            val zh = (ph / 4).coerceAtLeast(16)
            val zoomArgb = cropCenterRect(encodedArgb, pw, ph, zw, zh)
            val zoomBmp = Bitmap.createScaledBitmap(
                PosterMediaHelper.argbToBitmap(zoomArgb, zw, zh),
                pw,
                ph,
                false
            )

            // Simulated lock-in decode using 2D FFT tracker (128x128 or 64x64 for narrow panoramas)
            val patchSize = if (min(pw, ph) >= 128) 128 else 64
            val patch = cropCenterRect(encodedArgb, pw, ph, patchSize, patchSize)
            val tracked = CarrierTracker.analyzePatch(patch, size = patchSize)
            val decodedArgb = CpuLockInDemodulator.demodulate(
                argb = encodedArgb,
                width = pw,
                height = ph,
                carriers = tracked.carriers,
                gain = 1.0f,
                blurScale = 0.55f
            )
            val decodedBmp = PosterMediaHelper.argbToBitmap(decodedArgb, pw, ph)

            val status = if (tracked.carriers.isLocked) {
                String.format(
                    Locale.US,
                    "FFT Sim Lock: %.1f px (%d%% conf)",
                    tracked.carriers.detectedPeriodPx,
                    (tracked.carriers.confidence * 100f).roundToInt()
                )
            } else {
                "FFT Sim: Weak carrier signal"
            }
            Quad(encodedBmp, zoomBmp, decodedBmp, status)
        }

        encodedPreviewBitmap = result.first
        zoomPreviewBitmap = result.second
        decodedPreviewBitmap = result.third
        simLockStatus = result.fourth
        isEncoding = false
    }

    suspend fun renderFullResolutionBitmap(): Bitmap = withContext(Dispatchers.Default) {
        val resolved = exportPreset.resolveFor(sourceSize.first, sourceSize.second)
        val w = resolved.width
        val h = resolved.height
        val params = EncodeParams(
            carrierPeriodPx = carrierPeriodPx,
            carrierStrength = carrierStrength
        )

        withContext(Dispatchers.Main) {
            exportStatus = "Preparing ${w}×${h} image..."
            exportProgress = null
        }

        val hiddenArgb = hiddenUri?.let { uri ->
            PosterMediaHelper.decodeBitmapCenterCrop(context, uri, w, h)?.let { bmp ->
                PosterMediaHelper.bitmapToArgb(bmp).also { bmp.recycle() }
            }
        } ?: SamplePatterns.generateHidden(hiddenPreset, w, h)

        val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val totalBands = PosterEncoder.bandCountFor(w, h)
        val completedBands = AtomicInteger(0)

        withContext(Dispatchers.Main) {
            exportStatus = "Encoding carriers (${w}×${h})..."
            exportProgress = 0f
        }

        PosterEncoder.encodeStrips(
            hiddenArgb = hiddenArgb,
            width = w,
            height = h,
            params = params
        ) { yStart, bandH, bandArgb ->
            synchronized(outBitmap) {
                outBitmap.setPixels(bandArgb, 0, w, 0, yStart, w, bandH)
            }
            val done = completedBands.incrementAndGet()
            scope.launch(Dispatchers.Main) {
                if (isExporting) {
                    exportProgress = (done.toFloat() / totalBands).coerceIn(0f, 1f)
                }
            }
        }
        outBitmap
    }

    fun launchExport(onBitmapReady: suspend (Bitmap) -> Unit) {
        scope.launch {
            isExporting = true
            try {
                val bmp = renderFullResolutionBitmap()
                try {
                    exportStatus = "Writing lossless PNG..."
                    exportProgress = null
                    onBitmapReady(bmp)
                } finally {
                    bmp.recycle()
                }
            } finally {
                isExporting = false
                exportProgress = null
                exportStatus = ""
            }
        }
    }

    if (isExporting) {
        Dialog(
            onDismissRequest = {},
            properties = DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false
            )
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, MystCyan.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Generating Myst Image",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = exportStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        exportProgress?.let { p ->
                            Text(
                                text = "${(p * 100f).roundToInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MystCyan
                            )
                        }
                    }
                    val progressVal = exportProgress
                    if (progressVal != null) {
                        LinearProgressIndicator(
                            progress = { progressVal },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = MystCyan
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = MystCyan
                        )
                    }
                    Text(
                        text = "Large poster exports can take several seconds.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    val isScreenLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val creatorHeader = @Composable {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Myst Image Studio",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = simLockStatus.ifEmpty { "Spatial-carrier RGB encoder" },
                    style = MaterialTheme.typography.labelMedium,
                    color = MystEmerald
                )
            }
            if (isEncoding || isExporting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.5.dp,
                    color = MystCyan
                )
            }
        }
    }

    val previewPaneCard = @Composable { cardModifier: Modifier, fillHeightImage: Boolean ->
        Card(
            modifier = cardModifier,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Column(modifier = if (fillHeightImage) Modifier.fillMaxSize() else Modifier) {
                TabRow(
                    selectedTabIndex = selectedPreviewTab.ordinal,
                    containerColor = Color.Transparent
                ) {
                    PreviewTab.entries.forEach { tab ->
                        Tab(
                            selected = selectedPreviewTab == tab,
                            onClick = { selectedPreviewTab = tab },
                            text = {
                                Text(
                                    text = tab.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1
                                )
                            }
                        )
                    }
                }

                val activeBmp = when (selectedPreviewTab) {
                    PreviewTab.ENCODED -> encodedPreviewBitmap
                    PreviewTab.MICRO_ZOOM -> zoomPreviewBitmap
                    PreviewTab.SIMULATED_DECODE -> decodedPreviewBitmap
                }

                val imageBoxModifier = if (fillHeightImage) {
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(Color(0xFF070A0F))
                } else {
                    val (previewW, previewH) = ExportPreset.previewDimensionsFor(
                        sourceSize.first,
                        sourceSize.second
                    )
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(previewW.toFloat() / previewH.toFloat())
                        .background(Color(0xFF070A0F))
                }

                Box(
                    modifier = imageBoxModifier,
                    contentAlignment = Alignment.Center
                ) {
                    if (activeBmp != null) {
                        Image(
                            bitmap = activeBmp.asImageBitmap(),
                            contentDescription = selectedPreviewTab.label,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        CircularProgressIndicator(color = MystCyan)
                    }
                }
            }
        }
    }

    val controlsSections = @Composable {
        // Hidden Image Source
        SectionCard(title = "1. Hidden Image (Revealed by Viewer)") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SamplePatterns.HiddenPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = hiddenUri == null && hiddenPreset == preset,
                        onClick = {
                            hiddenUri = null
                            hiddenPreset = preset
                        },
                        label = { Text(preset.label) }
                    )
                }
                FilterChip(
                    selected = hiddenUri != null,
                    onClick = {
                        hiddenPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    leadingIcon = {
                        Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = { Text(if (hiddenUri != null) "Custom Photo ✓" else "Pick Photo") }
                )
            }
        }

        // Encoding Tuning Sliders
        SectionCard(title = "2. Phase Carrier Controls (45° Phase Y • 105°/165° CbCr)") {
            LabeledSlider(
                label = "Carrier Pitch (Screen & Print Detail)",
                valueText = String.format(Locale.US, "%.0f px/cycle", carrierPeriodPx),
                value = carrierPeriodPx,
                range = 6f..22f,
                onValueChange = { carrierPeriodPx = it.roundToInt().toFloat() }
            )
            LabeledSlider(
                label = "Carrier Signal Strength",
                valueText = "${(carrierStrength * 100f).roundToInt()}%",
                value = carrierStrength,
                range = 0.15f..0.49f,
                onValueChange = { carrierStrength = it }
            )
        }

        // Export Resolution & Actions
        SectionCard(title = "3. Export Lossless PNG") {
            val resolvedExport = exportPreset.resolveFor(sourceSize.first, sourceSize.second)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ExportPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = exportPreset == preset,
                        onClick = { exportPreset = preset },
                        label = { Text(preset.chipLabelFor(sourceSize.first, sourceSize.second)) }
                    )
                }
            }

            val cyclesW = (resolvedExport.width / carrierPeriodPx).roundToInt()
            val cyclesH = (resolvedExport.height / carrierPeriodPx).roundToInt()
            val scaleDesc = when {
                resolvedExport.scaleFactor > 1.02f -> String.format(Locale.US, "%.2f× upscale", resolvedExport.scaleFactor)
                resolvedExport.scaleFactor < 0.98f -> String.format(Locale.US, "%.2f× downscale", resolvedExport.scaleFactor)
                else -> "1.00× original"
            }
            Text(
                text = "Output: ${resolvedExport.width}×${resolvedExport.height} px • ~$cyclesW×$cyclesH carrier cycles ($scaleDesc)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = !isExporting,
                    onClick = {
                        launchExport { bmp ->
                            val outW = resolvedExport.width
                            val outH = resolvedExport.height
                            val name = "myst_${outW}x${outH}_${System.currentTimeMillis()}.png"
                            val uri = withContext(Dispatchers.IO) {
                                PosterMediaHelper.savePngToGallery(context, bmp, name)
                            }
                            snackbarHostState.showSnackbar(
                                if (uri != null) "Saved lossless PNG to Pictures/Myst"
                                else "Could not save PNG"
                            )
                        }
                    }
                ) {
                    Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Save PNG")
                }

                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    enabled = !isExporting,
                    onClick = {
                        launchExport { bmp ->
                            val outW = resolvedExport.width
                            val outH = resolvedExport.height
                            val name = "myst_${outW}x${outH}.png"
                            val uri = withContext(Dispatchers.IO) {
                                PosterMediaHelper.createSharePngUri(context, bmp, name)
                            }
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "image/png"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(shareIntent, "Share Myst Image (PNG)"))
                        }
                    }
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Share PNG")
                }
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        if (isScreenLandscape) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.End
                        )
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(0.45f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.Center
                ) {
                    previewPaneCard(Modifier.fillMaxSize(), true)
                }
                Column(
                    modifier = Modifier
                        .weight(0.55f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    creatorHeader()
                    controlsSections()
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                creatorHeader()
                previewPaneCard(Modifier.fillMaxWidth(), false)
                controlsSections()
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = Color.White
            )
            content()
        }
    }
}

private data class Quad<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)

private fun cropCenterRect(src: IntArray, srcW: Int, srcH: Int, cropW: Int, cropH: Int): IntArray {
    val startX = ((srcW - cropW) / 2).coerceAtLeast(0)
    val startY = ((srcH - cropH) / 2).coerceAtLeast(0)
    val out = IntArray(cropW * cropH)
    for (y in 0 until cropH) {
        val sy = (startY + y).coerceIn(0, srcH - 1)
        System.arraycopy(src, sy * srcW + startX, out, y * cropW, cropW)
    }
    return out
}
