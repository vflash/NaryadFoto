package ru.zavod.naryadfoto.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Size
import kotlinx.coroutines.launch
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

}

@Composable
private fun ZoomablePhoto(
    model: Any?,
    onZoomChanged: (Boolean) -> Unit,
    onLongPress: () -> Unit,
) {
    val context = LocalContext.current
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
            // Coil урезает декодированный битмап до размера экрана (по умолчанию
            // берётся размер вью); зум делается поверх него (graphicsLayer) и
            // картинка мылится. size(4096) = просим декодировать без уменьшения
            // (наш основной файл как раз ≤4096px), зум до 4× остаётся резким
            model = ImageRequest.Builder(context).data(model).size(Size(4096, 4096)).build(),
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

