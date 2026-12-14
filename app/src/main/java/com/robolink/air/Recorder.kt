package com.robolink.air

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves the streamed H.264 (same quality as sent to the ground) to an MP4 in the phone's
 * Movies/RoboLink folder. No second encoder, so it costs almost no CPU or heat.
 * Recording starts at the next keyframe. All calls come from the video encoder thread.
 */
class Recorder(ctx: Context, format: MediaFormat, rotation: Int) {
    private val resolver = ctx.contentResolver
    private var uri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null
    private val muxer: MediaMuxer
    private val track: Int
    private var started = false
    private var firstPts = -1L
    private val info = MediaCodec.BufferInfo()
    val startedAtMs = System.currentTimeMillis()

    init {
        val name = "RoboLink_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        muxer = if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/RoboLink")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val u = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            uri = u
            val fd = resolver.openFileDescriptor(u, "rw") ?: throw IllegalStateException("open failed")
            pfd = fd
            MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: ctx.filesDir
            MediaMuxer(File(dir, name).absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
        if (rotation in listOf(0, 90, 180, 270)) muxer.setOrientationHint(rotation)
        track = muxer.addTrack(format)
    }

    fun write(data: ByteArray, key: Boolean, ptsUs: Long) {
        if (!started) {
            if (!key) return
            muxer.start()
            started = true
            firstPts = ptsUs
        }
        info.set(0, data.size, ptsUs - firstPts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        muxer.writeSampleData(track, ByteBuffer.wrap(data), info)
    }

    /** Finishes the file; an empty recording (no keyframe yet) is deleted. */
    fun stop() {
        try { if (started) muxer.stop() } catch (_: Exception) {}
        try { muxer.release() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        val u = uri ?: return
        try {
            if (started) resolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            else resolver.delete(u, null, null)
        } catch (_: Exception) {}
    }
}
