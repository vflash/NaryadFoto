package ru.zavod.naryadfoto.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import ru.zavod.naryadfoto.AiEngine
import ru.zavod.naryadfoto.AppGraph

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiModelScreen(graph: AppGraph, onBack: () -> Unit) {
    val ai = graph.ai
    val scope = rememberCoroutineScope()
    var stage by remember { mutableStateOf("idle") } // idle | copy | load
    var copyingMmproj by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var dlJob: Job? by remember { mutableStateOf(null) }
    var loaded by remember { mutableStateOf(ai.isLoaded()) }
    var message by remember { mutableStateOf<String?>(null) }

    val coreOk = ai.coreOk()

    fun startImport(uri: Uri?, asMmproj: Boolean) {
        if (uri == null) return
        scope.launch {
            stage = "copy"
            copyingMmproj = asMmproj
            val ok = ai.import(uri, asMmproj) { done, total ->
                progress = if (total > 0) {
                    "Копирование: ${done * 100 / total}% (${done / (1 shl 20)} из ${total / (1 shl 20)} МБ)"
                } else {
                    "Копирование: ${done / (1 shl 20)} МБ"
                }
            }
            stage = "idle"
            progress = ""
            message = if (ok) {
                if (asMmproj) "Файл проекции (mmproj) записан" else "Файл модели записан"
            } else {
                "Не удалось скопировать файл — возможно, не хватило свободного места"
            }
        }
    }

    fun startDownload(asMmproj: Boolean) {
        val custom = url.trim()
        val targets = when {
            custom.isNotEmpty() -> listOf(custom)
            asMmproj -> listOf(AiEngine.MMPROJ_URL, AiEngine.MMPROJ_URL_MIRROR)
            else -> listOf(AiEngine.MODEL_URL, AiEngine.MODEL_URL_MIRROR)
        }
        dlJob = scope.launch {
            try {
                copyingMmproj = asMmproj
                stage = "download"
                var ok = false
                for (u in targets) {
                    ok = ai.download(u, asMmproj) { d, t ->
                        progress = if (t > 0) {
                            "Скачивание: ${d * 100 / t}% (${d / (1 shl 20)} из ${t / (1 shl 20)} МБ)"
                        } else {
                            "Скачивание: ${d / (1 shl 20)} МБ"
                        }
                    }
                    if (ok) break
                }
                message = if (ok) {
                    if (asMmproj) "mmproj скачан" else "Модель скачана"
                } else {
                    "Скачать не удалось — проверь ссылку, сеть или свободное место"
                }
            } catch (e: CancellationException) {
                message = "Скачивание отменено"
            } finally {
                stage = "idle"
                progress = ""
            }
        }
    }

    val pickModel = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) {
        startImport(it, false)
    }
    val pickMmproj = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) {
        startImport(it, true)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ИИ-модель") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        when {
                            coreOk -> "ИИ-движок встроен и готов к работе"
                            !AiEngine.ABI_OK -> "Телефон не подходит: нужен 64-битный Android (процессор arm64)"
                            else -> "ИИ-движок не встроен в эту сборку APK"
                        },
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        "ОЗУ телефона: ${ai.totalRamMb()} МБ — модели нужно около 2 ГБ свободной памяти",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Модель LFM3-VL: " +
                            if (ai.modelFileReady()) "загружена, ${ai.modelFile.length() / (1 shl 20)} МБ" else "не выбрана",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Проекция mmproj (распознавание картинок): " +
                            if (ai.mmprojFileReady()) "загружена, ${ai.mmprojFile.length() / (1 shl 20)} МБ" else "не выбрана",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Своя ссылка на .gguf (необязательно)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = stage == "idle" && coreOk,
                    onClick = { startDownload(false) },
                ) { Text(if (stage == "download" && !copyingMmproj) "Скачиваем…" else "Скачать модель") }
                Button(
                    enabled = stage == "idle" && coreOk,
                    onClick = { startDownload(true) },
                ) { Text(if (stage == "download" && copyingMmproj) "Скачиваем…" else "Скачать mmproj") }
            }

            Button(
                enabled = stage == "idle" && coreOk,
                onClick = { pickModel.launch("*/*") },
            ) { Text(if (stage == "copy" && !copyingMmproj) "Копируем модель…" else "Выбрать модель LFM3-VL (.gguf)") }

            Button(
                enabled = stage == "idle" && coreOk,
                onClick = { pickMmproj.launch("*/*") },
            ) { Text(if (stage == "copy" && copyingMmproj) "Копируем mmproj…" else "Выбрать проекцию mmproj (.gguf)") }

            if (stage == "copy" || stage == "download") {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(progress, style = MaterialTheme.typography.bodySmall)
            }
            if (stage == "download") {
                OutlinedButton(onClick = { dlJob?.cancel() }) { Text("Отменить скачивание") }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    enabled = stage == "idle" && coreOk && ai.modelReady() && !loaded,
                    onClick = {
                        scope.launch {
                            stage = "load"
                            val ok = ai.load()
                            stage = "idle"
                            loaded = ok
                            message = if (ok) {
                                "Модель в памяти — кнопка «Распознать» появилась при просмотре фото"
                            } else {
                                "Не удалось загрузить модель в память — не хватило ОЗУ или файлы повреждены"
                            }
                        }
                    },
                ) { Text(if (loaded) "Модель уже в памяти" else "Загрузить модель в память") }
                if (loaded) {
                    OutlinedButton(onClick = {
                        ai.unload()
                        loaded = false
                    }) { Text("Выгрузить") }
                }
                if (stage == "load") CircularProgressIndicator()
            }

            message?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }

            Card(Modifier.fillMaxWidth()) {
                Text(
                    "Как получить модель (сеть нужна только на время скачивания, " +
                        "распознавание работает оффлайн):\n" +
                        "1. Просто нажать «Скачать модель» и «Скачать mmproj» — приложение само " +
                        "возьмёт файлы с Hugging Face, а если он недоступен — с зеркала hf-mirror.com.\n" +
                        "2. Или вписать свою ссылку на .gguf в поле выше (например, другая квантизация " +
                        "или другая модель).\n" +
                        "3. Или скачать файлы на компьютере, переписать на телефон и выбрать кнопками " +
                        "«Выбрать модель» / «Выбрать mmproj».\n" +
                        "Нужны два файла: LFM3-VL-2B-Q4_K_M.gguf (~1.1 ГБ) и mmproj-LFM3-VL-2B-Q8_0.gguf " +
                        "(~203 МБ). Затем «Загрузить модель в память» — и при просмотре любого фото " +
                        "появится кнопка «Распознать» (звёздочка).",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }
    }
}
