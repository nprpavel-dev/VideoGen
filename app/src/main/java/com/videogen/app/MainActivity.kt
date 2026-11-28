package com.videogen.app

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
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
) {
    val isVideo: Boolean get() = mimeType.startsWith("video/")
}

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
        val tempDir = File(context.cacheDir, "videogen_temp")
        if (tempDir.exists()) tempDir.deleteRecursively()
        tempDir.mkdirs()

        imageUris.forEachIndexed { index, uri ->
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    File(tempDir, "img${String.format("%03d", index + 1)}.jpg")
                        .outputStream().use { output -> input.copyTo(output) }
                }
            } catch (e: Exception) { e.printStackTrace() }
        }

        val inputPattern = File(tempDir, "img%03d.jpg").absolutePath
        val fps = String.format("%.4f", 1.0 / durationPerImage)

        val command = "-framerate $fps -i \"$inputPattern\" " +
            "-c:v libx264 -pix_fmt yuv420p " +
            "-vf \"scale=1080:1920:force_original_aspect_ratio=decrease," +
            "pad=1080:1920:(ow-iw)/2:(oh-ih)/2:black\" " +
            "-y \"$outputPath\""

        val session = com.arthenica.ffmpegkit.FFmpegKit.execute(command)
        tempDir.deleteRecursively()
        return com.arthenica.ffmpegkit.ReturnCode.isSuccess(session.returnCode)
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

@OptIn(ExperimentalPermissionsApi::class)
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
                                if (success) "✅ Видео сохранено!" else "❌ Ошибка",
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
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("⏳ Генерация...", modifier = Modifier.padding(8.dp))
            }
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
