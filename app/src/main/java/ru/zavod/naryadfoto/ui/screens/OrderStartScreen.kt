package ru.zavod.naryadfoto.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import ru.zavod.naryadfoto.AppGraph
import ru.zavod.naryadfoto.data.PhotoKind
import java.io.File
import java.util.UUID

/**
 * Сразу после создания наряда открывает камеру телефона для съёмки первого листа.
 * После съёмки (или отказа) переход на экран наряда с открытой формой заполнения.
 */
@Composable
fun OrderStartScreen(graph: AppGraph, naryadId: Long, onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingPhoto by rememberSaveable { mutableStateOf<String?>(null) }
    var launched by rememberSaveable { mutableStateOf(false) }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val p = pendingPhoto
        pendingPhoto = null
        if (ok && p != null) {
            scope.launch {
                try {
                    val f = File(p)
                    val bytes = f.readBytes()
                    f.delete()
                    if (bytes.isNotEmpty()) {
                        graph.repo.savePhoto(naryadId, PhotoKind.SHEET, null, bytes)
                    }
                } catch (e: Exception) {
                    runCatching { File(p).delete() }
                }
                onDone()
            }
        } else {
            onDone()
        }
    }

    LaunchedEffect(Unit) {
        if (launched) return@LaunchedEffect
        launched = true
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        val f = File(dir, "cap_${UUID.randomUUID()}.jpg")
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
            pendingPhoto = f.absolutePath
            cameraLauncher.launch(uri)
        } catch (e: Exception) {
            onDone()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator(color = Color.White)
            Spacer(Modifier.height(16.dp))
            Text("Открываю камеру — снимите лист наряда", color = Color.White)
        }
    }
}
