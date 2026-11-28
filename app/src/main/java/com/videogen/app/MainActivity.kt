package com.videogen.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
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
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val mimeType: String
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
        context.contentResolver.query(collection, projection, null, null, sortOrder)
            ?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media.MIME_TYPE)
                var count = 0
                while (cursor.moveToNext() && count < limit) {
                    val id = cursor.getLong(idCol)
                    items.add(MediaItem(
                        id = id,
                        uri = android.content.ContentUris.withAppendedId(collection, id),
                        displayName = cursor.getString(nameCol) ?: "",
                        mimeType = cursor.getString(mimeCol) ?: ""
                    ))
                    count++
                }
            }
        return items
    }
}

object VideoGenerator {
    fun createSlideshow(
        context: Context,
        imageUris: List<Uri>,
        durationPerImage: Int = 3,
        outputPath: String
    ): Boolean {
        return try {
            val width = 1080
            val height = 1920
            val fps = 30

            val muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 4000000)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var trackIndex = -1
            var presentationTimeUs = 0L
            val frameDurationUs = 1000000L / fps

            for (imageUri in imageUris) {
                val bitmap = BitmapFactory.decodeStream(
                    context.contentResolver.openInputStream(imageUri)
                ) ?: continue

                val scaledBitmap = Bitmap.createScaledBitmap(bitmap, width, height, true)

                for (frame in 0 until durationPerImage * fps) {
                    val canvas = surface.lockCanvas(null)
                    canvas?.drawColor(Color.BLACK)
                    canvas?.drawBitmap(scaledBitmap, 0f, 0f, null)
                    surface.unlockCanvasAndPost(canvas)

                    val inputBufferIndex = encoder.dequeueInputBuffer(10000)
                    if (inputBufferIndex >= 0) {
                        encoder.queueInputBuffer(inputBufferIndex, 0, 0, presentationTimeUs, 0)
                    }

                    var outputBufferIndex = encoder.dequeueOutputBuffer(bufferInfo, 10000)
                    while (outputBufferIndex >= 0) {
                        val outputBuffer = encoder.getOutputBuffer(outputBufferIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            if (trackIndex == -1) {
                                trackIndex = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                            }
                            bufferInfo.presentationTimeUs = presentationTimeUs
                            muxer.writeSampleData(trackIndex, outputBuffer, bufferInfo)
                        }
                        encoder.releaseOutputBuffer(outputBufferIndex, false)
                        outputBufferIndex = encoder.dequeueOutputBuffer(bufferInfo, 10000)
                    }

                    presentationTimeUs += frameDurationUs
                }

                scaledBitmap.recycle()
            }

            val inputBufferIndex = encoder.dequeueInputBuffer(10000)
            if (inputBufferIndex >= 0) {
                encoder.queueInputBuffer(inputBufferIndex, 0, 0, presentationTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }

            var outputBufferIndex = encoder.dequeueOutputBuffer(bufferInfo, 10000)
            while (outputBufferIndex >= 0) {
                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                encoder.releaseOutputBuffer(outputBufferIndex, false)
                outputBufferIndex = encoder.dequeueOutputBuffer(bufferInfo, 10000)
            }

            encoder.stop()
            encoder.release()
            surface.release()
            muxer.stop()
            muxer.release()

            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}

class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalPermissionsApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppContent(context = this)
                }
            }
        }
    }
}

@OptIn(ExperimentalPermissionsApi::class, ExperimentalMaterial3Api::class)
@Composable
fun AppContent(context: Context) {
    val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    } else {
        listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    val permissionsState = rememberMultiplePermissionsState(permissions = permissions)
    var images by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var selectedItems by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var isGenerating by remember { mutableStateOf(false) }
    var permissionAsked by remember { mutableStateOf(false) }

    // Автозапрос разрешений при старте
    LaunchedEffect(Unit) {
        if (!permissionsState.allPermissionsGranted && !permissionAsked) {
            permissionAsked = true
            permissionsState.launchMultiplePermissionRequest()
        }
    }

    // Загрузка фото когда разрешение получено
    LaunchedEffect(permissionsState.allPermissionsGranted) {
        if (permissionsState.allPermissionsGranted) {
            images = GalleryHelper.getImages(context, limit = 200)
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("VideoGen 🎬") }) },
        floatingActionButton = {
            if (selectedItems.isNotEmpty() && !isGenerating) {
                FloatingActionButton(onClick = {
                    val selected = images.filter { it.id in selectedItems }
                    if (selected.isEmpty()) return@FloatingActionButton
                    isGenerating = true
                    Thread {
                        val outputDir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                            "VideoGen"
                        )
                        outputDir.mkdirs()
                        val outputFile = File(outputDir, "video_${System.currentTimeMillis()}.mp4")
                        val success = VideoGenerator.createSlideshow(
                            context, selected.map { it.uri }, 3, outputFile.absolutePath
                        )
                        Handler(Looper.getMainLooper()).post {
                            isGenerating = false
                            Toast.makeText(context,
                                if (success) "✅ Видео сохранено в Movies/VideoGen" else "❌ Ошибка генерации",
                                Toast.LENGTH_LONG).show()
                        }
                    }.start()
                }) {
                    Icon(Icons.Default.PlayArrow, "Создать")
                }
            }
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding)) {
            if (isGenerating) {
                LinearProgressIndicator(progress = { 0.5f }, modifier = Modifier.fillMaxWidth())
                Text("⏳ Генерация...", modifier = Modifier.padding(8.dp))
            }

            if (!permissionsState.allPermissionsGranted) {
                // Экран запроса разрешения
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        "📸 Нужен доступ к фото",
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Приложение должно читать твои фотографии, чтобы создавать из них видео.",
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = {
                        permissionsState.launchMultiplePermissionRequest()
                    }) {
                        Text("Разрешить доступ")
                    }
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        intent.data = Uri.fromParts("package", context.packageName, null)
                        context.startActivity(intent)
                    }) {
                        Text("Открыть настройки приложения")
                    }
                }
            } else if (images.isEmpty()) {
                // Разрешение есть, но фото нет
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        "😕 Фотографии не найдены",
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "В галерее пусто или нет изображений. Загрузи фото на телефон и перезапусти приложение.",
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = {
                        images = GalleryHelper.getImages(context, limit = 200)
                    }) {
                        Text("Обновить")
                    }
                }
            } else {
                // Основной экран с сеткой
                Text("Выбрано: ${selectedItems.size}", modifier = Modifier.padding(8.dp))
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(4.dp)
                ) {
                    items(images) { item ->
                        Card(
                            modifier = Modifier.padding(4.dp),
                            onClick = {
                                selectedItems = if (item.id in selectedItems)
                                    selectedItems - item.id else selectedItems + item.id
                            },
                            colors = CardDefaults.cardColors(
                                containerColor = if (item.id in selectedItems)
                                    MaterialTheme.colorScheme.primaryContainer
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
