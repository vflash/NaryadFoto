package ru.zavod.naryadfoto

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Оффлайн-ИИ прямо на телефоне: llama.cpp + LFM3-VL (GGUF, только CPU, arm64).
 * Никакой сети: файлы модели пользователь скачивает сам на компьютере и
 * импортирует сюда через выбор файла; дальше модель живёт в памяти телефона.
 */
class AiEngine(private val appContext: Context) {

    companion object {
        /** Встроен ли нативный движок в APK. */
        val LIB_OK: Boolean = runCatching { System.loadLibrary("naryadai") }.isSuccess

        /** Библиотека собрана только под 64-бит ARM — это современные телефоны. */
        val ABI_OK: Boolean = Build.SUPPORTED_ABIS.any { it.startsWith("arm64") }

        // официальные зеркала модели (HF + резервное hf-mirror)
        const val MODEL_URL = "https://huggingface.co/LiquidAI/LFM3-VL-2B-GGUF/resolve/main/LFM3-VL-2B-Q4_K_M.gguf"
        const val MODEL_URL_MIRROR = "https://hf-mirror.com/LiquidAI/LFM3-VL-2B-GGUF/resolve/main/LFM3-VL-2B-Q4_K_M.gguf"
        const val MMPROJ_URL = "https://huggingface.co/LiquidAI/LFM3-VL-2B-GGUF/resolve/main/mmproj-LFM3-VL-2B-Q8_0.gguf"
        const val MMPROJ_URL_MIRROR = "https://hf-mirror.com/LiquidAI/LFM3-VL-2B-GGUF/resolve/main/mmproj-LFM3-VL-2B-Q8_0.gguf"

        const val PROMPT_SHEET =
            "Это скан страницы производственного наряда-допуска. Кратко расскажи по-русски: " +
                "назначение документа, вид работ, оборудование или место, допуски и меры безопасности, " +
                "если они указаны. 3-4 коротких предложения, только то, что реально видно на снимке."

        const val PROMPT_RESULT =
            "Это фото показаний измерительного прибора или датчика. По-русски назови тип прибора, " +
                "что он измеряет, и приведи все видимые числовые показания с единицами измерения. Кратко."
    }

    private val aiDir = File(appContext.filesDir, "ai").apply { mkdirs() }
    val modelFile = File(aiDir, "model.gguf")
    val mmprojFile = File(aiDir, "mmproj.gguf")

    private var handle = 0L

    fun modelFileReady(): Boolean = modelFile.length() > 100L * 1024 * 1024
    fun mmprojFileReady(): Boolean = mmprojFile.length() > 20L * 1024 * 1024
    fun modelReady(): Boolean = modelFileReady() && mmprojFileReady()
    fun coreOk(): Boolean = LIB_OK && ABI_OK
    fun isLoaded(): Boolean = handle != 0L

    /** Всего ОЗУ в телефоне, МБ — модели нужно примерно 2 ГБ. */
    fun totalRamMb(): Long {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.totalMem / (1024L * 1024L)
    }

    /** Копирует выбранный файл в хранилище приложения, заменяя старый. */
    suspend fun import(uri: Uri, asMmproj: Boolean, onProgress: (Long, Long) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val dst = if (asMmproj) mmprojFile else modelFile
            val tmp = File(dst.absolutePath + ".tmp")
            val total = querySize(uri)
            var ok = false
            try {
                val opened = appContext.contentResolver.openInputStream(uri) ?: return@withContext false
                opened.use { src ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        var done = 0L
                        while (true) {
                            val n = src.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
                dst.delete()
                ok = tmp.renameTo(dst)
            } catch (e: Exception) {
                ok = false
            } finally {
                if (!ok) tmp.delete()
            }
            ok
        }

    /**
     * Скачивает файл модели по ссылке (только http/https). Отменяется отменой
     * корутины вызывающего; полуфайл при этом удаляется.
     */
    suspend fun download(url: String, asMmproj: Boolean, onProgress: (Long, Long) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val dst = if (asMmproj) mmprojFile else modelFile
            val tmp = File(dst.absolutePath + ".download")
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.connect()
                if (conn.responseCode != 200) {
                    conn.disconnect()
                    return@withContext false
                }
                val total = conn.contentLengthLong
                conn.inputStream.use { src ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        var done = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = src.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
                conn.disconnect()
                // скачалась ерунда вместо gguf (например, html-страница ошибки) — отбраковываем
                val plausible = if (asMmproj) tmp.length() > 20L * 1024 * 1024 else tmp.length() > 100L * 1024 * 1024
                if (!plausible) {
                    tmp.delete()
                    return@withContext false
                }
                dst.delete()
                tmp.renameTo(dst)
            } catch (e: CancellationException) {
                tmp.delete()
                throw e
            } catch (e: Exception) {
                tmp.delete()
                false
            }
        }

    private fun querySize(uri: Uri): Long = try {
        appContext.contentResolver
            .query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
    } catch (e: Exception) {
        -1L
    }

    suspend fun load(): Boolean = withContext(Dispatchers.IO) {
        if (handle != 0L) return@withContext true
        if (!modelReady()) return@withContext false
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        handle = nativeInit(modelFile.absolutePath, mmprojFile.absolutePath, threads)
        handle != 0L
    }

    fun unload() {
        if (handle != 0L) {
            nativeUnload(handle)
            handle = 0L
        }
    }

    fun cancel() {
        if (handle != 0L) nativeCancel(handle)
    }

    /** Текст распознавания; null — ошибка или отмена. */
    suspend fun recognize(image: File, prompt: String): String? = withContext(Dispatchers.IO) {
        if (handle == 0L) return@withContext null
        val bytes = nativeRecognize(handle, image.absolutePath, prompt, 320) ?: return@withContext null
        String(bytes, Charsets.UTF_8).trim().ifEmpty { null }
    }

    external fun nativeInit(modelPath: String, mmprojPath: String, nThreads: Int): Long
    external fun nativeRecognize(handle: Long, imagePath: String, prompt: String, nPredict: Int): ByteArray?
    external fun nativeCancel(handle: Long)
    external fun nativeUnload(handle: Long)
}
