package com.robolink.air

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface

/** Back camera -> hardware H.264 encoder -> onFrame(access unit, isKeyframe). */
class VideoStreamer(
    private val ctx: Context,
    val width: Int,
    val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val stabilization: Boolean,
    private val onFrame: (ByteArray, Boolean) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val thread = HandlerThread("video-enc").apply { start() }
    private val handler = Handler(thread.looper)
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var config: ByteArray? = null
    @Volatile var running = false; private set

    fun start() = handler.post {
        try {
            startCodec()
            openCamera()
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
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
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
                            onFrame(out, key)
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
    private fun openCamera() {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.first()
        val chars = cm.getCameraCharacteristics(id)
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                camera = cam
                createSession(cam, chars)
            }
            override fun onDisconnected(cam: CameraDevice) {
                cam.close(); camera = null
                onError("המצלמה נותקה (אפליקציה אחרת?)")
            }
            override fun onError(cam: CameraDevice, error: Int) {
                cam.close(); camera = null
                onError("שגיאת מצלמה $error")
            }
        }, handler)
    }

    private fun createSession(cam: CameraDevice, chars: CameraCharacteristics) {
        val s = surface ?: return
        @Suppress("DEPRECATION")
        cam.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(sess: CameraCaptureSession) {
                session = sess
                try {
                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(s)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        (ranges?.firstOrNull { it.lower == fps && it.upper == fps }
                            ?: ranges?.filter { it.upper == fps }?.maxByOrNull { it.lower })
                            ?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.lower, it.upper)) }
                        val stabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                        if (stabilization && stabModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                        }
                    }
                    sess.setRepeatingRequest(req.build(), null, handler)
                } catch (e: Exception) {
                    onError("מצלמה: ${e.message}")
                }
            }
            override fun onConfigureFailed(sess: CameraCaptureSession) {
                onError("הגדרת המצלמה נכשלה (רזולוציה לא נתמכת?)")
            }
        }, handler)
    }

    fun requestKeyframe() = handler.post {
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {}
    }

    fun stop() {
        handler.post {
            running = false
            try { session?.close() } catch (_: Exception) {}
            try { camera?.close() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            surface?.release()
            session = null; camera = null; codec = null; surface = null
        }
        thread.quitSafely()
    }
}
