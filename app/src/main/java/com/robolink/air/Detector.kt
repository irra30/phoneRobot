package com.robolink.air

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import java.nio.ByteBuffer

/** One detected object; x, y, w, h are 0..1 of the frame (camera sensor orientation, like the video). */
data class Det(val x: Float, val y: Float, val w: Float, val h: Float, val label: String, val score: Float)

data class DetResult(val width: Int, val height: Int, val ms: Int, val dets: List<Det>) {
    fun encode(): ByteArray {
        val b = ByteBuffer.allocate(16 + dets.size * 64)
        b.putShort(width.toShort()).putShort(height.toShort()).putShort(ms.coerceAtMost(65535).toShort())
        b.put(dets.size.coerceAtMost(255).toByte())
        for (d in dets.take(255)) {
            b.putFloat(d.x).putFloat(d.y).putFloat(d.w).putFloat(d.h)
            b.put((d.score * 100).toInt().coerceIn(0, 100).toByte())
            val l = d.label.toByteArray().let { it.copyOf(minOf(it.size, 40)) }
            b.put(l.size.toByte()).put(l)
        }
        return b.array().copyOf(b.position())
    }
}

/**
 * On-device object detection with MediaPipe EfficientDet-Lite0 (80 COCO classes: person, car, dog…).
 * Runs on the camera's analysis thread, at most [maxFps] times a second, only while [enabled].
 * Uses the GPU when it can (faster, less heat) and falls back to the CPU.
 */
class Detector(
    private val ctx: Context,
    private val onResult: (DetResult) -> Unit,
    private val onError: (String) -> Unit,
    private val maxFps: Int = 8,
) {
    @Volatile var enabled = false
    /** 0 = not loaded yet, 1 = ready on CPU, 2 = failed to load, 3 = ready on GPU. */
    @Volatile var state = 0; private set
    @Volatile var lastMs = 0; private set

    private var detector: ObjectDetector? = null
    private var bitmap: Bitmap? = null
    private var pixels = IntArray(0)
    private var lastRun = 0L
    private var gpuFailed = false

    fun process(img: Image) {
        if (!enabled || state == 2) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRun < 1000L / maxFps) return
        lastRun = now
        val det = detector ?: create() ?: return

        // The analysis frames are large (for the landing marker); the model only needs ~640 px.
        val step = if (img.width >= 1200) 2 else 1
        val w = img.width / step
        val h = img.height / step
        val bmp = bitmap?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bitmap = it; pixels = IntArray(w * h) }
        yuvToBitmap(img, bmp, step)

        val t0 = SystemClock.elapsedRealtime()
        val res = try {
            det.detect(BitmapImageBuilder(bmp).build())
        } catch (e: Throwable) {
            if (state != 3) throw e
            // GPU delegate failed at run time: retry on the CPU from the next frame.
            gpuFailed = true
            close()
            state = 0
            return
        }
        lastMs = (SystemClock.elapsedRealtime() - t0).toInt()

        val list = res.detections().map { d ->
            val bb = d.boundingBox()
            val c = d.categories().firstOrNull()
            Det(bb.left / w, bb.top / h, bb.width() / w, bb.height() / h, c?.categoryName() ?: "?", c?.score() ?: 0f)
        }
        onResult(DetResult(w, h, lastMs, list))
    }

    private fun build(delegate: Delegate): ObjectDetector {
        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("efficientdet_lite0.tflite").setDelegate(delegate).build())
            .setRunningMode(RunningMode.IMAGE)
            .setMaxResults(15)
            .setScoreThreshold(0.4f)
            .build()
        return ObjectDetector.createFromOptions(ctx, options)
    }

    private fun create(): ObjectDetector? {
        if (!gpuFailed) {
            try { return build(Delegate.GPU).also { detector = it; state = 3 } } catch (_: Throwable) { gpuFailed = true }
        }
        return try {
            build(Delegate.CPU).also { detector = it; state = 1 }
        } catch (e: Throwable) {
            state = 2
            onError("AI: טעינת המודל נכשלה – ${e.message}")
            null
        }
    }

    private fun yuvToBitmap(img: Image, bmp: Bitmap, step: Int) {
        val w = bmp.width
        val h = bmp.height
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yB = yP.buffer; val uB = uP.buffer; val vB = vP.buffer
        val yRow = yP.rowStride; val yPix = yP.pixelStride
        val uvRow = uP.rowStride; val uvPix = uP.pixelStride
        val out = pixels
        for (j in 0 until h) {
            val sj = j * step
            val yOff = sj * yRow
            val uvOff = (sj shr 1) * uvRow
            for (i in 0 until w) {
                val si = i * step
                val y = yB.get(yOff + si * yPix).toInt() and 0xff
                val uvI = uvOff + (si shr 1) * uvPix
                val u = (uB.get(uvI).toInt() and 0xff) - 128
                val v = (vB.get(uvI).toInt() and 0xff) - 128
                val r = (y + 1.402f * v).toInt().coerceIn(0, 255)
                val g = (y - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
                val b = (y + 1.772f * u).toInt().coerceIn(0, 255)
                out[j * w + i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bmp.setPixels(out, 0, w, 0, 0, w, h)
    }

    fun close() {
        try { detector?.close() } catch (_: Throwable) {}
        detector = null
    }
}
