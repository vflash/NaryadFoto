package ru.zavod.naryadfoto.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.navigation.NavController
import coil.compose.AsyncImage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.zavod.naryadfoto.AppGraph
import ru.zavod.naryadfoto.data.Naryad
import ru.zavod.naryadfoto.data.Photo
import ru.zavod.naryadfoto.data.PhotoKind
import ru.zavod.naryadfoto.data.Zanie
import ru.zavod.naryadfoto.ui.formatDateTime
import ru.zavod.naryadfoto.util.Export

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun NaryadViewScreen(graph: AppGraph, nav: NavController, naryadId: Long, autoEdit: Boolean = false) {
    val context = LocalContext.current
    var naryad by remember { mutableStateOf<Naryad?>(null) }
    var zanie by remember { mutableStateOf<Zanie?>(null) }
    LaunchedEffect(naryadId) {
        val n = graph.dao.getNaryad(naryadId)
        naryad = n
        if (n != null) zanie = graph.dao.getZanie(n.zanieId)
    }

    val photos by graph.dao.flowPhotos(naryadId).collectAsState(initial = emptyList())
    val sheets = photos.filter { it.kind == PhotoKind.SHEET }
    val results = photos.filter { it.kind == PhotoKind.RESULT }
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    // rememberSaveable: форма не должна открываться заново при возврате с экрана фото
    var editing by rememberSaveable(naryadId) { mutableStateOf(autoEdit) }

    val snackbarHostState = remember { SnackbarHostState() }
    var busy by remember { mutableStateOf(false) }
    var pendingPhoto by rememberSaveable { mutableStateOf<String?>(null) }
    // камера открыта для листа, а не для показания
    var pendingSheet by rememberSaveable { mutableStateOf(false) }
    // ближайший импорт (альбом/файл): лист или показание
    var importSheet by rememberSaveable { mutableStateOf(false) }
    // фото, описание которого правится (открывается по долгому нажатию)
    var labelEdit by remember { mutableStateOf<Photo?>(null) }

    fun saveCaptured(path: String) {
        busy = true
        val sheet = pendingSheet
        pendingSheet = false
        scope.launch {
            try {
                val f = File(path)
                val bytes = f.readBytes()
                f.delete()
                if (bytes.isEmpty()) throw IllegalStateException("empty")
                val lbl = if (sheet) null else "Показание ${results.size + 1}"
                graph.repo.savePhoto(
                    naryadId, if (sheet) PhotoKind.SHEET else PhotoKind.RESULT, lbl, bytes
                )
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
        if (ok && p != null) saveCaptured(p)
    }

    fun openCamera(sheet: Boolean) {
        if (busy) return
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        val f = File(dir, "cap_${UUID.randomUUID()}.jpg")
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
            pendingPhoto = f.absolutePath
            pendingSheet = sheet
            cameraLauncher.launch(uri)
        } catch (e: Exception) {
            scope.launch { snackbarHostState.showSnackbar("Камера телефона недоступна") }
        }
    }

    fun importUris(uris: List<Uri>, sheet: Boolean) {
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
                    val lbl = if (sheet) null else "Показание ${results.size + added + 1}"
                    graph.repo.savePhoto(
                        naryadId, if (sheet) PhotoKind.SHEET else PhotoKind.RESULT, lbl, bytes
                    )
                    added++
                } catch (e: Exception) {
                    failed++
                }
            }
            if (failed > 0) snackbarHostState.showSnackbar("Не удалось импортировать: $failed")
            busy = false
        }
    }

    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris ->
        val sheet = importSheet
        importSheet = false
        importUris(uris, sheet)
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val sheet = importSheet
        importSheet = false
        importUris(uris, sheet)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val num = naryad?.number.orEmpty().trim()
                    Text(if (num.isEmpty()) "Наряд" else "Наряд $num")
                },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    IconButton(onClick = { editing = true }, enabled = naryad != null) {
                        Icon(Icons.Filled.Edit, contentDescription = "Изменить наряд")
                    }
                    if (photos.isNotEmpty()) {
                        IconButton(onClick = {
                            val n = naryad ?: return@IconButton
                            if (exporting) return@IconButton
                            exporting = true
                            scope.launch {
                                try {
                                    val zip = withContext(Dispatchers.IO) {
                                        Export.buildZip(context, graph.repo, n, zanie, photos)
                                    }
                                    Export.shareZip(context, zip)
                                } catch (e: Exception) {
                                    // тихий отказ: файлы могли быть удалены
                                }
                                exporting = false
                            }
                        }) {
                            Icon(Icons.Filled.Share, contentDescription = "Отправить наряд архивом")
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        bottomBar = {
            // Закреплено внизу: «Добавить результат» — сразу камера,
            // слева только кнопки-иконки: альбом и файл
            Surface {
                Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                    if (busy) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            CircularProgressIndicator(modifier = Modifier.padding(4.dp))
                        }
                    }
                    AddRow(
                        enabled = !busy,
                        mainIcon = Icons.Filled.CameraAlt,
                        mainText = "Добавить результат",
                        onMain = { openCamera(sheet = false) },
                        onAlbum = {
                            importSheet = false
                            pickImages.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onFile = {
                            importSheet = false
                            pickFiles.launch(arrayOf("image/*"))
                        },
                    )
                }
            }
        },
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 150.dp),
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "header") {
                Card(onClick = { editing = true }, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        naryad?.name?.takeIf { it.isNotBlank() }
                            ?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                        naryad?.note?.takeIf { it.isNotBlank() }
                            ?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        zanie?.let {
                            Text(
                                "Задание: ${it.title}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        naryad?.let {
                            Text(
                                "Создан ${formatDateTime(it.createdAt)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item(span = { GridItemSpan(maxLineSpan) }, key = "sheetsTitle") {
                Text(
                    "Листы наряда (${sheets.size})",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            if (sheets.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "sheetsEmpty") {
                    Text(
                        "Листы ещё не сняты",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            itemsIndexed(sheets, key = { _, p -> p.id }) { _, photo ->
                Card(
                    Modifier.combinedClickable(
                        onClick = { nav.navigate("viewer/${photo.id}") },
                        // долгое нажатие — подписать лист
                        onLongClick = { labelEdit = photo },
                    )
                ) {
                    AsyncImage(
                        model = graph.repo.thumbOf(photo),
                        contentDescription = "Лист наряда",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().height(150.dp),
                    )
                }
            }

            // «Добавить лист» — не закреплена: сразу после плиток листов, перед результатами
            item(span = { GridItemSpan(maxLineSpan) }, key = "sheetsAdd") {
                AddRow(
                    enabled = !busy,
                    mainIcon = Icons.AutoMirrored.Filled.NoteAdd,
                    mainText = "Добавить лист",
                    onMain = { openCamera(sheet = true) },
                    onAlbum = {
                        importSheet = true
                        pickImages.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    onFile = {
                        importSheet = true
                        pickFiles.launch(arrayOf("image/*"))
                    },
                )
            }

            item(span = { GridItemSpan(maxLineSpan) }, key = "resultsTitle") {
                Text(
                    "Фото результата (${results.size})",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            if (results.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "resultsEmpty") {
                    Text(
                        "Результатов ещё нет — кнопки снизу",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 80.dp),
                    )
                }
            }

            itemsIndexed(results, key = { _, p -> p.id }) { _, photo ->
                Card(
                    Modifier.combinedClickable(
                        onClick = { nav.navigate("viewer/${photo.id}") },
                        // долгое нажатие — изменить описание показания
                        onLongClick = { labelEdit = photo },
                    )
                ) {
                    Column {
                        AsyncImage(
                            model = graph.repo.thumbOf(photo),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().height(110.dp),
                        )
                        Column(Modifier.padding(10.dp)) {
                            Text(photo.label ?: "", style = MaterialTheme.typography.labelLarge, maxLines = 2)
                            Text(
                                formatDateTime(photo.capturedAt),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }

    val n = naryad
    if (editing && n != null) {
        EditNaryadDialog(
            n = n,
            onDismiss = { editing = false },
            onSave = { updated ->
                scope.launch {
                    graph.dao.updateNaryad(updated)
                    naryad = updated
                    editing = false
                }
            },
        )
    }

    labelEdit?.let { p ->
        PhotoLabelDialog(
            title = if (p.kind == PhotoKind.RESULT) "Описание показания" else "Подпись листа",
            initial = p.label ?: "",
            onDismiss = { labelEdit = null },
            onSave = { text ->
                labelEdit = null
                scope.launch { graph.dao.updatePhoto(p.copy(label = text.ifBlank { p.label })) }
            },
        )
    }
}

/**
 * Строка добавления: слева две кнопки только с иконками (альбом, файл),
 * справа основная кнопка с иконкой и текстом.
 */
@Composable
private fun AddRow(
    enabled: Boolean,
    mainIcon: ImageVector,
    mainText: String,
    onMain: () -> Unit,
    onAlbum: () -> Unit,
    onFile: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        IconButton(onClick = onAlbum, enabled = enabled) {
            Icon(Icons.Filled.PhotoLibrary, contentDescription = "Из альбома")
        }
        IconButton(onClick = onFile, enabled = enabled) {
            Icon(Icons.Filled.FolderOpen, contentDescription = "Из файла")
        }
        Button(
            onClick = onMain,
            enabled = enabled,
            modifier = Modifier.weight(1f),
        ) {
            Icon(mainIcon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(mainText)
        }
    }
}

@Composable
private fun EditNaryadDialog(
    n: Naryad,
    onDismiss: () -> Unit,
    onSave: (Naryad) -> Unit,
) {
    var number by rememberSaveable { mutableStateOf(n.number) }
    var name by rememberSaveable { mutableStateOf(n.name ?: "") }
    var note by rememberSaveable { mutableStateOf(n.note ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Наряд ${n.number}") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = number,
                    onValueChange = { number = it },
                    label = { Text("Номер / шифр") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Объект / оборудование") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("Описание / примечание") },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        n.copy(
                            number = number.trim(),
                            name = name.trim().ifBlank { null },
                            note = note.trim().ifBlank { null },
                        )
                    )
                },
            ) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
