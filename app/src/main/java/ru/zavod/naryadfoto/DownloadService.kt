package ru.zavod.naryadfoto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Скачивание файлов модели фоном: переживает закрытие экрана, прогресс и итог
 * видны в уведомлении. Само скачивание возобновляемое (AiEngine.downloadResumable)
 * — после обрыва связи, закрытия приложения или перезагрузки телефона повторное
 * нажатие продолжает с того же места.
 */
class DownloadService : Service() {

    companion object {
        private const val ACTION_START = "ru.zavod.naryadfoto.action.DOWNLOAD"
        private const val ACTION_CANCEL = "ru.zavod.naryadfoto.action.CANCEL"
        private const val EXTRA_URLS = "urls"
        private const val EXTRA_MMPROJ = "mmproj"
        private const val NOTIF_ID = 42
        private const val CHANNEL = "model"

        data class State(
            val running: Boolean = false,
            val mmproj: Boolean = false,
            val done: Long = 0,
            val total: Long = 0,
            val result: String? = null, // null — нет итога | "ok" | "fail" | "cancel"
        )

        /** Экран «ИИ-модель» показывает прогресс отсюда. */
        val state = MutableStateFlow(State())

        fun start(context: Context, urls: List<String>, asMmproj: Boolean) {
            state.value = State(running = true, mmproj = asMmproj)
            val i = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URLS, urls.toTypedArray())
                putExtra(EXTRA_MMPROJ, asMmproj)
            }
            ContextCompat.startForegroundService(context, i)
        }

        fun cancel(context: Context) {
            try {
                context.startService(
                    Intent(context, DownloadService::class.java).apply { action = ACTION_CANCEL },
                )
            } catch (e: Exception) {
                // сервис уже умер — и так остановлено
            }
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val ch = NotificationChannel(CHANNEL, "Скачивание модели", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val urls = intent.getStringArrayExtra(EXTRA_URLS)?.toList().orEmpty()
                if (urls.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val mm = intent.getBooleanExtra(EXTRA_MMPROJ, false)
                startForeground(NOTIF_ID, build("Готовим скачивание…", "", null))
                state.value = State(running = true, mmproj = mm)
                job = scope.launch { run(urls, mm) }
            }
            ACTION_CANCEL -> {
                val j = job
                if (j == null) stopSelf() else j.cancel()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun run(urls: List<String>, mm: Boolean) {
        // отдельный экземпляр движка — только ради путей файлов и самой загрузки;
        // к загруженной в ОЗУ модели отношения не имеет
        val ai = AiEngine(applicationContext)
        val label = if (mm) "mmproj" else "модели"
        var ok = false
        var result = "fail"
        var lastNotif = 0L
        try {
            for (u in urls) {
                ok = ai.downloadResumable(u, mm) { d, t ->
                    val now = System.currentTimeMillis()
                    if (now - lastNotif >= 1000) {
                        lastNotif = now
                        state.value = State(running = true, mmproj = mm, done = d, total = t)
                        val pct = if (t > 0) (d * 100 / t).toInt() else -1
                        notify(build("Скачивание $label", mb(d, t), pct))
                    }
                }
                if (ok) break
            }
            result = if (ok) "ok" else "fail"
        } catch (e: CancellationException) {
            result = "cancel"
        }
        state.value = state.value.copy(running = false, result = result)
        notify(
            build(
                when (result) {
                    "ok" -> if (mm) "mmproj скачан" else "Модель скачана"
                    "cancel" -> "Скачивание прервано — продолжится с того же места"
                    else -> "Скачать не удалось — попробуй ещё раз, начнётся с того же места"
                },
                "",
                null,
            ),
        )
        stopSelf()
    }

    private fun mb(d: Long, t: Long): String =
        if (t > 0) "${d / (1 shl 20)} из ${t / (1 shl 20)} МБ (${d * 100 / t}%)"
        else "${d / (1 shl 20)} МБ"

    private fun build(title: String, sub: String, pct: Int?): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .setOngoing(pct != null)
            .setContentIntent(open)
        if (sub.isNotEmpty()) b.setContentText(sub)
        if (pct != null) {
            b.setProgress(100, pct.coerceAtLeast(0), pct < 0)
            val stop = PendingIntent.getService(
                this, 1,
                Intent(this, DownloadService::class.java).apply { action = ACTION_CANCEL },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            b.addAction(NotificationCompat.Action(0, "Отменить", stop))
        }
        return b.build()
    }

    private fun notify(n: Notification) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }

    override fun onDestroy() {
        job?.cancel()
        // итоговое уведомление оставляем в шторке, чтобы пользователь увидел результат
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        super.onDestroy()
    }
}
