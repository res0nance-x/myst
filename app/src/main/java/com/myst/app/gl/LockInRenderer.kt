package com.myst.app.gl

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import com.myst.app.dsp.CarrierConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.exp
import kotlin.math.max

/**
 * Multi-pass OpenGL ES 3.0 lock-in heterodyne demodulator operating on full screen-resolution
 * uncompressed RGBA snapshot frames.
 */
class LockInRenderer(
    private val onFrameRendered: (decodeMs: Long) -> Unit
) : GLSurfaceView.Renderer {

    enum class DisplayMode(val code: Int, val label: String) {
        DECODED(0, "Decoded"),
        SPLIT(1, "Split"),
        RAW(2, "Raw")
    }

    data class RenderParams(
        val carrierRefYPerPx: Pair<Float, Float> = CarrierConfig
            .carrierVectorForAngle(12f, CarrierConfig.ANGLE_REF_Y_DEG)
            .let { it.uCyclesPerPx to it.vCyclesPerPx },
        val carrierCbPerPx: Pair<Float, Float> = CarrierConfig
            .carrierVectorForAngle(12f * CarrierConfig.CHROMA_PERIOD_SCALE, CarrierConfig.ANGLE_CB_DEG)
            .let { it.uCyclesPerPx to it.vCyclesPerPx },
        val carrierCrPerPx: Pair<Float, Float> = CarrierConfig
            .carrierVectorForAngle(12f * CarrierConfig.CHROMA_PERIOD_SCALE, CarrierConfig.ANGLE_CR_DEG)
            .let { it.uCyclesPerPx to it.vCyclesPerPx },
        val carrierPeriodPx: Float = 12f,
        val blurScale: Float = 0.55f,
        val gain: Float = 1.15f,
        val displayMode: DisplayMode = DisplayMode.DECODED,
        val splitPos: Float = 0.5f
    )

    private class PendingFrame(
        val rawRgbaBuffer: ByteBuffer,
        val rawWidth: Int,
        val rawHeight: Int,
        val rotationDegrees: Int,
        val captureStartNs: Long
    )

    private val paramsRef = AtomicReference(RenderParams())
    private val pendingFrameRef = AtomicReference<PendingFrame?>(null)

    fun updateParams(transform: (RenderParams) -> RenderParams) {
        while (true) {
            val prev = paramsRef.get()
            val next = transform(prev)
            if (paramsRef.compareAndSet(prev, next)) return
        }
    }

    fun submitFrame(
        rawRgbaBuffer: ByteBuffer,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int,
        captureStartNs: Long
    ) {
        pendingFrameRef.set(PendingFrame(rawRgbaBuffer, rawWidth, rawHeight, rotationDegrees, captureStartNs))
    }

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f,
                    1f, -1f,
                    -1f, 1f,
                    1f, 1f
                )
            )
            position(0)
        }

    private var vaoId = 0
    private var vboId = 0

    private var rotateProgram = 0
    private var blurProgram = 0
    private var mixProgram = 0
    private var reconstructProgram = 0

    // Cached uniform locations
    private var rotSensorTexLoc = -1
    private var rotDegLoc = -1
    private var blurTexLoc = -1
    private var blurTexelStepLoc = -1
    private var blurTapCountLoc = -1
    private var blurOffsetsLoc = -1
    private var blurWeightsLoc = -1
    private var blurLinearizeLoc = -1
    private var mixRawTexLoc = -1
    private var mixLowPassTexLoc = -1
    private var mixCarrierRefYLoc = -1
    private var mixCarrierCbLoc = -1
    private var mixCarrierCrLoc = -1
    private var mixBiasModeLoc = -1
    private var recRawTexLoc = -1
    private var recMixedRgLoc = -1
    private var recMixedBLoc = -1
    private var recGainLoc = -1
    private var recDisplayModeLoc = -1
    private var recSplitPosLoc = -1
    private var recBiasModeLoc = -1
    private var recViewportScaleLoc = -1

    private val kernelOffsets = FloatArray(9)
    private val kernelWeights = FloatArray(9)

    private var viewWidth = 1
    private var viewHeight = 1
    private var sensorWidth = 0
    private var sensorHeight = 0
    private var fboWidth = 0
    private var fboHeight = 0
    private var halfWidth = 0
    private var halfHeight = 0
    private var useFloatPhasor = true
    private var hasFrame = false

    // Textures and FBOs
    private var sensorTex = 0
    private var rawTex = 0
    private var rawFbo = 0
    private var lpTempTex = 0
    private var lpTempFbo = 0
    private var lpTex = 0
    private var lpFbo = 0

    private var mixRgTex = 0
    private var mixBTex = 0
    private var mixMrtFbo = 0

    private var blurTempRgTex = 0
    private var blurTempRgFbo = 0
    private var blurTempBTex = 0
    private var blurTempBFbo = 0

    private var blurOutRgTex = 0
    private var blurOutRgFbo = 0
    private var blurOutBTex = 0
    private var blurOutBFbo = 0

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)

        sensorWidth = 0
        sensorHeight = 0
        fboWidth = 0
        fboHeight = 0
        hasFrame = false
        sensorTex = 0
        rawTex = 0; rawFbo = 0
        lpTempTex = 0; lpTempFbo = 0
        lpTex = 0; lpFbo = 0
        mixRgTex = 0; mixBTex = 0; mixMrtFbo = 0
        blurTempRgTex = 0; blurTempRgFbo = 0
        blurTempBTex = 0; blurTempBFbo = 0
        blurOutRgTex = 0; blurOutRgFbo = 0
        blurOutBTex = 0; blurOutBFbo = 0

        setupQuadVao()
        rotateProgram = linkProgram(ShaderSources.QUAD_VERTEX_SHADER, ShaderSources.ROTATE_COPY_FRAGMENT_SHADER)
        blurProgram = linkProgram(ShaderSources.QUAD_VERTEX_SHADER, ShaderSources.GAUSSIAN_BLUR_FRAGMENT_SHADER)
        mixProgram = linkProgram(ShaderSources.QUAD_VERTEX_SHADER, ShaderSources.HETERODYNE_MIX_FRAGMENT_SHADER)
        reconstructProgram = linkProgram(ShaderSources.QUAD_VERTEX_SHADER, ShaderSources.RECONSTRUCT_FRAGMENT_SHADER)

        rotSensorTexLoc = GLES30.glGetUniformLocation(rotateProgram, "uSensorTex")
        rotDegLoc = GLES30.glGetUniformLocation(rotateProgram, "uRotationDeg")

        blurTexLoc = GLES30.glGetUniformLocation(blurProgram, "uTex")
        blurTexelStepLoc = GLES30.glGetUniformLocation(blurProgram, "uTexelStep")
        blurTapCountLoc = GLES30.glGetUniformLocation(blurProgram, "uTapCount")
        blurOffsetsLoc = GLES30.glGetUniformLocation(blurProgram, "uOffsets")
        blurWeightsLoc = GLES30.glGetUniformLocation(blurProgram, "uWeights")
        blurLinearizeLoc = GLES30.glGetUniformLocation(blurProgram, "uLinearize")

        mixRawTexLoc = GLES30.glGetUniformLocation(mixProgram, "uRawTex")
        mixLowPassTexLoc = GLES30.glGetUniformLocation(mixProgram, "uLowPassTex")
        mixCarrierRefYLoc = GLES30.glGetUniformLocation(mixProgram, "uCarrierRefY")
        mixCarrierCbLoc = GLES30.glGetUniformLocation(mixProgram, "uCarrierCb")
        mixCarrierCrLoc = GLES30.glGetUniformLocation(mixProgram, "uCarrierCr")
        mixBiasModeLoc = GLES30.glGetUniformLocation(mixProgram, "uBiasMode")

        recRawTexLoc = GLES30.glGetUniformLocation(reconstructProgram, "uRawTex")
        recMixedRgLoc = GLES30.glGetUniformLocation(reconstructProgram, "uMixedRG")
        recMixedBLoc = GLES30.glGetUniformLocation(reconstructProgram, "uMixedB")
        recGainLoc = GLES30.glGetUniformLocation(reconstructProgram, "uGain")
        recDisplayModeLoc = GLES30.glGetUniformLocation(reconstructProgram, "uDisplayMode")
        recSplitPosLoc = GLES30.glGetUniformLocation(reconstructProgram, "uSplitPos")
        recBiasModeLoc = GLES30.glGetUniformLocation(reconstructProgram, "uBiasMode")
        recViewportScaleLoc = GLES30.glGetUniformLocation(reconstructProgram, "uViewportScale")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = max(1, width)
        viewHeight = max(1, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        val pending = pendingFrameRef.getAndSet(null)
        if (pending != null) {
            if (pending.rawWidth != sensorWidth || pending.rawHeight != sensorHeight) {
                sensorWidth = pending.rawWidth
                sensorHeight = pending.rawHeight
                if (sensorTex != 0) {
                    GLES30.glDeleteTextures(1, intArrayOf(sensorTex), 0)
                }
                sensorTex = createTexture(
                    sensorWidth,
                    sensorHeight,
                    GLES30.GL_RGBA8,
                    GLES30.GL_RGBA,
                    GLES30.GL_UNSIGNED_BYTE,
                    filter = GLES30.GL_NEAREST
                )
            }

            val rot = ((pending.rotationDegrees % 360) + 360) % 360
            val uprightW = if (rot == 90 || rot == 270) pending.rawHeight else pending.rawWidth
            val uprightH = if (rot == 90 || rot == 270) pending.rawWidth else pending.rawHeight
            if (uprightW != fboWidth || uprightH != fboHeight) {
                fboWidth = uprightW
                fboHeight = uprightH
                halfWidth = max(1, uprightW / 2)
                halfHeight = max(1, uprightH / 2)
                allocateFramebuffers(fboWidth, fboHeight, halfWidth, halfHeight)
            }

            pending.rawRgbaBuffer.position(0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sensorTex)
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                0,
                0,
                sensorWidth,
                sensorHeight,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                pending.rawRgbaBuffer
            )

            // Pass 0: Rotate raw sensor buffer into upright rawTex on GPU (~0.3ms)
            GLES30.glBindVertexArray(vaoId)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, rawFbo)
            GLES30.glViewport(0, 0, fboWidth, fboHeight)
            GLES30.glUseProgram(rotateProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sensorTex)
            GLES30.glUniform1i(rotSensorTexLoc, 0)
            GLES30.glUniform1i(rotDegLoc, rot)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            hasFrame = true
        }

        if (!hasFrame || fboWidth <= 0 || fboHeight <= 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, viewWidth, viewHeight)
            GLES30.glClearColor(0.035f, 0.047f, 0.071f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        val p = paramsRef.get()
        val fw = fboWidth.toFloat()
        val fh = fboHeight.toFloat()
        val periodY = p.carrierPeriodPx.coerceIn(2.5f, 48f)
        val sigmaY = (periodY * p.blurScale).coerceAtLeast(1.4f)
        val sigmaC = (periodY * CarrierConfig.CHROMA_PERIOD_SCALE * p.blurScale * 1.15f).coerceAtLeast(2.0f)
        val biasMode = if (useFloatPhasor) 0 else 1

        GLES30.glBindVertexArray(vaoId)

        if (p.displayMode != DisplayMode.RAW) {
            // Pass 1: Separable Gaussian low-pass at 1/2 resolution in linear light
            runBlurPass(rawTex, lpTempFbo, halfWidth, halfHeight, 1f / fboWidth, 0f, sigmaC, linearize = true)
            runBlurPass(lpTempTex, lpFbo, halfWidth, halfHeight, 0f, 1f / halfHeight, sigmaC * 0.5f, linearize = false)

            // Pass 2: High-pass + Heterodyne mix (MRT -> mixRgTex, mixBTex)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mixMrtFbo)
            GLES30.glViewport(0, 0, fboWidth, fboHeight)
            GLES30.glUseProgram(mixProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
            GLES30.glUniform1i(mixRawTexLoc, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lpTex)
            GLES30.glUniform1i(mixLowPassTexLoc, 1)
            GLES30.glUniform2f(mixCarrierRefYLoc, p.carrierRefYPerPx.first * fw, p.carrierRefYPerPx.second * fh)
            GLES30.glUniform2f(mixCarrierCbLoc, p.carrierCbPerPx.first * fw, p.carrierCbPerPx.second * fh)
            GLES30.glUniform2f(mixCarrierCrLoc, p.carrierCrPerPx.first * fw, p.carrierCrPerPx.second * fh)
            GLES30.glUniform1i(mixBiasModeLoc, biasMode)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 3: Separable Gaussian low-pass (full-res for sharp luminance, 1/2-res for wide Cb/Cr chroma)
            runBlurPass(mixRgTex, blurTempRgFbo, fboWidth, fboHeight, 1f / fboWidth, 0f, sigmaY, linearize = false)
            runBlurPass(blurTempRgTex, blurOutRgFbo, fboWidth, fboHeight, 0f, 1f / fboHeight, sigmaY, linearize = false)

            runBlurPass(mixBTex, blurTempBFbo, halfWidth, halfHeight, 1f / fboWidth, 0f, sigmaC, linearize = false)
            runBlurPass(blurTempBTex, blurOutBFbo, halfWidth, halfHeight, 0f, 1f / halfHeight, sigmaC * 0.5f, linearize = false)
        }

        // Compute center-crop aspect-fill viewport scale
        val texAspect = fboWidth.toFloat() / fboHeight.toFloat()
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val scaleX = if (texAspect > viewAspect) viewAspect / texAspect else 1f
        val scaleY = if (texAspect > viewAspect) 1f else texAspect / viewAspect

        // Pass 4: Amplitude reconstruction & composite to screen
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
        GLES30.glUseProgram(reconstructProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glUniform1i(recRawTexLoc, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurOutRgTex)
        GLES30.glUniform1i(recMixedRgLoc, 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurOutBTex)
        GLES30.glUniform1i(recMixedBLoc, 2)
        GLES30.glUniform1f(recGainLoc, p.gain)
        GLES30.glUniform1i(recDisplayModeLoc, p.displayMode.code)
        GLES30.glUniform1f(recSplitPosLoc, p.splitPos)
        GLES30.glUniform1i(recBiasModeLoc, biasMode)
        GLES30.glUniform2f(recViewportScaleLoc, scaleX, scaleY)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glBindVertexArray(0)

        if (pending != null) {
            GLES30.glFinish()
            val decodeMs = ((System.nanoTime() - pending.captureStartNs) / 1_000_000L).coerceAtLeast(1L)
            onFrameRendered(decodeMs)
        }
    }

    private fun runBlurPass(
        srcTex: Int,
        dstFbo: Int,
        dstWidth: Int,
        dstHeight: Int,
        stepX: Float,
        stepY: Float,
        sigmaPx: Float,
        linearize: Boolean
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFbo)
        GLES30.glViewport(0, 0, dstWidth, dstHeight)
        GLES30.glUseProgram(blurProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glUniform1i(blurTexLoc, 0)
        GLES30.glUniform2f(blurTexelStepLoc, stepX, stepY)
        GLES30.glUniform1i(blurLinearizeLoc, if (linearize) 1 else 0)
        uploadGaussianKernel(sigmaPx)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun uploadGaussianKernel(sigmaPx: Float) {
        val sigma = sigmaPx.coerceAtLeast(0.8f)
        val stepScale = max(1f, (2.5f * sigma) / 16f)
        val invTwoSigmaSq = 1f / (2f * sigma * sigma)

        kernelOffsets[0] = 0f
        kernelWeights[0] = 1f
        var wSum = 1f

        for (p in 1..8) {
            val d1 = (2 * p - 1) * stepScale
            val d2 = (2 * p) * stepScale
            val w1 = exp(-(d1 * d1) * invTwoSigmaSq)
            val w2 = exp(-(d2 * d2) * invTwoSigmaSq)
            val wPair = w1 + w2
            kernelWeights[p] = wPair
            kernelOffsets[p] = if (wPair > 1e-7f) (d1 * w1 + d2 * w2) / wPair else d1
            wSum += 2f * wPair
        }

        val invSum = 1f / wSum
        for (i in 0..8) {
            kernelWeights[i] *= invSum
        }
        GLES30.glUniform1i(blurTapCountLoc, 9)
        GLES30.glUniform1fv(blurOffsetsLoc, 9, kernelOffsets, 0)
        GLES30.glUniform1fv(blurWeightsLoc, 9, kernelWeights, 0)
    }

    private fun allocateFramebuffers(width: Int, height: Int, halfW: Int, halfH: Int) {
        releaseFramebuffers()

        val rawPair = createColorFbo(width, height, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        rawTex = rawPair.first; rawFbo = rawPair.second

        val lpTempPair = createColorFbo(halfW, halfH, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        lpTempTex = lpTempPair.first; lpTempFbo = lpTempPair.second

        val lpPair = createColorFbo(halfW, halfH, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        lpTex = lpPair.first; lpFbo = lpPair.second

        useFloatPhasor = checkHalfFloatRenderable(width, height)

        val internalFormat = if (useFloatPhasor) GLES30.GL_RGBA16F else GLES30.GL_RGBA8
        val dataType = if (useFloatPhasor) GLES30.GL_HALF_FLOAT else GLES30.GL_UNSIGNED_BYTE

        mixRgTex = createTexture(width, height, internalFormat, GLES30.GL_RGBA, dataType)
        mixBTex = createTexture(width, height, internalFormat, GLES30.GL_RGBA, dataType)
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        mixMrtFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mixMrtFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, mixRgTex, 0)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT1, GLES30.GL_TEXTURE_2D, mixBTex, 0)
        GLES30.glDrawBuffers(2, intArrayOf(GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1), 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        val btRg = createColorFbo(width, height, internalFormat, GLES30.GL_RGBA, dataType)
        blurTempRgTex = btRg.first; blurTempRgFbo = btRg.second

        val btB = createColorFbo(halfW, halfH, internalFormat, GLES30.GL_RGBA, dataType)
        blurTempBTex = btB.first; blurTempBFbo = btB.second

        val boRg = createColorFbo(width, height, internalFormat, GLES30.GL_RGBA, dataType)
        blurOutRgTex = boRg.first; blurOutRgFbo = boRg.second

        val boB = createColorFbo(halfW, halfH, internalFormat, GLES30.GL_RGBA, dataType)
        blurOutBTex = boB.first; blurOutBFbo = boB.second
    }

    private fun checkHalfFloatRenderable(width: Int, height: Int): Boolean {
        val tex = createTexture(width.coerceAtMost(64), height.coerceAtMost(64), GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
        val fbo = IntArray(1)
        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0)
        GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        return status == GLES30.GL_FRAMEBUFFER_COMPLETE
    }

    private fun createColorFbo(
        width: Int,
        height: Int,
        internalFormat: Int,
        format: Int,
        type: Int
    ): Pair<Int, Int> {
        val tex = createTexture(width, height, internalFormat, format, type)
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return tex to fbos[0]
    }

    private fun createTexture(
        width: Int,
        height: Int,
        internalFormat: Int,
        format: Int,
        type: Int,
        filter: Int = GLES30.GL_LINEAR
    ): Int {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, width, height, 0, format, type, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return tex[0]
    }

    private fun releaseFramebuffers() {
        val textures = intArrayOf(rawTex, lpTempTex, lpTex, mixRgTex, mixBTex, blurTempRgTex, blurTempBTex, blurOutRgTex, blurOutBTex)
        val fbos = intArrayOf(rawFbo, lpTempFbo, lpFbo, mixMrtFbo, blurTempRgFbo, blurTempBFbo, blurOutRgFbo, blurOutBFbo)
        GLES30.glDeleteTextures(textures.size, textures, 0)
        GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
        rawTex = 0; lpTempTex = 0; lpTex = 0; mixRgTex = 0; mixBTex = 0
        blurTempRgTex = 0; blurTempBTex = 0; blurOutRgTex = 0; blurOutBTex = 0
        rawFbo = 0; lpTempFbo = 0; lpFbo = 0; mixMrtFbo = 0
        blurTempRgFbo = 0; blurTempBFbo = 0; blurOutRgFbo = 0; blurOutBFbo = 0
    }

    private fun setupQuadVao() {
        val vaos = IntArray(1)
        val vbos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        GLES30.glGenBuffers(1, vbos, 0)
        vaoId = vaos[0]
        vboId = vbos[0]

        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 8 * 4, quadVertices, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
        GLES30.glBindVertexArray(0)
    }

    private fun linkProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            error("Program link failed: $log")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("Shader compile failed: $log")
        }
        return shader
    }
}
