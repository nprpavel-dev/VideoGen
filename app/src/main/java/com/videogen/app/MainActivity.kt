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
    private const val W = 720
    private const val H = 1280
    private const val FPS = 10
    private const val HOLD_FRAMES = 30
    private const val TRANS_FRAMES = 15

    fun createSlideshow(
        context: Context, imageUris: List<Uri>, outputPath: String
    ): String? {
        return try {
            val frameDurUs = 1_000_000L / FPS

            val muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var trackIndex = -1
            var muxerStarted = false
            var pts = 0L
            var framesProcessed = 0

            val pixList = ArrayList<IntArray>()
            for (uri in imageUris) {
                val bmp = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                if (bmp == null) continue
                val scaled = Bitmap.createScaledBitmap(bmp, W, H, true)
                val arr = IntArray(W * H)
                scaled.getPixels(arr, 0, W, 0, 0, W, H)
                scaled.recycle()
                pixList.add(arr)
            }
            if (pixList.isEmpty()) return "Нет доступных фото"

            val n = pixList.size

            for (i in 0 until n) {
                val cur = pixList[i]
                val isLast = (i == n - 1)
                val staticFrames = if (isLast) HOLD_FRAMES else (HOLD_FRAMES - TRANS_FRAMES)

                // Статичные кадры текущего фото
                for (s in 0 until staticFrames) {
                    val inIdx = encoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val image = encoder.getInputImage(inIdx)
                        if (image != null) {
                            writeYUV(image, cur)
                            val size = image.planes[0].rowStride * H + image.planes[1].rowStride * (H / 2) + image.planes[2].rowStride * (H / 2)
                            encoder.queueInputBuffer(inIdx, 0, size, pts, 0)
                        } else {
                            encoder.queueInputBuffer(inIdx, 0, 0, pts, 0)
                        }
                        pts += frameDurUs
                        framesProcessed++
                    }

                    // Drain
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

                // Переход (crossfade) к следующему фото
                if (!isLast) {
                    val next = pixList[i + 1]
                    val mixed = IntArray(W * H)
                    for (t in 1..TRANS_FRAMES) {
                        val a = t.toFloat() / TRANS_FRAMES.toFloat()
                        val ia = (a * 256).toInt()
                        val iia = 256 - ia
                        for (px in 0 until W * H) {
                            val pa = cur[px]; val pb = next[px]
                            val r = (((pa shr 16) and 0xFF) * iia + ((pb shr 16) and 0xFF) * ia) shr 8
                            val g = (((pa shr 8) and 0xFF) * iia + ((pb shr 8) and 0xFF) * ia) shr 8
                            val b = ((pa and 0xFF) * iia + (pb and 0xFF) * ia) shr 8
                            mixed[px] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }

                        val inIdx = encoder.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val image = encoder.getInputImage(inIdx)
                            if (image != null) {
                                writeYUV(image, mixed)
                                val size = image.planes[0].rowStride * H + image.planes[1].rowStride * (H / 2) + image.planes[2].rowStride * (H / 2)
                                encoder.queueInputBuffer(inIdx, 0, size, pts, 0)
                            } else {
                                encoder.queueInputBuffer(inIdx, 0, 0, pts, 0)
                            }
                            pts += frameDurUs
                            framesProcessed++
                        }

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
            }

            // EOS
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

            if (framesProcessed == 0) "Не удалось обработать ни одного кадра" else null
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    private fun writeYUV(image: MediaCodec.Image, pixels: IntArray) {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        yBuf.clear(); uBuf.clear(); vBuf.clear()
        val yRow = yPlane.rowStride; val yPix = yPlane.pixelStride
        val uRow = uPlane.rowStride; val uPix = uPlane.pixelStride
        val vRow = vPlane.rowStride; val vPix = vPlane.pixelStride
        for (r in 0 until H) {
            for (c in 0 until W) {
                val p = pixels[r * W + c]
                val R = (p shr 16) and 0xFF
                val G = (p shr 8) and 0xFF
                val B = p and 0xFF
                val y = ((66 * R + 129 * G + 25 * B + 128) shr 8) + 16
                yBuf.put(r * yRow + c * yPix, y.coerceIn(16, 235).toByte())
            }
        }
        for (r in 0 until H / 2) {
            for (c in 0 until W / 2) {
                val p = pixels[(r * 2) * W + (c * 2)]
                val R = (p shr 16) and 0xFF
                val G = (p shr 8) and 0xFF
                val B = p and 0xFF
                val u = ((-38 * R - 74 * G + 112 * B + 128) shr 8) + 128
                val v = ((112 * R - 94 * G - 18 * B + 128) shr 8) + 128
                uBuf.put(r * uRow + c * uPix, u.coerceIn(16, 240).toByte())
                vBuf.put(r * vRow + c * vPix, v.coerceIn(16, 240).toByte())
            }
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
                        val err = VideoGenerator.createSlideshow(context, sel.map { it.uri }, out.absolutePath)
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
                Text("⏳ Генерация с переходами...", Modifier.padding(8.dp))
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
