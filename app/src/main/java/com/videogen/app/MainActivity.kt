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

data class MediaItem(val id: Long, val uri: Uri, val displayName: String, val mimeType: String)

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
                items.add(MediaItem(
                    id,
                    android.content.ContentUris.withAppendedId(collection, id),
                    cursor.getString(nameCol) ?: "",
                    cursor.getString(mimeCol) ?: ""
                ))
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
        return try {
            val w = 720
            val h = 1280
            val fps = 10
            val frameDurUs = 1_000_000L / fps

            val muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)

            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val caps = encoder.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            var colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            for (cf in caps.colorFormats) {
                if (cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar ||
                    cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar ||
                    cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) {
                    colorFormat = cf
                    break
                }
            }

            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var trackIndex = -1
            var muxerStarted = false
            var pts = 0L
            var framesProcessed = 0

            val pixels = IntArray(w * h)
            for (uri in imageUris) {
                val bmp = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                if (bmp == null) continue
                val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
                scaled.getPixels(pixels, 0, w, 0, 0, w, h)
                scaled.recycle()

                val ySize = w * h
                val uvSize = (w / 2) * (h / 2)
                val yuv = ByteArray(ySize + 2 * uvSize)

                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val pixel = pixels[y * w + x]
                        val r = (pixel shr 16) and 0xFF
                        val g = (pixel shr 8) and 0xFF
                        val b = pixel and 0xFF
                        val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                        yuv[y * w + x] = yy.coerceIn(16, 235).toByte()
                    }
                }
                for (y in 0 until h / 2) {
                    for (x in 0 until w / 2) {
                        val pixel = pixels[(y * 2) * w + (x * 2)]
                        val r = (pixel shr 16) and 0xFF
                        val g = (pixel shr 8) and 0xFF
                        val b = pixel and 0xFF
                        val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                        val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                        yuv[ySize + y * (w / 2) + x] = u.coerceIn(16, 240).toByte()
                        yuv[ySize + uvSize + y * (w / 2) + x] = v.coerceIn(16, 240).toByte()
                    }
                }

                repeat(durationPerImage * fps) {
                    val inIdx = encoder.dequeueInputBuffer(10_000)
                    if (inIdx < 0) return@repeat
                    val buf = encoder.getInputBuffer(inIdx)
                    if (buf != null) {
                        buf.clear()
                        val size = minOf(buf.remaining(), yuv.size)
                        buf.put(yuv, 0, size)
                        encoder.queueInputBuffer(inIdx, 0, size, pts, 0)
                    } else {
                        encoder.queueInputBuffer(inIdx, 0, 0, pts, 0)
                    }
                    pts += frameDurUs
                    framesProcessed++

                    while (true) {
                        val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 0)
                        if (outIdx >= 0) {
                            val outBuf = encoder.getOutputBuffer(outIdx)
                            if (outBuf != null && bufferInfo.size > 0) {
                                if (!muxerStarted) {
                                    trackIndex = muxer.addTrack(encoder.outputFormat)
                                    muxer.start()
                                    muxerStarted = true
                                }
                                muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                        } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            if (!muxerStarted) {
                                trackIndex = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        } else break
                    }
                }
            }

            val inIdx = encoder.dequeueInputBuffer(10_000)
            if (inIdx >= 0) encoder.queueInputBuffer(inIdx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)

            while (true) {
                val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outIdx >= 0) {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0 && muxerStarted) {
                        muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                } else break
            }

            encoder.stop()
            encoder.release()
            if (muxerStarted) muxer.stop()
            muxer.release()

            if (framesProcessed == 0) "Не удалось обработать ни одного фото" else null
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }
}

class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalPermissionsApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { AppContent(this) }
            }
        }
    }
}

@OptIn(ExperimentalPermissionsApi::class, ExperimentalMaterial3Api::class)
@Composable
fun AppContent(context: Context) {
    val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    val ps = rememberMultiplePermissionsState(permissions = permissions)
    var images by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var selectedItems by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var isGenerating by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!ps.allPermissionsGranted && !asked) {
            asked = true
            ps.launchMultiplePermissionRequest()
        }
    }
    LaunchedEffect(ps.allPermissionsGranted) {
        if (ps.allPermissionsGranted) images = GalleryHelper.getImages(context, 200)
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("VideoGen 🎬") }) },
        floatingActionButton = {
            if (selectedItems.isNotEmpty() && !isGenerating) {
                FloatingActionButton(onClick = {
                    val sel = images.filter { it.id in selectedItems }
                    if (sel.isEmpty()) return@FloatingActionButton
                    isGenerating = true
                    Thread {
                        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "VideoGen")
                        dir.mkdirs()
                        val out = File(dir, "video_${System.currentTimeMillis()}.mp4")
                        val err = VideoGenerator.createSlideshow(context, sel.map { it.uri }, 3, out.absolutePath)
                        Handler(Looper.getMainLooper()).post {
                            isGenerating = false
                            val msg = if (err == null) "✅ Готово! ${out.length() / 1024} КБ" else "❌ $err"
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        }
                    }.start()
                }) { Icon(Icons.Default.PlayArrow, "Создать") }
            }
        }
    ) { padding ->
        Column(Modifier.padding(padding)) {
            if (isGenerating) {
                LinearProgressIndicator(progress = { 0.5f }, modifier = Modifier.fillMaxWidth())
                Text("⏳ Генерация...", Modifier.padding(8.dp))
            }
            if (!ps.allPermissionsGranted) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text("📸 Нужен доступ к фото", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = { ps.launchMultiplePermissionRequest() }) { Text("Разрешить доступ") }
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = {
                        val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        i.data = Uri.fromParts("package", context.packageName, null)
                        context.startActivity(i)
                    }) { Text("Открыть настройки") }
                }
            } else if (images.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text("😕 Фото не найдены", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = { images = GalleryHelper.getImages(context, 200) }) { Text("Обновить") }
                }
            } else {
                Text("Выбрано: ${selectedItems.size}", Modifier.padding(8.dp))
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(4.dp)
                ) {
                    items(images) { item ->
                        Card(
                            modifier = Modifier.padding(4.dp),
                            onClick = {
                                selectedItems = if (item.id in selectedItems) selectedItems - item.id else selectedItems + item.id
                            },
                            colors = CardDefaults.cardColors(
                                containerColor = if (item.id in selectedItems) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surface
                            )
                        ) {
                            AsyncImage(
                                model = item.uri,
                                contentDescription = item.displayName,
                                modifier = Modifier.size(120.dp),
                                contentScale = ContentScale.Crop
                            )
                        }
                    }
                }
            }
        }
    }
}
