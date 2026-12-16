package com.robolink.air

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface

/** A camera the ground station can switch to. facing: 0 front, 1 back, 2 external. */
data class CamInfo(
    val id: String,
    val facing: Int,
    val orientation: Int,
    val zoomMin: Float,
    val zoomMax: Float,
    val focalMm: Float,
    val hasFlash: Boolean,
)

/**
 * Camera -> hardware H.264 encoder -> onFrame(access unit, isKeyframe, presentation time µs).
 * The encoder keeps running while the camera is switched, so the stream never restarts.
 * The bitrate can change live; the resolution can't (make a new VideoStreamer).
 */
class VideoStreamer(
    private val ctx: Context,
    val width: Int,
    val height: Int,
    val fps: Int,
    initialBitrate: Int,
    private val stabilization: Boolean,
    initialCamera: String?,
    private val onFrame: (ByteArray, Boolean, Long) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val thread = HandlerThread("video-enc").apply { start() }
    private val handler = Handler(thread.looper)
    private val cm = ctx.getSystemService(CameraManager::class.java)
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null
    private var chars: CameraCharacteristics? = null
    private var config: ByteArray? = null
    @Volatile var running = false; private set
    @Volatile var bitrate = initialBitrate; private set
    /** The encoder's output format (with SPS/PPS), needed to record to MP4. */
    @Volatile var outputFormat: MediaFormat? = null; private set
    /** True if frame timestamps use the phone's elapsedRealtime clock (so latency can be measured). */
    @Volatile var realtimeClock = false; private set

    // Small second camera stream for on-device AI (same field of view and zoom as the video).
    private val analysisThread = HandlerThread("video-analysis").apply { start() }
    private val analysisHandler = Handler(analysisThread.looper)
    private var reader: ImageReader? = null
    /** Called on the analysis thread with the newest frame; the image is closed afterwards. */
    @Volatile var analyzer: ((Image) -> Unit)? = null
    private var analysisSize: Size? = null
    /** Pinhole model of the analysis frames at the current camera and zoom (null if unknown). */
    @Volatile var analysisIntrinsics: Intrinsics? = null; private set

    val cameras: List<CamInfo> = listCameras()
    @Volatile var cameraId: String = initialCamera?.takeIf { id -> cameras.any { it.id == id } }
        ?: cameras.firstOrNull { it.facing == CameraCharacteristics.LENS_FACING_BACK }?.id
        ?: cameras.firstOrNull()?.id ?: "0"
        private set
    @Volatile var zoom = 1f; private set
    @Volatile var torch = false; private set

    private fun listCameras(): List<CamInfo> = try {
        cm.cameraIdList.mapNotNull { id ->
            val c = cm.getCameraCharacteristics(id)
            val facing = c.get(CameraCharacteristics.LENS_FACING) ?: return@mapNotNull null
            val range = if (Build.VERSION.SDK_INT >= 30) c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
            val maxDigital = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            CamInfo(
                id = id,
                facing = facing,
                orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
                zoomMin = range?.lower ?: 1f,
                zoomMax = range?.upper ?: maxDigital,
                focalMm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f,
                hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            )
        }
    } catch (_: Exception) { emptyList() }

    private fun info() = cameras.firstOrNull { it.id == cameraId }

    fun start() = handler.post {
        try {
            startCodec()
            openCamera(cameraId)
            running = true
        } catch (e: Exception) {
            onError("וידאו: ${e.message}")
        }
    }

    private fun startCodec() {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val c = MediaCodec.createEncoderByType(mime)
        val caps = c.codecInfo.getCapabilitiesForType(mime)
        val fmt = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (caps.encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
            // Baseline = no B-frames = lower latency
            caps.profileLevels.filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline }
                .maxByOrNull { it.level }?.let {
                    setInteger(MediaFormat.KEY_PROFILE, it.profile)
                    setInteger(MediaFormat.KEY_LEVEL, it.level)
                }
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) { outputFormat = format }
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                onError("מקודד: ${e.diagnosticInfo}")
            }
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && info.size > 0) {
                        val data = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(data)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            config = data
                        } else {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            val cfg = config
                            val out = if (key && cfg != null && firstNalType(data) != 7) cfg + data else data
                            onFrame(out, key, info.presentationTimeUs)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (_: IllegalStateException) { /* codec stopped */ }
            }
        }, handler)
        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = c.createInputSurface()
        c.start()
        codec = c
    }

    private fun firstNalType(d: ByteArray): Int {
        var i = 0
        while (i + 3 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0) {
                if (d[i + 2].toInt() == 1) return d[i + 3].toInt() and 0x1f
                if (d[i + 2].toInt() == 0 && i + 4 < d.size && d[i + 3].toInt() == 1) return d[i + 4].toInt() and 0x1f
            }
            i++
        }
        return -1
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(id: String) {
        val c = cm.getCameraCharacteristics(id)
        chars = c
        realtimeClock = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                if (id != cameraId) { cam.close(); return } // switched again meanwhile
                camera = cam
                createSession(cam, c, withAnalysis = true)
            }
            override fun onDisconnected(cam: CameraDevice) {
                cam.close()
                if (camera == cam) camera = null
                onError("המצלמה נותקה (אפליקציה אחרת?)")
            }
            override fun onError(cam: CameraDevice, error: Int) {
                cam.close()
                if (camera == cam) camera = null
                onError("שגיאת מצלמה $error")
            }
        }, handler)
    }

    // Same aspect ratio as the video; about 960-1280 px wide so a landing marker is still found from height.
    private fun pickAnalysisSize(c: CameraCharacteristics): Size? {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it.width in 320..1280 } ?: return null
        val aspect = width.toFloat() / height
        val same = sizes.filter { kotlin.math.abs(it.width.toFloat() / it.height - aspect) < 0.02f }.ifEmpty { sizes }
        return same.filter { it.width >= 960 }.minByOrNull { it.width } ?: same.maxByOrNull { it.width }
    }

    private fun updateIntrinsics() {
        val c = chars
        val sz = analysisSize
        if (c == null || sz == null) { analysisIntrinsics = null; return }
        val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
        if (active == null || phys == null || pix == null || f == null || phys.width <= 0f || phys.height <= 0f) {
            analysisIntrinsics = null; return
        }
        analysisIntrinsics = MarkerGeometry.intrinsics(
            active.width().toFloat(), active.height().toFloat(),
            f / phys.width * pix.width, f / phys.height * pix.height,
            zoom, sz.width, sz.height,
        )
    }

    private fun createSession(cam: CameraDevice, c: CameraCharacteristics, withAnalysis: Boolean) {
        val s = surface ?: return
        reader?.close()
        reader = null
        val r = if (withAnalysis) pickAnalysisSize(c)?.let { sz ->
            ImageReader.newInstance(sz.width, sz.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ rd ->
                    val img = try { rd.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    try { analyzer?.invoke(img) } catch (_: Throwable) {} finally { img.close() }
                }, analysisHandler)
            }
        } else null
        reader = r
        analysisSize = if (r != null) Size(r.width, r.height) else null
        updateIntrinsics()
        val outputs = if (r != null) listOf(s, r.surface) else listOf(s)
        @Suppress("DEPRECATION")
        cam.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(sess: CameraCaptureSession) {
                if (camera != cam) { sess.close(); return }
                session = sess
                try {
                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(s)
                        r?.let { addTarget(it.surface) }
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        (ranges?.firstOrNull { it.lower == fps && it.upper == fps }
                            ?: ranges?.filter { it.upper == fps }?.maxByOrNull { it.lower })
                            ?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.lower, it.upper)) }
                        val stabModes = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                        if (stabilization && stabModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                        }
                    }
                    request = req
                    applyControls(req, c)
                    sess.setRepeatingRequest(req.build(), null, handler)
                    requestKeyframeNow()
                } catch (e: Exception) {
                    onError("מצלמה: ${e.message}")
                }
            }
            override fun onConfigureFailed(sess: CameraCaptureSession) {
                if (r != null) {
                    // This camera can't do the extra stream: keep video, drop AI frames.
                    createSession(cam, c, withAnalysis = false)
                } else {
                    onError("הגדרת המצלמה נכשלה (רזולוציה לא נתמכת?)")
                }
            }
        }, handler)
    }

    private fun applyControls(b: CaptureRequest.Builder, c: CameraCharacteristics) {
        if (Build.VERSION.SDK_INT >= 30) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        } else {
            val a = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (a != null) {
                val z = zoom.coerceAtLeast(1f)
                val w = (a.width() / z).toInt()
                val h = (a.height() / z).toInt()
                b.set(CaptureRequest.SCALER_CROP_REGION,
                    Rect((a.width() - w) / 2, (a.height() - h) / 2, (a.width() + w) / 2, (a.height() + h) / 2))
            }
        }
        b.set(CaptureRequest.FLASH_MODE,
            if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
    }

    private fun refresh() {
        val b = request ?: return
        val s = session ?: return
        val c = chars ?: return
        try {
            applyControls(b, c)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
            onError("מצלמה: ${e.message}")
        }
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        session = null; camera = null; request = null; reader = null
    }

    fun switchCamera(id: String) = handler.post {
        val inf = cameras.firstOrNull { it.id == id } ?: return@post
        if (id == cameraId && camera != null) return@post
        closeCamera()
        cameraId = id
        zoom = 1f.coerceIn(inf.zoomMin, inf.zoomMax)
        torch = false
        try { openCamera(id) } catch (e: Exception) { onError("החלפת מצלמה: ${e.message}") }
    }

    fun setZoom(z: Float) = handler.post {
        val inf = info() ?: return@post
        zoom = z.coerceIn(inf.zoomMin, inf.zoomMax)
        updateIntrinsics()
        refresh()
    }

    fun setTorch(on: Boolean) = handler.post {
        torch = on && info()?.hasFlash == true
        refresh()
    }

    private fun requestKeyframeNow() {
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {}
    }

    fun requestKeyframe() = handler.post { requestKeyframeNow() }

    /** Changes the encoder bitrate without restarting the stream. */
    fun setBitrate(bps: Int) = handler.post {
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
            bitrate = bps
        } catch (_: Exception) {}
    }

    fun stop() {
        handler.post {
            running = false
            closeCamera()
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            surface?.release()
            codec = null; surface = null
        }
        thread.quitSafely()
        analysisThread.quitSafely()
    }
}
