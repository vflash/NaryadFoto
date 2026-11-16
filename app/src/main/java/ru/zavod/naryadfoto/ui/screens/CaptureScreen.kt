package ru.zavod.naryadfoto.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.navigation.NavController
import kotlinx.coroutines.launch
import ru.zavod.naryadfoto.AppGraph
import ru.zavod.naryadfoto.data.Naryad
import ru.zavod.naryadfoto.data.PhotoKind
import java.io.File
import java.util.UUID

/**
 * Съёмка листов и результатов.
 * Камера вызывается через системное приложение камеры телефона —
 * это надёжнее встроенного предпросмотра (на части устройств он чёрный).
 */
@Composable
fun CaptureScreen(
    graph: AppGraph,
    nav: NavController,
    naryadId: Long,
    sheetMode: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var naryad by remember { mutableStateOf<Naryad?>(null) }
    LaunchedEffect(naryadId) { naryad = graph.dao.getNaryad(naryadId) }

    val photos by graph.dao.flowPhotos(naryadId).collectAsState(initial = emptyList())
    val sheetCount = photos.count { it.kind == PhotoKind.SHEET }
    val resultCount = photos.count { it.kind == PhotoKind.RESULT }

    var busy by remember { mutableStateOf(false) }
    var label by rememberSaveable { mutableStateOf("") }
    var pendingPhoto by rememberSaveable { mutableStateOf<String?>(null) }

    fun saveFile(path: String) {
        busy = true
        scope.launch {
            try {
                val f = File(path)
                val bytes = f.readBytes()
                f.delete()
                if (bytes.isEmpty()) throw IllegalStateException("empty")
                val lbl = if (sheetMode) {
                    null
                } else {
                    label.trim().ifBlank { "Показание ${resultCount + 1}" }
                }
                graph.repo.savePhoto(naryadId, if (sheetMode) PhotoKind.SHEET else PhotoKind.RESULT, lbl, bytes)
                if (!sheetMode) label = ""
            } catch (e: Exception) {
                runCatching { File(path).delete() }
                snackbarHostState.showSnackbar("Не удалось сохранить фотографию")
            }
            busy = false
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val p = pendingPhoto
        pendingPhoto = null
        if (ok && p != null) {
            saveFile(p)
        }
    }

    fun openCamera() {
        if (busy) return
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        val f = File(dir, "cap_${UUID.randomUUID()}.jpg")
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
            pendingPhoto = f.absolutePath
            cameraLauncher.launch(uri)
        } catch (e: Exception) {
            scope.launch { snackbarHostState.showSnackbar("Камера телефона недоступна") }
        }
    }

    // при входе «Фото результата» стандартная камера открывается сразу —
    // нажатие кнопки съёмки в ней сразу делает снимок
    var autoOpened by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!sheetMode && !autoOpened && pendingPhoto == null) {
            autoOpened = true
            openCamera()
        }
    }

    fun importUris(uris: List<Uri>) {
        if (busy || uris.isEmpty()) return
        busy = true
        scope.launch {
            var added = 0
            var failed = 0
            for (uri in uris) {
                try {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (bytes == null || bytes.isEmpty()) {
                        failed++
                        continue
                    }
                    val lbl = if (sheetMode) {
                        null
                    } else {
                        label.trim().ifBlank { "Показание ${resultCount + added + 1}" }
                    }
                    graph.repo.savePhoto(naryadId, if (sheetMode) PhotoKind.SHEET else PhotoKind.RESULT, lbl, bytes)
                    added++
                } catch (e: Exception) {
                    failed++
                }
            }
            if (added > 0 && !sheetMode) label = ""
            if (failed > 0) {
                snackbarHostState.showSnackbar("Не удалось импортировать: $failed")
            }
            busy = false
        }
    }

    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris ->
        importUris(uris)
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        importUris(uris)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // Верхняя панель
        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { nav.popBackStack() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад", tint = Color.White)
            }
            Text(
                "Наряд ${naryad?.number ?: ""} — ${if (sheetMode) "листы" else "результаты"}",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
            )
        }

        // Центральная подсказка
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                if (sheetMode) "Листьев снято: $sheetCount" else "Результатов снято: $resultCount",
                color = Color.White,
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                if (sheetMode) {
                    "Снимите страницу наряда камерой телефона\nили добавьте фото из галереи / файла"
                } else {
                    "Сфотографируйте показания приборов\nили добавьте готовые фото"
                },
                color = Color.White.copy(alpha = 0.8f),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }

        // Нижние элементы управления
        Column(
            Modifier.align(Alignment.BottomCenter).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SnackbarHost(hostState = snackbarHostState)

            if (!sheetMode) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                ) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it },
                        label = { Text("Точка / прибор (не обязательно)") },
                        singleLine = true,
                        modifier = Modifier.width(320.dp).padding(8.dp),
                    )
                }
            }

            Button(
                onClick = { openCamera() },
                enabled = !busy,
                shape = CircleShape,
                modifier = Modifier.size(84.dp),
                contentPadding = PaddingValues(0.dp),
            ) {
                Icon(
                    Icons.Filled.CameraAlt,
                    contentDescription = "Снять на камере",
                    modifier = Modifier.size(42.dp),
                )
            }
            Text(
                "Круглая кнопка — съёмка на камеру телефона",
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall,
            )

            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (sheetMode) Arrangement.SpaceBetween else Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                    ) { Text("Из галереи") }
                    if (sheetMode) {
                        TextButton(onClick = { nav.popBackStack() }) {
                            Text("Готово", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    TextButton(
                        onClick = { pickFiles.launch(arrayOf("image/*")) },
                    ) { Text("Из файла") }
                }
            }

            if (busy) {
                CircularProgressIndicator(color = Color.White, modifier = Modifier.height(24.dp))
            }
        }
    }
}
