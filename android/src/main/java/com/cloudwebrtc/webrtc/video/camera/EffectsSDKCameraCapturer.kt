package com.cloudwebrtc.webrtc.video.camera

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.util.Size
import com.effectssdk.tsvb.AuthStatus
import com.effectssdk.tsvb.Camera
import com.effectssdk.tsvb.SDKFactory
import com.effectssdk.tsvb.pipeline.CameraPipeline
import com.effectssdk.tsvb.pipeline.OnFrameAvailableListener
import com.effectssdk.tsvb.pipeline.PipelineError
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.CapturerObserver
import org.webrtc.NV21Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import java.net.URL

/**
 * Custom video capturer for Effects SDK
 */
class EffectsSDKVideoCapturer(
    device: String,
    private val enumerator: CameraEnumerator
) : CameraVideoCapturer {

    private val pipelineLock = Any()
    private var context: Context? = null
    private var capturerObserver: CapturerObserver? = null
    private var cameraPipeline: CameraPipeline? = null
    private val pendingConfiguration = mutableListOf<(CameraPipeline) -> Unit>()
    // Values used to translate Flutter's mutually exclusive modes to individual SDK effects.
    private var blurPower = 0f
    private var backgroundBitmap: Bitmap? = null
    private var backgroundRemoved = false
    private var colorGradingReference: Bitmap? = null
    private var colorGradingSelected = false
    private var selectedCamera = if (enumerator.isFrontFacing(device)) Camera.FRONT else Camera.BACK
    private var resolution = Size(1280, 720)
    private var captureRequested = false
    private var videoEnabled = true
    private var frameListener: OnFrameAvailableListener? = null
    private var capturerStarted = false

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper?,
        context: Context?,
        observer: CapturerObserver?
    ) {
        synchronized(pipelineLock) {
            this.context = context?.applicationContext
            capturerObserver = observer
        }
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        synchronized(pipelineLock) {
            updateResolution(width, height)
            captureRequested = true
            updateCapture()
        }
    }

    override fun stopCapture() {
        synchronized(pipelineLock) {
            captureRequested = false
            updateCapture()
        }
    }

    fun enableVideo(enabled: Boolean) {
        synchronized(pipelineLock) {
            videoEnabled = enabled
            updateCapture()
        }
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        synchronized(pipelineLock) { updateResolution(width, height) }
    }

    private fun updateResolution(width: Int, height: Int) {
        val size = Size(width, height)
        if (size != resolution) {
            resolution = size
            cameraPipeline?.setResolution(size)
        }
    }

    override fun dispose() {
        synchronized(pipelineLock) {
            context = null
            captureRequested = false
            updateCapture()
            cameraPipeline?.release()
            cameraPipeline = null
            pendingConfiguration.clear()
            backgroundBitmap = null
            colorGradingReference = null
            capturerObserver = null
        }
    }

    override fun isScreencast() = false

    override fun switchCamera(switchEventsHandler: CameraVideoCapturer.CameraSwitchHandler?) {
        synchronized(pipelineLock) {
            val camera = if (selectedCamera == Camera.FRONT) Camera.BACK else Camera.FRONT
            switchTo(camera, switchEventsHandler)
        }
    }

    override fun switchCamera(
        switchEventsHandler: CameraVideoCapturer.CameraSwitchHandler?,
        cameraName: String?
    ) {
        if (cameraName == null || cameraName !in enumerator.deviceNames) {
            switchEventsHandler?.onCameraSwitchError("Unknown camera: $cameraName")
            return
        }
        val camera = if (enumerator.isFrontFacing(cameraName)) Camera.FRONT else Camera.BACK
        synchronized(pipelineLock) { switchTo(camera, switchEventsHandler) }
    }

    private fun switchTo(camera: Camera, handler: CameraVideoCapturer.CameraSwitchHandler?) {
        selectedCamera = camera
        cameraPipeline?.apply {
            setFlipX(camera == Camera.FRONT)
            switchCamera(camera)
        }
        handler?.onCameraSwitchDone(camera == Camera.FRONT)
    }

    private fun updateCapture() {
        val pipeline = cameraPipeline ?: return
        if (captureRequested && videoEnabled) {
            if (frameListener != null) return
            frameListener = createFrameListener()
            pipeline.setOnFrameAvailableListener(frameListener)
            pipeline.startPipeline()
            return
        }

        if (frameListener == null) return
        frameListener = null
        pipeline.setOnFrameAvailableListener(null)
        pipeline.stopPipeline()
        if (capturerStarted) {
            capturerStarted = false
            capturerObserver?.onCapturerStopped()
        }
    }

    private fun createFrameListener() = object : OnFrameAvailableListener {
        override fun onNewFrame(bitmap: Bitmap, timestamp: Long) {
            val buffer = try {
                bitmap.toNv21Buffer()
            } finally {
                bitmap.recycle()
            }
            // Effects SDK supplies microseconds. WebRTC expects nanoseconds.
            val frame = VideoFrame(buffer, 0, timestamp * 1_000)
            try {
                synchronized(pipelineLock) {
                    if (frameListener !== this) return
                    val observer = capturerObserver ?: return
                    if (!capturerStarted) {
                        capturerStarted = true
                        observer.onCapturerStarted(true)
                    }
                    observer.onFrameCaptured(frame)
                }
            } finally {
                frame.release()
            }
        }
    }

    fun initializeEffectsSdk(customerId: String, url: String?, callback: EffectsSdkInitCallback) {
        val appContext = synchronized(pipelineLock) { context }
        if (appContext == null) {
            callback.onResult(AuthStatus.INACTIVE)
            return
        }

        val factory = try {
            SDKFactory.create(appContext)
        } catch (error: Exception) {
            callback.onResult(reportInitializationError(error))
            return
        } catch (error: UnsatisfiedLinkError) {
            callback.onResult(reportInitializationError(error))
            return
        }
        try {
            factory.auth(customerId, url?.let { URL(it) }) { result ->
                val status = try {
                    finishAuthorization(factory, result.status)
                } catch (error: Exception) {
                    reportInitializationError(error)
                } finally {
                    factory.release()
                }
                callback.onResult(status)
            }
        } catch (error: Exception) {
            factory.release()
            callback.onResult(reportInitializationError(error))
        }
    }

    fun initializeEffectsSdkLocal(localKey: String): AuthStatus {
        val appContext = synchronized(pipelineLock) { context } ?: return AuthStatus.INACTIVE
        return try {
            val factory = SDKFactory.create(appContext)
            try {
                finishAuthorization(factory, factory.authWithKey(localKey).status)
            } finally {
                factory.release()
            }
        } catch (error: Exception) {
            reportInitializationError(error)
        } catch (error: UnsatisfiedLinkError) {
            reportInitializationError(error)
        }
    }

    private fun finishAuthorization(factory: SDKFactory, status: AuthStatus): AuthStatus {
        if (status != AuthStatus.ACTIVE) return status
        synchronized(pipelineLock) {
            val appContext = context ?: return AuthStatus.INACTIVE
            if (cameraPipeline != null) return status
            val pipeline = factory.createCameraPipeline(
                appContext,
                camera = selectedCamera,
                resolution = resolution
            )
            try {
                pipeline.setFlipX(selectedCamera == Camera.FRONT)
                pendingConfiguration.forEach { it(pipeline) }
                cameraPipeline = pipeline
                updateCapture()
                pendingConfiguration.clear()
            } catch (error: Exception) {
                frameListener = null
                cameraPipeline = null
                pipeline.release()
                throw error
            }
        }
        return status
    }

    private fun reportInitializationError(error: Throwable): AuthStatus {
        Log.w(TAG, "Could not initialize Effects SDK (${error.javaClass.simpleName})")
        return AuthStatus.ERROR
    }

    private fun configurePipeline(configure: (CameraPipeline) -> Unit) {
        synchronized(pipelineLock) {
            if (context == null) return
            val pipeline = cameraPipeline
            if (pipeline != null) {
                configure(pipeline)
            } else {
                // Accept settings made after getUserMedia but before authorization completes.
                pendingConfiguration.add(configure)
            }
        }
    }

    fun setPipelineMode(pipelineMode: String) {
        val value = pipelineMode.substringAfter('.')
        val mode = when (value) {
            "noEffects", "NO_EFFECT" -> BackgroundMode.NONE
            else -> BackgroundMode.valueOf(value.uppercase())
        }
        configurePipeline { pipeline ->
            backgroundRemoved = mode == BackgroundMode.REMOVE
            when (mode) {
                BackgroundMode.BLUR -> {
                    pipeline.disableReplaceBackground()
                    checkEffect("enableBlurBackground", pipeline.enableBlurBackground(blurPower))
                }
                BackgroundMode.REPLACE, BackgroundMode.REMOVE -> {
                    pipeline.disableBlurBackground()
                    pipeline.setBackground(if (backgroundRemoved) null else backgroundBitmap)
                    checkEffect("enableReplaceBackground", pipeline.enableReplaceBackground())
                }
                BackgroundMode.NONE -> {
                    pipeline.disableBlurBackground()
                    pipeline.disableReplaceBackground()
                }
            }
        }
    }

    fun getPipelineMode(): String = synchronized(pipelineLock) {
        val pipeline = cameraPipeline ?: return@synchronized BackgroundMode.NONE.channelName
        when {
            pipeline.isReplaceBackgroundEnabled() ->
                if (backgroundRemoved) BackgroundMode.REMOVE else BackgroundMode.REPLACE
            pipeline.isBlurBackgroundEnabled() -> BackgroundMode.BLUR
            else -> BackgroundMode.NONE
        }.channelName
    }

    fun setBlurPower(power: Float) = configurePipeline { pipeline ->
        blurPower = power
        pipeline.setBlurPower(power)
    }

    fun enableBeautification(enabled: Boolean) = configurePipeline { pipeline ->
        if (enabled) checkEffect("enableBeautification", pipeline.enableBeautification())
        else pipeline.disableBeautification()
    }

    fun isBeautificationEnabled(): Boolean = synchronized(pipelineLock) {
        cameraPipeline?.isBeautificationEnabled() ?: false
    }

    fun setBeautificationPower(power: Double) = configurePipeline {
        it.setBeautificationLevel(power.toFloat())
    }

    fun getZoomLevel(): Double = synchronized(pipelineLock) {
        val pipeline = cameraPipeline ?: return@synchronized 0.0
        if (pipeline.isSmartZoomEnabled()) pipeline.getSmartZoomLevel().toDouble() else 0.0
    }

    fun setZoomLevel(zoomLevel: Double) = configurePipeline { pipeline ->
        if (zoomLevel > 0) {
            checkEffect("enableSmartZoom", pipeline.enableSmartZoom())
            pipeline.setSmartZoomLevel(zoomLevel.toFloat())
        } else {
            pipeline.disableSmartZoom()
        }
    }

    fun enableSharpening(enabled: Boolean) = configurePipeline { pipeline ->
        if (enabled) checkEffect("enableSharpening", pipeline.enableSharpening())
        else pipeline.disableSharpening()
    }

    fun getSharpeningStrength(): Double = synchronized(pipelineLock) {
        cameraPipeline?.getSharpeningPower()?.toDouble() ?: 0.0
    }

    fun setSharpeningStrength(strength: Double) = configurePipeline {
        it.setSharpeningPower(strength.toFloat())
    }

    fun setColorCorrectionMode(mode: String) = configurePipeline { pipeline ->
        val value = mode.substringAfter('.')
        colorGradingSelected = value == "colorGradingMode"
        if (value != "lowLightMode") pipeline.disableLowLightAdjustment()
        when (value) {
            "colorCorrectionMode" -> checkEffect("enableColorCorrection", pipeline.enableColorCorrection())
            "colorGradingMode" -> applyColorGrading(pipeline)
            "lowLightMode" -> {
                pipeline.disableColorCorrection()
                checkEffect("enableLowLightAdjustment", pipeline.enableLowLightAdjustment())
            }
            else -> pipeline.disableColorCorrection()
        }
    }

    fun setColorFilterStrength(strength: Double) = configurePipeline { pipeline ->
        // Flutter exposes one strength for automatic correction, grading and low-light adjustment.
        pipeline.setColorCorrectionPower(strength.toFloat())
        pipeline.setLowLightAdjustmentPower(strength.toFloat())
    }

    fun setColorGradingReference(bitmap: Bitmap) = configurePipeline { pipeline ->
        colorGradingReference = bitmap
        if (colorGradingSelected) applyColorGrading(pipeline)
    }

    private fun applyColorGrading(pipeline: CameraPipeline) {
        val reference = colorGradingReference
        if (reference == null) {
            pipeline.disableColorCorrection()
        } else {
            checkEffect("enableColorCorrectionWithReference", pipeline.enableColorCorrectionWithReference(reference))
        }
    }

    fun setBackgroundBitmap(bitmap: Bitmap) = configurePipeline { pipeline ->
        backgroundBitmap = bitmap
        if (!backgroundRemoved) pipeline.setBackground(bitmap)
    }

    fun enableNoiseSuppression(enabled: Boolean) = configurePipeline { pipeline ->
        if (enabled) checkEffect("enableNoiseSuppression", pipeline.enableNoiseSuppression())
        else pipeline.disableNoiseSuppression()
    }

    fun enablePortraitLighting(enabled: Boolean) = configurePipeline { pipeline ->
        if (enabled) checkEffect("enablePortraitLighting", pipeline.enablePortraitLighting())
        else pipeline.disablePortraitLighting()
    }

    fun setPortraitLightingOptions(lightStrength: Double?, backgroundDarkness: Double?) =
        configurePipeline { pipeline ->
            val previous = pipeline.getPortraitLightingOptions()
            pipeline.setPortraitLightingOptions(previous.copy(
                lightStrength = lightStrength?.toFloat() ?: previous.lightStrength,
                backgroundDarkness = backgroundDarkness?.toFloat() ?: previous.backgroundDarkness
            ))
        }

    fun setColorCorrectionConfig(
        autoMode: Boolean?,
        whiteBalance: Double?,
        exposure: Double?,
        temperature: Double?,
        tint: Double?,
        vibrance: Double?,
        contrast: Double?,
        updatePeriodMs: Double?
    ) = configurePipeline { pipeline ->
        val previous = pipeline.getColorCorrectionConfig()
        pipeline.setColorCorrectionConfig(previous.copy(
            autoMode = autoMode ?: previous.autoMode,
            whiteBalance = whiteBalance?.toFloat() ?: previous.whiteBalance,
            exposure = exposure?.toFloat() ?: previous.exposure,
            temperature = temperature?.toFloat() ?: previous.temperature,
            tint = tint?.toFloat() ?: previous.tint,
            vibrance = vibrance?.toFloat() ?: previous.vibrance,
            contrast = contrast?.toFloat() ?: previous.contrast,
            updatePeriodMs = updatePeriodMs?.toFloat() ?: previous.updatePeriodMs
        ))
    }

    private fun checkEffect(operation: String, error: PipelineError) {
        if (error != PipelineError.OK) Log.w(TAG, "$operation failed: $error")
    }

    fun interface EffectsSdkInitCallback {
        fun onResult(status: AuthStatus)
    }

    private companion object {
        const val TAG = "EffectsSDKVideoCapturer"
    }

    private enum class BackgroundMode(val channelName: String) {
        NONE("NO_EFFECTS"), BLUR("BLUR"), REPLACE("REPLACE"), REMOVE("REMOVE")
    }
}

// NV21 stores one luma byte per pixel, followed by a V/U pair per 2x2 block.
private fun Bitmap.toNv21Buffer(): NV21Buffer {
    val frameWidth = width
    val frameHeight = height
    val pixels = IntArray(frameWidth * frameHeight)
    getPixels(pixels, 0, frameWidth, 0, 0, frameWidth, frameHeight)
    val chromaWidth = (frameWidth + 1) / 2
    val chromaHeight = (frameHeight + 1) / 2
    val bytes = ByteArray(pixels.size + 2 * chromaWidth * chromaHeight)
    var chromaIndex = pixels.size
    for (row in 0 until frameHeight) {
        for (column in 0 until frameWidth) {
            val index = row * frameWidth + column
            val pixel = pixels[index]
            val red = (pixel ushr 16) and 0xff
            val green = (pixel ushr 8) and 0xff
            val blue = pixel and 0xff
            bytes[index] = (((66 * red + 129 * green + 25 * blue + 128) shr 8) + 16).toByte()
            if (row % 2 == 0 && column % 2 == 0) {
                bytes[chromaIndex++] = (((112 * red - 94 * green - 18 * blue + 128) shr 8) + 128).toByte()
                bytes[chromaIndex++] = (((-38 * red - 74 * green + 112 * blue + 128) shr 8) + 128).toByte()
            }
        }
    }
    return NV21Buffer(bytes, frameWidth, frameHeight, null)
}
