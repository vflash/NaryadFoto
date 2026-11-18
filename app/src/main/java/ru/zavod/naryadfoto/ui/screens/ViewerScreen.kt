package ru.zavod.naryadfoto.ui.screens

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.zavod.naryadfoto.AiEngine
import ru.zavod.naryadfoto.AppGraph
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
                    Text(
                        photo.label ?: "",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                    Text(
                        "${formatDateTime(photo.capturedAt)}   •   ${page + 1} из ${photos.size}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xCCFFFFFF),
                    )
                    Text(
                        "Щипок — приблизить, двойной тап — зум, палец — двигать, долгое нажатие — описание",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0x88FFFFFF),
                    )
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
                    scope.launch {
                        aiCancelling = false
                        aiStage = "load"
                        if (!graph.ai.load()) {
                            aiStage = "msg"
                            aiMsg = "Не удалось загрузить модель в память телефона: " +
                                (graph.ai.initError ?: "не хватило ОЗУ")
                        } else {
                            aiStage = "run"
                            // тип фото выбирает и промпт, и лимит визуальных токенов:
                            // прибору крупные цифры важнее деталей кадра, листу — общий смысл
                            val isResult = p.kind == PhotoKind.RESULT
                            val prompt = if (isResult) AiEngine.PROMPT_RESULT else AiEngine.PROMPT_SHEET
                            val maxTokens = if (isResult) AiEngine.IMAGE_TOKENS_RESULT else AiEngine.IMAGE_TOKENS_SHEET
                            val text = graph.ai.recognize(graph.repo.fileOf(p), prompt, maxTokens)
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
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(
                                    "Обрабатываем снимок — уже ${aiSeconds} с…",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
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
        AlertDialog(
            onDismissRequest = { aiStage = "idle" },
            title = { Text("Результат распознавания") },
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        aiText,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                    // служебная строка замеров: куда ушли секунды и сколько токенов
                    graph.ai.lastStats?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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
        AlertDialog(
            onDismissRequest = { aiStage = "idle" },
            title = { Text("ИИ") },
            text = { Text(aiMsg!!) },
            confirmButton = { TextButton(onClick = { aiStage = "idle" }) { Text("Понятно") } },
        )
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
