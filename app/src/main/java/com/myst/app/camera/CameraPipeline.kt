package com.myst.app.camera

import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.util.Size
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.ResolutionFilter
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.myst.app.dsp.CarrierConfig
import com.myst.app.dsp.CarrierSmoother
import com.myst.app.dsp.CarrierTracker
import com.myst.app.dsp.TrackedCarriers
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Manages CameraX high-resolution RGBA_8888 snapshot capture closest to the device's screen
 * resolution. Bulk-copies the raw sensor buffer for zero-CPU-rotation GPU upload and rotates
 * only the 256x256 center patch for 2D FFT carrier tracking.
 */
class CameraPipeline(
    private val context: Context,
    private val onSnapshotReady: (
        rawRgbaBuffer: ByteBuffer,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int,
        uprightWidth: Int,
        uprightHeight: Int,
        captureStartNs: Long,
        carriers: TrackedCarriers,
        spectrumArgb: IntArray?,
        patchSize: Int
    ) -> Unit
) {

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageAnalysis: ImageAnalysis? = null
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val trackerExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private val captureRequested = AtomicBoolean(true)
    private val trackerBusy = AtomicBoolean(false)
    private val trackerLock = Any()
    private val carrierSmoother = CarrierSmoother()
    private val latestSpectrumRef = AtomicReference<Pair<IntArray, Int>?>(null)

    @Volatile
    private var targetRotation: Int = Surface.ROTATION_0

    @Volatile
    private var currentCarriers: TrackedCarriers = CarrierConfig.defaultCarriersFor(12f)

    @Volatile
    var isPaused: Boolean = false

    @Volatile
    var autoLockEnabled: Boolean = true

    @Volatile
    var generateSpectrumHud: Boolean = false

    private var patchRawScratch = ByteArray(0)
    private var rowCopyScratch = ByteArray(0)
    private var directBuf0: ByteBuffer? = null
    private var directBuf1: ByteBuffer? = null
    private var activeBufIndex = 0

    fun requestNextCapture() {
        if (!isPaused) {
            captureRequested.set(true)
        }
    }

    fun setTargetRotation(displayRotation: Int) {
        if (targetRotation == displayRotation) return
        targetRotation = displayRotation
        synchronized(trackerLock) {
            carrierSmoother.reset()
        }
        currentCarriers = CarrierConfig.defaultCarriersFor(12f)
        imageAnalysis?.targetRotation = displayRotation
        if (!isPaused) {
            captureRequested.set(true)
        }
    }

    fun bind(lifecycleOwner: LifecycleOwner, displayRotation: Int) {
        targetRotation = displayRotation
        synchronized(trackerLock) {
            carrierSmoother.reset()
        }
        currentCarriers = CarrierConfig.defaultCarriersFor(12f)
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            val provider = providerFuture.get()
            cameraProvider = provider

            val dm = context.resources.displayMetrics
            val screenLong = max(dm.widthPixels, dm.heightPixels)
            val screenShort = min(dm.widthPixels, dm.heightPixels)
            val maxArea = (screenLong.toLong() * screenShort.toLong() * 16L) / 10L

            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(screenLong, screenShort),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .setResolutionFilter(ResolutionFilter { supportedSizes, _ ->
                    val withinCap = supportedSizes.filter { it.width.toLong() * it.height.toLong() <= maxArea }
                    val pool = if (withinCap.isNotEmpty()) withinCap else supportedSizes
                    pool.sortedBy { size ->
                        val sLong = max(size.width, size.height)
                        val sShort = min(size.width, size.height)
                        abs(sLong - screenLong) + abs(sShort - screenShort)
                    }
                })
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setTargetRotation(this.targetRotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                processFrame(imageProxy)
            }

            imageAnalysis = analysis
            provider.unbindAll()
            camera = provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                analysis
            )
            captureRequested.set(true)
        }, ContextCompat.getMainExecutor(context))
    }

    private fun processFrame(imageProxy: ImageProxy) {
        if (isPaused || !captureRequested.compareAndSet(true, false)) {
            imageProxy.close()
            return
        }

        val captureStartNs = System.nanoTime()
        val rawW = imageProxy.width
        val rawH = imageProxy.height
        val rotDeg = ((imageProxy.imageInfo.rotationDegrees % 360) + 360) % 360
        val uprightW = if (rotDeg == 90 || rotDeg == 270) rawH else rawW
        val uprightH = if (rotDeg == 90 || rotDeg == 270) rawW else rawH

        val outBuf = acquireDirectBuffer(rawW * rawH * 4)

        try {
            val plane = imageProxy.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val tightRowBytes = rawW * 4

            outBuf.clear()
            if (pixelStride == 4 && rowStride == tightRowBytes) {
                buffer.rewind()
                buffer.limit(rawH * tightRowBytes)
                outBuf.put(buffer)
            } else if (pixelStride == 4) {
                if (rowCopyScratch.size < tightRowBytes) {
                    rowCopyScratch = ByteArray(tightRowBytes)
                }
                for (ry in 0 until rawH) {
                    buffer.position(ry * rowStride)
                    buffer.get(rowCopyScratch, 0, tightRowBytes)
                    outBuf.put(rowCopyScratch, 0, tightRowBytes)
                }
            } else {
                // Rare non-4-byte pixel stride fallback
                if (rowCopyScratch.size < tightRowBytes) {
                    rowCopyScratch = ByteArray(tightRowBytes)
                }
                for (ry in 0 until rawH) {
                    val rowBase = ry * rowStride
                    var dst = 0
                    for (rx in 0 until rawW) {
                        val s = rowBase + rx * pixelStride
                        rowCopyScratch[dst] = buffer.get(s)
                        rowCopyScratch[dst + 1] = buffer.get(s + 1)
                        rowCopyScratch[dst + 2] = buffer.get(s + 2)
                        rowCopyScratch[dst + 3] = (-1).toByte()
                        dst += 4
                    }
                    outBuf.put(rowCopyScratch, 0, tightRowBytes)
                }
            }
            outBuf.flip()
        } finally {
            // Release camera buffer immediately before extracting center patch and running 2D FFT
            imageProxy.close()
        }

        val patchSize = if (min(rawW, rawH) >= 256) 256 else 128

        if ((autoLockEnabled || generateSpectrumHud) && trackerBusy.compareAndSet(false, true)) {
            val patchBytes = patchSize * patchSize * 4
            if (patchRawScratch.size != patchBytes) {
                patchRawScratch = ByteArray(patchBytes)
            }
            val rawStartX = ((rawW - patchSize) / 2).coerceAtLeast(0)
            val rawStartY = ((rawH - patchSize) / 2).coerceAtLeast(0)
            val patchRowBytes = patchSize * 4
            for (py in 0 until patchSize) {
                outBuf.position(((rawStartY + py) * rawW + rawStartX) * 4)
                outBuf.get(patchRawScratch, py * patchRowBytes, patchRowBytes)
            }
            outBuf.position(0)

            // Rotate ONLY the small center patch into upright coordinates for async CarrierTracker
            val patch = IntArray(patchSize * patchSize)
            for (uy in 0 until patchSize) {
                val dstRow = uy * patchSize
                for (ux in 0 until patchSize) {
                    val sx: Int
                    val sy: Int
                    when (rotDeg) {
                        90 -> {
                            sx = uy
                            sy = patchSize - 1 - ux
                        }
                        180 -> {
                            sx = patchSize - 1 - ux
                            sy = patchSize - 1 - uy
                        }
                        270 -> {
                            sx = patchSize - 1 - uy
                            sy = ux
                        }
                        else -> {
                            sx = ux
                            sy = uy
                        }
                    }
                    val src = (sy * patchSize + sx) * 4
                    val r = patchRawScratch[src].toInt() and 0xFF
                    val g = patchRawScratch[src + 1].toInt() and 0xFF
                    val b = patchRawScratch[src + 2].toInt() and 0xFF
                    patch[dstRow + ux] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }

            val wantSpectrum = generateSpectrumHud
            trackerExecutor.execute {
                try {
                    val (prevRot, prevPeriod) = synchronized(trackerLock) {
                        carrierSmoother.currentRotationOrNull() to carrierSmoother.currentPeriodOrNull()
                    }
                    val result = CarrierTracker.analyzePatch(
                        patchArgb = patch,
                        size = patchSize,
                        minPeriodPx = 3.0f,
                        maxPeriodPx = 36.0f,
                        generateSpectrumArgb = wantSpectrum,
                        previousRotationDeg = prevRot,
                        previousPeriodPx = prevPeriod
                    )
                    val smoothed = synchronized(trackerLock) {
                        carrierSmoother.update(result.carriers)
                    }
                    currentCarriers = smoothed
                    result.spectrumArgb?.let { latestSpectrumRef.set(it to patchSize) }
                } finally {
                    trackerBusy.set(false)
                }
            }
        }

        val freshSpectrum = latestSpectrumRef.getAndSet(null)
        val carriers = if (autoLockEnabled) currentCarriers else CarrierConfig.defaultCarriersFor(12f)

        onSnapshotReady(
            outBuf,
            rawW,
            rawH,
            rotDeg,
            uprightW,
            uprightH,
            captureStartNs,
            carriers,
            freshSpectrum?.first,
            freshSpectrum?.second ?: patchSize
        )
    }

    private fun acquireDirectBuffer(byteCount: Int): ByteBuffer {
        activeBufIndex = activeBufIndex xor 1
        val current = if (activeBufIndex == 0) directBuf0 else directBuf1
        if (current != null && current.capacity() == byteCount) {
            return current
        }
        val allocated = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
        if (activeBufIndex == 0) directBuf0 = allocated else directBuf1 = allocated
        return allocated
    }

    fun setZoomRatio(zoomRatio: Float) {
        camera?.cameraControl?.setZoomRatio(zoomRatio.coerceIn(1f, 6f))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setAeAfLock(locked: Boolean) {
        val cam = camera ?: return
        val c2Control = Camera2CameraControl.from(cam.cameraControl)
        val options = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, locked)
            .build()
        c2Control.setCaptureRequestOptions(options)

        if (locked) {
            val factory = SurfaceOrientedMeteringPointFactory(1f, 1f)
            val center = factory.createPoint(0.5f, 0.5f)
            val action = FocusMeteringAction.Builder(
                center,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            )
                .disableAutoCancel()
                .build()
            cam.cameraControl.startFocusAndMetering(action)
        } else {
            cam.cameraControl.cancelFocusAndMetering()
        }
    }

    fun release() {
        cameraProvider?.unbindAll()
        cameraProvider = null
        camera = null
        imageAnalysis = null
        analysisExecutor.shutdown()
        trackerExecutor.shutdown()
    }
}
