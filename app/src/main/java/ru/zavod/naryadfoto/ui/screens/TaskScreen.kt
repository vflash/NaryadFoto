package ru.zavod.naryadfoto.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.navigation.NavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.zavod.naryadfoto.AppGraph
import ru.zavod.naryadfoto.BuildConfig
import ru.zavod.naryadfoto.data.Naryad
import ru.zavod.naryadfoto.data.NaryadListItem
import ru.zavod.naryadfoto.data.Zanie
import ru.zavod.naryadfoto.ui.formatDateTime
import ru.zavod.naryadfoto.util.Export

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskScreen(graph: AppGraph, nav: NavController, zanieId: Long) {
    val context = LocalContext.current
    var zanie by remember { mutableStateOf<Zanie?>(null) }
    LaunchedEffect(zanieId) { zanie = graph.dao.getZanie(zanieId) }

    val orders by graph.dao.flowNaryadList(zanieId).collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var toDelete by remember { mutableStateOf<NaryadListItem?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    var exporting by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(zanie?.title ?: "Задание") },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    // Архив формата naryadfoto-zanie v1 — восстанавливается другим
                    // устройством через «Принять задание» (SPEC §5.9)
                    if (orders.isNotEmpty() && zanie != null) {
                        IconButton(onClick = {
                            val z = zanie ?: return@IconButton
                            if (exporting) return@IconButton
                            exporting = true
                            scope.launch {
                                try {
                                    val naryads = orders.map { it.naryad }
                                    val photosByNaryad = withContext(Dispatchers.IO) {
                                        naryads.associate { it.id to graph.dao.getPhotos(it.id) }
                                    }
                                    val zip = withContext(Dispatchers.IO) {
                                        Export.buildTaskZip(
                                            context, graph.repo, z, naryads, photosByNaryad,
                                            "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                                        )
                                    }
                                    Export.shareZip(context, zip, "Отправить задание")
                                } catch (e: Exception) {
                                    snackbarHostState.showSnackbar("Не удалось собрать архив задания")
                                }
                                exporting = false
                            }
                        }) {
                            Icon(Icons.Filled.Share, contentDescription = "Отправить задание архивом")
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    scope.launch {
                        val id = graph.dao.insertNaryad(
                            Naryad(zanieId = zanieId, number = (orders.size + 1).toString())
                        )
                        nav.navigate("orderStart/$id")
                    }
                },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Новый наряд") },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "info") {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        zanie?.description?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        zanie?.let {
                            Text(
                                "Создано ${formatDateTime(it.createdAt)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (orders.isEmpty()) {
                item(key = "empty") {
                    Text(
                        "Нарядов ещё нет — нажмите «Новый наряд»",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
            }

            items(orders, key = { it.naryad.id }) { item ->
                Card(onClick = { nav.navigate("order/${item.naryad.id}") }, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Наряд ${item.naryad.number}", style = MaterialTheme.typography.titleMedium)
                            if (!item.naryad.name.isNullOrBlank()) {
                                Text(item.naryad.name!!, style = MaterialTheme.typography.bodyMedium)
                            }
                            Spacer(Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Filled.Check,
                                    contentDescription = null,
                                    modifier = Modifier.height(16.dp),
                                    tint = if (item.sheetCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                )
                                Text(
                                    " Листья: ${item.sheetCount}   •   Результатов: ${item.resultCount}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        IconButton(onClick = { toDelete = item }) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = "Удалить наряд",
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }

    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Удалить наряд?") },
            text = { Text("Будут удалены наряд и все его фото (листы и результаты). Без возможности восстановления.") },
            confirmButton = {
                TextButton(onClick = {
                    val n = toDelete!!.naryad
                    toDelete = null
                    scope.launch { graph.repo.deleteNaryad(n) }
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Отмена") } },
        )
    }
}
