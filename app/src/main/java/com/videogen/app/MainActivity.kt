package com.videogen.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import java.io.File

data class MediaItem(
    val id: Long, val uri: Uri, val displayName: String, val mimeType: String
)

object GalleryHelper {
    fun getImages(context: Context, limit: Int = 100): List<MediaItem> {
        val items = mutableListOf<MediaItem>()
        val collection = android.provider.MediaStore.Images.Media
            .getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            android.provider.MediaStore.Images.Media._ID,
            android.provider.MediaStore.Images.Media.DISPLAY_NAME,
            android.provider.MediaStore.Images.Media.MIME_TYPE
        )
        val sortOrder = "${android.provider.MediaStore.Images.Media.DATE_ADDED} DESC"
        context.contentResolver.query(collection, projection, null, null, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media.MIME_TYPE)
            var count = 0
            while (cursor.moveToNext() && count < limit) {
                val id = cursor.getLong(idCol)
                items.add(MediaItem(id,
                    android.content.ContentUris.withAppendedId(collection, id),
                    cursor.getString(nameCol) ?: "", cursor.getString(mimeCol) ?: ""))
                count++
            }
        }
        return items
    }
}

object VideoGenerator {
    fun createSlideshow(
        context: Context, imageUris: List<Uri>, durationPerImage: Int = 3, outputPath: String
    ): String? {
        var enc: MediaCodec? = null
        var mux: MediaMuxer? = null
        return try {
            val w = 1080; val h = 1920; val fps = 2
            val frameDurUs = 1_000_000L / fps

            mux = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc!!.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc!!.start()

            val info = MediaCodec.BufferInfo()
            var track = -1; var started = false; var pts = 0L

            fun drain(eos: Boolean) {
                while (true) {
                    val idx = enc!!.dequeueOutputBuffer(info, if (eos) 10_000 else 0)
                    if (idx >= 0) {
                        val buf = enc!!.getOutputBuffer(idx)
                        if (buf != null && info.size > 0) {
                            if (!started) { track = mux!!.addTrack(enc!!.outputFormat); mux!!.start(); started = true }
                            mux!!.writeSampleData(track, buf, info)
                        }
                        enc!!.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!started) { track = mux!!.addTrack(enc!!.outputFormat); mux!!.start(); started = true }
                    } else break
                }
            }

            val pixels = IntArray(w * h)
            for (uri in imageUris) {
                val bmp = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                if (bmp == null) continue
                val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
                scaled.getPixels(pixels, 0, w, 0, 0, w, h)
                scaled.recycle()

                val yArr = ByteArray(w * h)
                val uArr = ByteArray((w / 2) * (h / 2))
                val vArr = ByteArray((w / 2) * (h / 2))
                for (r in 0 until h) for (c in 0 until w) {
                    val p = pixels[r * w + c]
                    val R = (p shr 16) and 0xFF; val G = (p shr 8) and 0xFF; val B = p and 0xFF
                    yArr[r * w + c] = ((66 * R + 129 * G + 25 * B + 128) shr 8 + 16).coerceIn(0, 255).toByte()
                }
                for (r in 0 until h / 2) for (c in 0 until w / 2) {
                    val p = pixels[(r * 2) * w + (c * 2)]
                    val R = (p shr 16) and 0xFF; val G = (p shr 8) and 0xFF; val B = p and 0xFF
                    val u = ((-38 * R - 74 * G + 112 * B + 128) shr 8 + 128).coerceIn(0, 255)
                    val v = ((112 * R - 94 * G - 18 * B + 128) shr 8 + 128).coerceIn(0, 255)
                    uArr[r * (w / 2) + c] = u.toByte(); vArr[r * (w / 2) + c] = v.toByte()
                }

                repeat(durationPerImage * fps) {
                    val inIdx = enc!!.dequeueInputBuffer(10_000)
                    if (inIdx < 0) return@repeat
                    val img = enc!!.getInputImage(inIdx)
                    if (img == null) { enc!!.queueInputBuffer(inIdx, 0, 0, pts, 0); pts += frameDur
