package ru.zavod.naryadfoto.ui.screens

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.zavod.naryadfoto.AiEngine
import ru.zavod.naryadfoto.AppGraph
import ru.zavod.naryadfoto.data.AiPrompt
import ru.zavod.naryadfoto.data.Photo
import ru.zavod.naryadfoto.data.PhotoKind
import ru.zavod.naryadfoto.ui.formatDateTime

@Composable
fun ViewerScreen(graph: AppGraph, nav: NavController, photoId: Long) {
    var startIdx by remember { mutableStateOf<Int?>(null) }
    var naryadLoaded by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var editPhoto by remember { mutableStateOf<Photo?>(null) }
    // этапы ИИ: idle | load | run | result | msg
    var aiStage by remember { mutableStateOf("idle") }
    var aiText by remember { mutableStateOf("") }
    var aiMsg by remember { mutableStateOf<String?>(null) }
    var aiPhoto by remember { mutableStateOf<Photo?>(null) }
    var aiCancelling by remember { mutableStateOf(false) }
    // фото, для которого открыт диалог запроса к ИИ (поле, готовые, история)
    var aiPromptPhoto by remember { mutableStateOf<Photo?>(null) }
    val aiProg by graph.ai.progress.collectAsState()
    // честный секундомер этапа: по нему видно, «замерло» или просто медленно
    var aiSeconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(aiStage) {
        if (aiStage == "run") {
            aiSeconds = 0
            while (true) { delay(1000); aiSeconds++ }
        }
    }
    val scope = rememberCoroutineScope()

    val photos by produceState(initialValue = emptyList<Photo>(), photoId) {
        val anchor = graph.dao.getPhoto(photoId)
        if (anchor == null) {
            nav.popBackStack()
            return@produceState
        }
        naryadLoaded = true
        graph.dao.flowPhotos(anchor.naryadId).collect { list ->
            if (startIdx == null && list.isNotEmpty()) {
                startIdx = list.indexOfFirst { it.id == photoId }.coerceAtLeast(0)
            }
            value = list
        }
    }

    LaunchedEffect(photos, naryadLoaded) {
        if (naryadLoaded && photos.isEmpty()) nav.popBackStack()
    }

    val anchor = startIdx
    if (anchor == null || photos.isEmpty()) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Color.White)
        }
        return
    }

    val pagerState = rememberPagerState(initialPage = anchor) { photos.size }
    // страница с включённым зумом — по ней листание рулона отключено
    var zoomedPage by remember { mutableIntStateOf(-1) }

    // запуск распознавания с запросом и режимом, выбранными в диалоге
    // (пустой запрос — дефолт по виду фото; full — «подробно»: полный снимок,
    // большой потолок ответа и промпт на полный текст)
    fun startRecognize(p: Photo, promptChosen: String, full: Boolean) {
        val isResult = p.kind == PhotoKind.RESULT
        // «полоски» (сборки 35–36) убраны совсем (сборка 44, по решению пользователя):
        // на CPU-скорости прогон полосками 6–11 мин — «с такой производительностью
        // это не юзабельно», а Vulkan-путь, который должен был их ускорить, умер на
        // этом телефоне (сборки 39–43). Механизм нарезки остаётся в движке записанным
        // (crop_strip, multi-part, STRIP_* константы) — выключен правилом ниже:
        // любой снимок читается одним кадром, «подробно» = полный кадр с потолком
        // 1024 визуальных токена
        val useStrips = false
        val defaultPrompt = when {
            full && isResult -> AiEngine.PROMPT_RESULT_FULL
            full -> AiEngine.PROMPT_SHEET_FULL
            isResult -> AiEngine.PROMPT_RESULT
            else -> AiEngine.PROMPT_SHEET
        }
        val basePrompt = promptChosen.trim().ifBlank { defaultPrompt }
        // в режиме полос модель должна знать, что перед ней куски одного листа,
        // иначе транскрибирует каждую полосу отдельно
        val prompt = if (useStrips) AiEngine.STRIP_PREAMBLE + basePrompt else basePrompt
        scope.launch {
            // засчитаем запрос: свой текст уходит в историю, уже учтённый — счётчик
            val known = graph.dao.findPrompt(p.kind, prompt)
            if (known != null) {
                graph.dao.updatePrompt(
                    known.copy(useCount = known.useCount + 1, lastUsedAt = System.currentTimeMillis()),
                )
            } else if (prompt != defaultPrompt) {
                graph.dao.insertPrompt(AiPrompt(kind = p.kind, text = prompt))
            }
            aiCancelling = false
            aiStage = "load"
            if (!graph.ai.load()) {
                aiStage = "msg"
                aiMsg = "Не удалось загрузить модель в память телефона: " +
                    (graph.ai.initError ?: "не хватило ОЗУ")
            } else {
                aiStage = "run"
                // тип фото задаёт лимит визуальных токенов: прибору крупные цифры
                // важнее деталей кадра, листу — общий смысл; подробный режим берёт
                // максимум 1024 (как эталон на ПК) и большой потолок ответа;
                // «полоски» (сборка 35) — свой лимит на полосу: разрешение не в одном
                // кадре, а в четырёх, каждый кусок читается своими 512 токенами
                val maxTokens = when {
                    useStrips -> AiEngine.IMAGE_TOKENS_STRIP
                    full && isResult -> AiEngine.IMAGE_TOKENS_RESULT_FULL
                    full -> AiEngine.IMAGE_TOKENS_SHEET_FULL
                    isResult -> AiEngine.IMAGE_TOKENS_RESULT
                    else -> AiEngine.IMAGE_TOKENS_SHEET
                }
                val nPredict = if (full) AiEngine.N_PREDICT_FULL else AiEngine.N_PREDICT_SHORT
                val nStrips = if (useStrips) AiEngine.STRIP_COUNT else 1
                val text = graph.ai.recognize(graph.repo.fileOf(p), prompt, maxTokens, nPredict, nStrips)
                if (text != null) {
                    aiText = text
                    aiStage = "result"
                } else if (graph.ai.lastError == "операция отменена") {
                    val st = graph.ai.lastStats
                    if (st != null) {
                        // при отмене тоже показываем замеры: этап можно
                        // оборвать и всё равно получить раскладку по секундам
                        aiMsg = "Распознавание отменено.\n\n$st"
                        aiStage = "msg"
                    } else {
                        aiStage = "idle" // отмена — не ошибка, диалог уже закрыт
                    }
                } else {
                    aiStage = "msg"
                    aiMsg = "Распознавание не получилось: " +
                        (graph.ai.lastError ?: "ошибка или отмена") +
                        (graph.ai.lastStats?.let { "\n\n$it" } ?: "")
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = zoomedPage != pagerState.currentPage,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val photo = photos.getOrNull(page) ?: return@HorizontalPager
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier.weight(1f).fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    ZoomablePhoto(
                        model = graph.repo.fileOf(photo),
                        onZoomChanged = { zoomed ->
                            if (zoomed) zoomedPage = page
                            else if (zoomedPage == page) zoomedPage = -1
                        },
                        onLongPress = { editPhoto = photo },
                    )
                }
                Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                    // Описание («Сохранить в описание» кладёт туда весь
                    // «подробный» результат) раньше рисовался целиком без
                    // ограничения: сотни строк поднимали нижнюю колонку до
                    // самого верха, у снимка с weight(1f) не оставалось
                    // высоты — фото видно только сверху (жалоба 19.11).
                    // Полоса описания теперь прокручивается и занимает
                    // максимум треть экрана; всё фото под ней остаётся.
                    val label = photo.label?.trim().orEmpty()
                    if (label.isNotEmpty()) {
                        Column(
                            Modifier.fillMaxWidth().heightIn(max = 140.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            Text(
                                label,
                                style = if (label.length <= 80)
                                    MaterialTheme.typography.titleMedium
                                else
                                    MaterialTheme.typography.bodyMedium,
                                color = Color.White,
                            )
                        }
                    }
                    Text(
                        "${formatDateTime(photo.capturedAt)}   •   ${page + 1} из ${photos.size}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xCCFFFFFF),
                    )
                    // подсказка про щипок/тап убрана в сборке 34: жалоба 20.11 —
                    // «это и так все знают», съедает место под фото
                }
            }
        }

        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(4.dp),
        ) {
            IconButton(onClick = { nav.popBackStack() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад", tint = Color.White)
            }
            IconButton(onClick = { editPhoto = photos.getOrNull(pagerState.currentPage) }) {
                Icon(Icons.Filled.Edit, contentDescription = "Изменить описание", tint = Color.White)
            }
            IconButton(onClick = {
                val p = photos.getOrNull(pagerState.currentPage) ?: return@IconButton
                aiPhoto = p
                if (graph.ai.isBusy()) {
                    aiMsg = "Предыдущее распознавание ещё останавливается — подожди несколько секунд " +
                        "и нажми снова."
                    aiStage = "msg"
                } else if (!graph.ai.modelReady()) {
                    aiMsg = "ИИ-модели на телефоне ещё нет. Открой «ИИ-модель» (звёздочка вверху списка " +
                        "заданий) и нажми «Скачать модель и mmproj» — приложение скачает оба файла само."
                    aiStage = "msg"
                } else {
                    // сначала показываем диалог запроса (поле, готовые, история), потом старт
                    aiPromptPhoto = p
                }
            }) {
                Icon(Icons.Filled.AutoAwesome, contentDescription = "Распознать ИИ", tint = Color.White)
            }
            IconButton(onClick = {
                // поворот хранимого фото на 90° по часовой — применяется к файлу навсегда
                val p = photos.getOrNull(pagerState.currentPage) ?: return@IconButton
                scope.launch { runCatching { graph.repo.rotatePhoto(p) } }
            }) {
                Icon(Icons.AutoMirrored.Filled.RotateRight, contentDescription = "Повернуть на 90°", tint = Color.White)
            }
            IconButton(onClick = { confirmDelete = true }) {
                Icon(Icons.Filled.Delete, contentDescription = "Удалить фото", tint = Color.White)
            }
        }
    }

    editPhoto?.let { p ->
        PhotoLabelDialog(
            title = if (p.kind == PhotoKind.RESULT) "Описание показания" else "Подпись листа",
            initial = p.label ?: "",
            onDismiss = { editPhoto = null },
            onSave = { text ->
                editPhoto = null
                scope.launch { graph.dao.updatePhoto(p.copy(label = text.ifBlank { null })) }
            },
        )
    }

    aiPromptPhoto?.let { p ->
        AiPromptDialog(
            graph = graph,
            photo = p,
            onDismiss = { aiPromptPhoto = null },
            onStart = { chosen, fullMode ->
                aiPromptPhoto = null
                startRecognize(p, chosen, fullMode)
            },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Удалить это фото?") },
            text = { Text("Фотография будет удалена с телефона без возможности восстановления.") },
            confirmButton = {
                TextButton(onClick = {
                    val p = photos.getOrNull(pagerState.currentPage)
                    confirmDelete = false
                    if (p != null) scope.launch { graph.repo.deletePhoto(p) }
                }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена") } },
        )
    }

    if (aiStage == "load") {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Загрузка модели") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator()
                    Text("Загружаем ИИ-модель в память телефона — обычно 1–2 минуты.")
                }
            },
            confirmButton = { },
        )
    }

    if (aiStage == "run") {
        AlertDialog(
            // тап вне окна и кнопка «назад» НИЧЕГО не отменяют: случайное закрытие
            // обрывало распознавание, а пользователь не понимал почему.
            // Только явная кнопка «Отменить».
            onDismissRequest = { },
            title = { Text("Распознавание") },
            text = {
                val p = aiProg
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (aiCancelling) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(22.dp))
                            Text("Останавливаю распознавание…", style = MaterialTheme.typography.bodyMedium)
                        }
                    } else {
                        when (p.phase) {
                            1 -> {
                                // кодировщик считает узлы графа; их число берём из прошлого
                                // прогона — в первый раз остаётся «бесконечная» полоса
                                if (p.b > 0) {
                                    val frac = (p.a.toFloat() / p.b).coerceIn(0f, 1f)
                                    LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                                    Text(
                                        "Обрабатываем снимок: ${p.a * 100 / p.b}% — уже ${aiSeconds} с…",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                } else {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Text(
                                        "Обрабатываем снимок — уже ${aiSeconds} с…",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                            2 -> {
                                val frac = (p.a.toFloat() / p.b).coerceIn(0f, 1f)
                                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                                Text(
                                    "Модель читает фото и пишет ответ: ${p.a} из ${p.b} токенов " +
                                        "(${p.a * 100 / p.b}%), всего ${aiSeconds} с",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            else -> {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(
                                    "ИИ начинает работу — уже ${aiSeconds} с…",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                // во время остановки кнопки уже нет — остаётся только дождаться
                if (!aiCancelling) {
                    TextButton(onClick = {
                        graph.ai.cancel()
                        aiCancelling = true
                    }) { Text("Отменить") }
                }
            },
        )
    }

    if (aiStage == "result" && aiPhoto != null) {
        val clipboard = LocalClipboardManager.current
        val context = LocalContext.current
        var copied by remember(aiText) { mutableStateOf(false) }
        var copiedLog by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { aiStage = "idle" },
            title = { Text("Результат распознавания") },
            text = {
                // прокручиваем всю колонку с ограничением высоты: длинный
                // «подробный» ответ раньше съедал всё окно — текст заполнял
                // его целиком, а кнопки под ним и прокрутка куда-то делись
                // (у Text с вертикальной прокруткой внутри Column без cap
                // viewport равен содержимому, крутить нечему)
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // служебная строка замеров — первой: она сразу вверху,
                    // а кнопка копирует её вместе с версией APK одним движением
                    graph.ai.lastStats?.let { stats ->
                        Text(
                            stats,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = {
                            clipboard.setText(
                                AnnotatedString("$stats\n${appBuildLabel(context)}"),
                            )
                            copied = true
                        }) { Text(if (copied) "Скопировано ✓" else "Скопировать замеры") }
                    }
                    Text(
                        aiText,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    // журнал движка: какие ускоряющие ядра реально выбрал движок —
                    // по нему видно, включилось ли ускорение снимков или нет
                    TextButton(onClick = {
                        clipboard.setText(
                            AnnotatedString("${graph.ai.engineLog()}\n${appBuildLabel(context)}"),
                        )
                        copiedLog = true
                    }) { Text(if (copiedLog) "Журнал скопирован ✓" else "Скопировать журнал движка") }
                    TextButton(onClick = {
                        android.widget.Toast.makeText(
                            context, graph.ai.saveEngineLogFile(), android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }) { Text("Сохранить журнал в файл") }
                    TextButton(onClick = {
                        android.widget.Toast.makeText(context, "отправляю журнал…", android.widget.Toast.LENGTH_SHORT).show()
                        scope.launch {
                            android.widget.Toast.makeText(
                                context, graph.ai.uploadEngineLog(), android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }) { Text("Отправить журнал в ящик") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val p = aiPhoto!!
                    aiStage = "idle"
                    scope.launch { graph.dao.updatePhoto(p.copy(label = aiText)) }
                }) { Text("Сохранить в описание") }
            },
            dismissButton = { TextButton(onClick = { aiStage = "idle" }) { Text("Закрыть") } },
        )
    }

    if (aiStage == "msg" && aiMsg != null) {
        val clipboard = LocalClipboardManager.current
        val context = LocalContext.current
        var copiedMsg by remember(aiMsg) { mutableStateOf(false) }
        var copiedMsgLog by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { aiStage = "idle" },
            title = { Text("ИИ") },
            text = {
                // то же, что в окне результата: сообщение (бывают длинные
                // замеры после отмены) крутится целиком, а не режется по краю
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(aiMsg!!)
                    // журнал движка после отмены: видно, какие ядра движок выбрал
                    // для ускорения снимков, даже не дожидаясь результата
                    TextButton(onClick = {
                        clipboard.setText(
                            AnnotatedString("${graph.ai.engineLog()}\n${appBuildLabel(context)}"),
                        )
                        copiedMsgLog = true
                    }) { Text(if (copiedMsgLog) "Журнал скопирован ✓" else "Скопировать журнал движка") }
                    TextButton(onClick = {
                        android.widget.Toast.makeText(
                            context, graph.ai.saveEngineLogFile(), android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }) { Text("Сохранить журнал в файл") }
                    TextButton(onClick = {
                        android.widget.Toast.makeText(context, "отправляю журнал…", android.widget.Toast.LENGTH_SHORT).show()
                        scope.launch {
                            android.widget.Toast.makeText(
                                context, graph.ai.uploadEngineLog(), android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }) { Text("Отправить журнал в ящик") }
                }
            },
            confirmButton = { TextButton(onClick = { aiStage = "idle" }) { Text("Понятно") } },
            // в этом окне бывают замеры после отмены — пусть копируются так же,
            // мерить скорость можно, не дожидаясь конца распознавания
            dismissButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString("${aiMsg!!}\n${appBuildLabel(context)}"))
                    copiedMsg = true
                }) { Text(if (copiedMsg) "Скопировано ✓" else "Скопировать") }
            },
        )
    }
}

/**
 * Диалог запроса к ИИ перед распознаванием: переключатель режима
 * («кратко»/«подробно»), редактируемое поле, готовые запросы (встроенные и
 * сохранённые пользователем) и история использованных. Подстановка по тапу,
 * строки пользователя удаляются крестиком.
 */
@Composable
private fun AiPromptDialog(
    graph: AppGraph,
    photo: Photo,
    onDismiss: () -> Unit,
    onStart: (String, Boolean) -> Unit,
) {
    val isResult = photo.kind == PhotoKind.RESULT
    val defaultShort = if (isResult) AiEngine.PROMPT_RESULT else AiEngine.PROMPT_SHEET
    val defaultFull = if (isResult) AiEngine.PROMPT_RESULT_FULL else AiEngine.PROMPT_SHEET_FULL
    val builtin = if (isResult) AiEngine.RESULT_PRESETS else AiEngine.SHEET_PRESETS
    // режим: выключен — прежний быстрый «кратко», включён — полный ответ как на ПК;
    // «полоски» (сборка 36) для листов включаются сами, отдельного переключателя нет
    var full by remember(photo.id) { mutableStateOf(false) }
    var text by remember(photo.id) { mutableStateOf(defaultShort) }
    var savedList by remember(photo.id) { mutableStateOf(emptyList<AiPrompt>()) }
    var historyList by remember(photo.id) { mutableStateOf(emptyList<AiPrompt>()) }
    var refresh by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(photo.id, refresh) {
        val recent = graph.dao.recentPrompts(photo.kind)
        // предзаполнение: последним использованным запросом этого вида
        if ((text == defaultShort || text == defaultFull) && recent.isNotEmpty()) {
            text = recent.first().text
        }
        // ловушка из журнала 20.11 23:51: поле предзаполнилось подробным запросом
        // прошлого «полосного» прогона, переключатель по умолчанию выключен —
        // прогон прошёл «кратко» (снимок 432 токена, потолок 96) с запросом на
        // полный текст: «текст не распознал совсем». Подробный запрос сам
        // включает подробный режим — пользователю не нужно догадываться.
        if (isFullModePrompt(text, defaultFull)) full = true
        savedList = graph.dao.savedPrompts(photo.kind)
        historyList = recent
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isResult) "Запрос к ИИ — показание прибора" else "Запрос к ИИ — лист наряда") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Подробный режим", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Полный текст с фото без сокращений, снимок крупнее — " +
                                "заметно дольше, до нескольких минут",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        checked = full,
                        onCheckedChange = { on ->
                            // сменили режим — дефолтный текст меняем только если
                            // пользователь не правил его под себя
                            when (text) {
                                defaultShort -> if (on) text = defaultFull
                                defaultFull -> if (!on) text = defaultShort
                            }
                            full = on
                        },
                    )
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                )
                if (builtin.isNotEmpty()) {
                    Text("Готовые (встроенные)", style = MaterialTheme.typography.labelLarge)
                    builtin.forEach { preset ->
                        PromptRow(
                            label = preset.title,
                            onPick = {
                                text = preset.text
                                if (isFullModePrompt(preset.text, defaultFull)) full = true
                            },
                            onDelete = null,
                        )
                    }
                }
                if (savedList.isNotEmpty()) {
                    Text("Мои готовые", style = MaterialTheme.typography.labelLarge)
                    savedList.forEach { row ->
                        PromptRow(
                            label = row.text,
                            onPick = {
                                text = row.text
                                if (isFullModePrompt(row.text, defaultFull)) full = true
                            },
                            onDelete = {
                                scope.launch {
                                    graph.dao.deletePrompt(row.id)
                                    refresh++
                                }
                            },
                        )
                    }
                }
                if (historyList.isNotEmpty()) {
                    Text("История", style = MaterialTheme.typography.labelLarge)
                    historyList.forEach { row ->
                        PromptRow(
                            label = row.text,
                            onPick = {
                                text = row.text
                                if (isFullModePrompt(row.text, defaultFull)) full = true
                            },
                            onDelete = {
                                scope.launch {
                                    graph.dao.deletePrompt(row.id)
                                    refresh++
                                }
                            },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onStart(text, full) }) { Text("Распознать") } },
        dismissButton = {
            TextButton(onClick = {
                scope.launch {
                    val t = text.trim()
                    if (t.isNotEmpty()) {
                        // уже учтённый запрос просто помечаем готовым, нового не заводим
                        val known = graph.dao.findPrompt(photo.kind, t)
                        if (known != null) graph.dao.updatePrompt(known.copy(saved = true))
                        else graph.dao.insertPrompt(AiPrompt(kind = photo.kind, text = t, saved = true))
                        refresh++
                    }
                }
            }) { Text("Сохранить как готовый") }
        },
    )
}

/**
 * Запрос «подробного» вида: с полосной преамбулой (его записывает история после
 * «полосного» прогона) или встроенный запрос полного текста. Такой запрос в поле
 * сам включает подробный режим: в «кратко» у него нет шансов — потолок 96 токенов
 * и мелкий снимок, журнал 20.11 23:51 («текст не распознал совсем»).
 */
private fun isFullModePrompt(text: String, defaultFull: String): Boolean =
    text.startsWith(AiEngine.STRIP_PREAMBLE) || text == defaultFull

/** Строка выбора запроса: текст целиком не показываем, только первая строка. */
@Composable
private fun PromptRow(label: String, onPick: () -> Unit, onDelete: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onPick, modifier = Modifier.weight(1f)) {
            Text(
                label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Start,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (onDelete != null) {
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Close, contentDescription = "Удалить", modifier = Modifier.size(18.dp))
            }
        }
    }
}

/**
 * Фото с приблизжением: щипок масштабирует 1x..8x, двойной тап — быстрый зум 3x,
 * перетаскивание двигает приближённое фото точно за пальцем, долгое нажатие — описание.
 *
 * Жесты висят на контейнере БЕЗ graphicsLayer-трансформации: если жесты на самом
 * масштабированном фото, Compose делит координаты пальца на масштаб, и при большом
 * зуме смещение фото отстаёт от пальца в разы.
 */
@Composable
private fun ZoomablePhoto(
    model: Any?,
    onZoomChanged: (Boolean) -> Unit,
    onLongPress: () -> Unit,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var tx by remember { mutableFloatStateOf(0f) }
    var ty by remember { mutableFloatStateOf(0f) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    // гистерезис: листание отключается только при настоящем зуме, чтобы не дёргалось
    LaunchedEffect(scale) {
        if (scale > 1.05f) onZoomChanged(true)
        else if (scale < 1.02f) onZoomChanged(false)
    }

    Box(
        Modifier
            .fillMaxSize()
            .padding(8.dp)
            .onSizeChanged { boxSize = it }
            .pointerInput(Unit) {
                awaitEachGesture {
                    var prevDist = 0f
                    var prevCx = 0f
                    var prevCy = 0f
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            // щипок: зум вокруг точки между пальцами — она остаётся под пальцами
                            val a = pressed[0].position
                            val b = pressed[1].position
                            val dist = (a - b).getDistance()
                            val cx = (a.x + b.x) / 2f
                            val cy = (a.y + b.y) / 2f
                            if (prevDist > 0f && dist > 0f) {
                                val ox = boxSize.width / 2f
                                val oy = boxSize.height / 2f
                                // сглаживание резких скачков расстояния между пальцами
                                val raw = dist / prevDist
                                val f = 1f + (raw - 1f) * 0.5f
                                val newScale = (scale * f).coerceIn(1f, 8f)
                                val fr = newScale / scale
                                val pxNew = cx - ox
                                val pyNew = cy - oy
                                val pxOld = prevCx - ox
                                val pyOld = prevCy - oy
                                val maxX = boxSize.width * (newScale - 1f) / 2f
                                val maxY = boxSize.height * (newScale - 1f) / 2f
                                tx = (pxNew - fr * (pxOld - tx)).coerceIn(-maxX, maxX)
                                ty = (pyNew - fr * (pyOld - ty)).coerceIn(-maxY, maxY)
                                scale = newScale
                            }
                            prevDist = dist
                            prevCx = cx
                            prevCy = cy
                            event.changes.forEach { if (it.pressed) it.consume() }
                        } else if (pressed.size == 1 && scale > 1.05f) {
                            // перетаскивание приближённого фото: 1:1 за пальцем
                            val c = pressed[0]
                            if (c.previousPosition != c.position) {
                                val maxX = boxSize.width * (scale - 1f) / 2f
                                val maxY = boxSize.height * (scale - 1f) / 2f
                                tx = (tx + c.position.x - c.previousPosition.x).coerceIn(-maxX, maxX)
                                ty = (ty + c.position.y - c.previousPosition.y).coerceIn(-maxY, maxY)
                                c.consume()
                            }
                        }
                        if (event.changes.none { it.pressed }) break
                    }
                    // масштаб ушёл почти в 1 — фиксируем в 1, иначе фото дрожит на границе
                    if (scale < 1.05f) {
                        scale = 1f
                        tx = 0f
                        ty = 0f
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { tap ->
                        if (scale > 1.01f) {
                            scale = 1f
                            tx = 0f
                            ty = 0f
                        } else {
                            val s = 3f
                            val maxX = boxSize.width * (s - 1f) / 2f
                            val maxY = boxSize.height * (s - 1f) / 2f
                            tx = ((boxSize.width / 2f - tap.x) * (s - 1f)).coerceIn(-maxX, maxX)
                            ty = ((boxSize.height / 2f - tap.y) * (s - 1f)).coerceIn(-maxY, maxY)
                            scale = s
                        }
                    },
                    onLongPress = { onLongPress() },
                )
            },
    ) {
        AsyncImage(
            model = model,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = tx
                    translationY = ty
                },
        )
    }
}

/** Версия и номер сборки APK — для надписей и для копируемой строки замеров. */
private fun appBuildLabel(context: Context): String =
    try {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val vc = pi.versionCode
        "APK ${pi.versionName}, сборка $vc"
    } catch (_: Exception) {
        "APK: версия неизвестна"
    }
