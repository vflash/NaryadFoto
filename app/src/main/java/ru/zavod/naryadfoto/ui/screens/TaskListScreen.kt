package ru.zavod.naryadfoto.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import ru.zavod.naryadfoto.AppGraph
import ru.zavod.naryadfoto.data.ZanieListItem
import ru.zavod.naryadfoto.ui.formatDateTime
import ru.zavod.naryadfoto.util.Import

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskListScreen(
    graph: AppGraph,
    onCreate: () -> Unit,
    onOpen: (Long) -> Unit,
) {
    val context = LocalContext.current
    val items by graph.dao.flowZanieList().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var toDelete by remember { mutableStateOf<ZanieListItem?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    var importing by remember { mutableStateOf(false) }

    // Приём задания: пользователь выбирает .zip формата naryadfoto-zanie v1
    // (например, скачанный с другого телефона) — создаётся новое задание (SPEC §5.9)
    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        importing = true
        scope.launch {
            var accepted = 0
            var skippedPhotos = 0
            var lastId: Long? = null
            val problems = mutableListOf<String>()
            for (uri in uris) {
                try {
                    val res = Import.importZanieZip(context, graph.dao, graph.repo, uri)
                    accepted++
                    skippedPhotos += res.skippedPhotos
                    lastId = res.zanieId
                } catch (e: Exception) {
                    problems += e.message ?: "архив повреждён"
                }
            }
            importing = false
            if (accepted > 0 && skippedPhotos == 0 && problems.isEmpty()) {
                // чистый приём: переход на новое задание — он и есть подтверждение
                onOpen(lastId!!)
                return@launch
            }
            val msg = buildString {
                if (accepted > 0) {
                    append("Принято заданий: $accepted")
                    if (skippedPhotos > 0) append(" • пропущено фото: $skippedPhotos")
                }
                if (problems.isNotEmpty()) {
                    if (isNotEmpty()) append(" • ")
                    append("ошибки: ${problems.joinToString("; ")}")
                }
                if (isEmpty()) append("Ни одно задание не принято")
            }
            // с замечаниями: сначала сообщение (хост жив, пока не ушли с экрана),
            // затем переход на принятое задание
            snackbarHostState.showSnackbar(msg)
            lastId?.let { onOpen(it) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Задания") },
                actions = {
                    IconButton(
                        onClick = {
                            pickZip.launch(
                                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")
                            )
                        },
                        enabled = !importing,
                    ) {
                        Icon(Icons.Filled.FileDownload, contentDescription = "Принять задание из архива")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onCreate,
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Новое задание") },
            )
        },
    ) { padding ->
        if (items.isEmpty()) {
            Column(
                Modifier.padding(padding).fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "Заданий ещё нет.\nНажмите «Новое задание», затем добавьте наряды,\nотсканируйте листы нарядов и сфотографируйте результаты",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items, key = { it.zanie.id }) { item ->
                    Card(onClick = { onOpen(item.zanie.id) }, modifier = Modifier.fillMaxSize()) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(item.zanie.title, style = MaterialTheme.typography.titleMedium)
                                if (!item.zanie.description.isNullOrBlank()) {
                                    Text(item.zanie.description!!, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                                }
                                Text(
                                    "${formatDateTime(item.zanie.createdAt)} • Нарядов: ${item.naryadCount}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { toDelete = item }) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = "Удалить задание",
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Удалить задание?") },
            text = { Text("Будут удалены задание, все его наряды и все фотографии (листы и результаты). Без возможности восстановления.") },
            confirmButton = {
                TextButton(onClick = {
                    val z = toDelete!!.zanie
                    toDelete = null
                    scope.launch { graph.repo.deleteZanie(z) }
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Отмена") } },
        )
    }
}
