package ru.zavod.naryadfoto.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import ru.zavod.naryadfoto.AiEngine
import ru.zavod.naryadfoto.AppGraph
import ru.zavod.naryadfoto.DownloadService

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiModelScreen(graph: AppGraph, onBack: () -> Unit) {
    val ai = graph.ai
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // этапы локальных операций: idle | copy | load (скачивание живёт в DownloadService)
    var stage by remember { mutableStateOf("idle") }
    var copyingMmproj by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(ai.isLoaded()) }
    var message by remember { mutableStateOf<String?>(null) }
    var logCopied by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val dl by DownloadService.state.collectAsState()

    val coreOk = ai.coreOk()

    // версия сборки: по ней видно, какой именно APK сейчас на телефоне
    val appVer = remember {
        try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            val vc = pi.versionCode
            "${pi.versionName} (сборка $vc)"
        } catch (_: Exception) {
            "?"
        }
    }

    // уведомления о скачивании на Android 13+ надо явно разрешить
    val askNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(dl.result) {
        when (dl.result) {
            "ok" -> message = when {
                dl.steps > 1 -> "Оба файла модели готовы — нажми «Загрузить модель в память»"
                dl.mmproj -> "mmproj скачан"
                else -> "Модель скачана — нажми «Загрузить модель в память»"
            }
            "fail" -> message = "Скачать не удалось — проверь ссылку, сеть и свободное место. " +
                "Уже скачанное сохранено: при повторном нажатии продолжится с того же места."
            "cancel" -> message = "Скачивание прервано — продолжится с того же места при повторном нажатии."
        }
    }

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
        message = null
        DownloadService.start(context, targets, asMmproj)
    }

    // одна кнопка на оба файла: уже скачанное сервис пропустит
    fun startDownloadPair() {
        message = null
        DownloadService.startPair(context, url.trim().ifEmpty { null })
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
            // главное действие — сразу бросается в глаза; неактивно, когда загрузка невозможна
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    enabled = coreOk && ai.modelReady() && !loaded && stage != "load",
                    onClick = {
                        scope.launch {
                            stage = "load"
                            val ok = ai.load()
                            stage = "idle"
                            loaded = ok
                            message = if (ok) {
                                "Модель в памяти — кнопка «Распознать» появилась при просмотре фото"
                            } else {
                                "Не удалось загрузить модель в память: " +
                                    (ai.initError ?: "не хватило ОЗУ или файлы повреждены")
                            }
                        }
                    },
                ) { Text(if (loaded) "Модель уже в памяти" else "Загрузить модель в память") }
                if (loaded) {
                    OutlinedButton(onClick = {
                        // выгрузка ждёт окончания распознавания — только вне главной нити
                        scope.launch {
                            ai.unload()
                            loaded = false
                        }
                    }) { Text("Выгрузить") }
                }
                if (stage == "load") CircularProgressIndicator(Modifier.size(24.dp))
            }

            // крупное и заметное состояние: что скачано, что в памяти
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        when {
                            !coreOk ->
                                if (!AiEngine.ABI_OK) "Телефон не подходит: нужен 64-битный Android (процессор arm64)"
                                else "ИИ-движок не встроен в эту сборку APK"
                            loaded -> "✓ Модель в памяти — кнопка «Распознать» (звёздочка) работает в просмотрщике фото"
                            ai.modelReady() -> "Модель скачана, но в память ещё не загружена — нажми кнопку выше"
                            ai.modelFileReady() || ai.mmprojFileReady() ->
                                "Файлы скачаны только наполовину — «Скачать модель и mmproj» докачает недостающее"
                            else -> "Модели на телефоне ещё нет — скачай её кнопками ниже"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = if (loaded) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Модель LFM3-VL: " +
                            if (ai.modelFileReady()) "✓ скачана (${ai.modelFile.length() / (1 shl 20)} МБ)"
                            else "— ещё не скачана",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        "Проекция mmproj (распознавание картинок): " +
                            if (ai.mmprojFileReady()) "✓ скачана (${ai.mmprojFile.length() / (1 shl 20)} МБ)"
                            else "— ещё не скачана",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        "ОЗУ телефона: ${ai.totalRamMb()} МБ — модели нужно около 2 ГБ свободной",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Версия приложения: $appVer — у каждой новой ссылки на APK номер сборки больше",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // журнал нужен и когда приложение «вылетает» без окна ошибки:
                    // с 15-й сборки он пишется на диск и переживает нативный вылет
                    OutlinedButton(onClick = {
                        clipboard.setText(AnnotatedString(ai.engineLog()))
                        logCopied = true
                    }) {
                        Text(if (logCopied) "Журнал скопирован ✓ — вставь в любое поле"
                            else "Скопировать журнал движка")
                    }
                    // вырезание журнала из буфера режется по длине вставки; файл —
                    // целиком и переживает вылет: «Загрузки» телефона
                    OutlinedButton(onClick = {
                        message = ai.saveEngineLogFile()
                    }) {
                        Text("Сохранить журнал движка в файл «Загрузки»")
                    }
                    // чат режет и файл-вложения с телефона; ящик на станке разработчика
                    // принимает журнал целиком (ссылка-токен; сеть — только для этой кнопки)
                    OutlinedButton(onClick = {
                        message = "отправляю журнал в ящик…"
                        scope.launch { message = ai.uploadEngineLog() }
                    }) {
                        Text("Отправить журнал движка в ящик разработчика")
                    }
                }
            }

            message?.let {
                Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
            }

            if (dl.running) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    "Скачивание ${if (dl.mmproj) "mmproj" else "модели"}" +
                        (if (dl.steps > 1) " (файл ${dl.step} из ${dl.steps})" else "") + ": " +
                        (if (dl.total > 0) "${dl.done * 100 / dl.total}% " else "") +
                        "(${dl.done / (1 shl 20)} из ${maxOf(dl.total, 0) / (1 shl 20)} МБ) — " +
                        "можно закрыть экран, прогресс будет в уведомлении",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = { DownloadService.cancel(context) }) { Text("Отменить скачивание") }
            } else {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Своя ссылка на .gguf (необязательно)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    enabled = coreOk,
                    onClick = { startDownloadPair() },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Скачать модель и mmproj") }
                // точечная подпитка, если нужен только один файл
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = coreOk,
                        onClick = { startDownload(false) },
                    ) { Text("Только модель") }
                    OutlinedButton(
                        enabled = coreOk,
                        onClick = { startDownload(true) },
                    ) { Text("Только mmproj") }
                }
            }

            Button(
                enabled = coreOk,
                onClick = { pickModel.launch("*/*") },
            ) { Text(if (stage == "copy" && !copyingMmproj) "Копируем модель…" else "Выбрать модель LFM3-VL (.gguf)") }

            Button(
                enabled = coreOk,
                onClick = { pickMmproj.launch("*/*") },
            ) { Text(if (stage == "copy" && copyingMmproj) "Копируем mmproj…" else "Выбрать проекцию mmproj (.gguf)") }

            if (stage == "copy") {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(progress, style = MaterialTheme.typography.bodySmall)
            }

            Card(Modifier.fillMaxWidth()) {
                Text(
                    "Как получить модель (сеть нужна только на время скачивания, " +
                        "распознавание работает оффлайн):\n" +
                        "1. Нажать «Скачать модель и mmproj» — приложение само возьмёт оба файла " +
                        "с Hugging Face, а если он недоступен — с зеркала hf-mirror.com; уже скачанное " +
                        "пропускается. Скачивание переживает закрытие приложения и перезагрузку " +
                        "телефона: после обрыва продолжится с того же места.\n" +
                        "2. Или вписать свою ссылку на .gguf в поле выше (например, другая квантизация " +
                        "или другая модель).\n" +
                        "3. Или скачать файлы на компьютере, переписать на телефон и выбрать кнопками " +
                        "«Выбрать модель» / «Выбрать mmproj».\n" +
                        "Нужны два файла: LFM3-VL-2B-QAD-Q4_0.gguf (~1.0 ГБ) и mmproj-LFM3-VL-2B-Q8_0.gguf " +
                        "(~203 МБ). Затем «Загрузить модель в память» — и при просмотре любого фото " +
                        "появится кнопка «Распознать» (звёздочка).",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }
    }
}
