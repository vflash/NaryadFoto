package ru.zavod.naryadfoto

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Готовый запрос к ИИ: title — подпись в диалоге, text — сам текст запроса. */
data class PromptPreset(val title: String, val text: String)

/**
 * Оффлайн-ИИ прямо на телефоне: llama.cpp + LFM3-VL (GGUF, только CPU, arm64).
 * Файлы модели приложение скачивает само (сеть — только ради этого скачивания,
 * см. DownloadService) либо принимает с файлов; дальше модель живёт в памяти телефона.
 */
class AiEngine(private val appContext: Context) {

    companion object {
        /** Встроен ли нативный движок в APK. */
        val LIB_OK: Boolean = runCatching { System.loadLibrary("naryadai") }.isSuccess

        /** Библиотека собрана только под 64-бит ARM — это современные телефоны. */
        val ABI_OK: Boolean = Build.SUPPORTED_ABIS.any { it.startsWith("arm64") }

        // ядра ggml собраны с dotprod/i8MM — на старом arm64 без них был бы вылет,
        // поэтому такая библиотека считается пригодной только для современных ядер;
        // не смогли прочитать cpuinfo — считаем современным (эталонный телефон умеет)
        private val SIMD_OK: Boolean = runCatching {
            val feat = Regex("(?m)^Features\\s*:\\s*(.*)$")
                .find(File("/proc/cpuinfo").readText())?.groupValues?.get(1) ?: ""
            feat.isBlank() || (feat.contains("asimddp") && feat.contains("i8mm"))
        }.getOrDefault(true)

        // официальные зеркала модели (HF + резервное hf-mirror);
        // QAD-Q4_0 — квант, парный к mmproj Q8_0, иначе распознавание сбоит
        const val MODEL_URL = "https://huggingface.co/LiquidAI/LFM3-VL-2B-GGUF/resolve/main/LFM3-VL-2B-QAD-Q4_0.gguf"
        const val MODEL_URL_MIRROR = "https://hf-mirror.com/LiquidAI/LFM3-VL-2B-GGUF/resolve/main/LFM3-VL-2B-QAD-Q4_0.gguf"
        const val MMPROJ_URL = "https://huggingface.co/LiquidAI/LFM3-VL-2B-GGUF/resolve/main/mmproj-LFM3-VL-2B-Q8_0.gguf"
        const val MMPROJ_URL_MIRROR = "https://hf-mirror.com/LiquidAI/LFM3-VL-2B-GGUF/resolve/main/mmproj-LFM3-VL-2B-Q8_0.gguf"
        // Ящик журнала на станке разработчика (туннель aica.ooko.pro): доступ —
        // путевой токен в URL, без логинов/cookies; его же читает tools/filebox.py
        // на ПК из этой строки, поэтому токен меняется только здесь. Наружу ходит
        // только журнал движка — фото и тексты нарядов с телефона не уходят.
        private const val AICA_TOKEN = "REDACTED-AICA-TOKEN"
        private const val AICA_UPLOAD_URL = "https://aica.ooko.pro/$AICA_TOKEN/upload"

        const val PROMPT_SHEET =
            "Это скан страницы производственного наряда-допуска. Кратко расскажи по-русски: " +
                "назначение документа, вид работ, оборудование или место, допуски и меры безопасности, " +
                "если они указаны. 3-4 коротких предложения, только то, что реально видно на снимке."

        const val PROMPT_RESULT =
            "Это фото показаний измерительного прибора или датчика. По-русски назови тип прибора, " +
                "что он измеряет, и приведи все видимые числовые показания с единицами измерения. Кратко."

        // Подробный режим — «как на ПК»: эталонный прогон tmp_llamaprobe/run_1024.log
        // выдавал полный текст листа с оформлением, а телефон принципиально «кратко»
        // (96 токенов, сжатый снимок, промпт «3-4 предложения»). Пользователь сравнил —
        // хочет полноту. Отдельные промпты и лимиты под это; за скорость теперь
        // отвечает переключатель режима, а не качество ответа.
        const val PROMPT_SHEET_FULL =
            "Это скан страницы производственного наряда-допуска. Полностью выпиши по-русски " +
                "весь текст, который реально виден на снимке, сохраняя порядок и структуру " +
                "документа: заголовок, номер и даты, таблицу — строка за строкой со всеми " +
                "числами, единицами и подписями, затем условия, допуски и меры безопасности. " +
                "Ничего не пересказывай и не сокращай; нечитаемое помечай «неразборчиво». " +
                "Оформи ответ заголовками разделов и таблицей."

        const val PROMPT_RESULT_FULL =
            "Это фото показаний измерительного прибора или датчика. Подробно по-русски: " +
                "тип и название прибора, что он измеряет, единицы измерения; выпиши все " +
                "видимые числа — текущее показание, шкалу, уставку, дополнительные " +
                "индикаторы — и опиши состояние (флаги, знаки, дефекты экрана). " +
                "Оформи ответ списком показаний."

        // Сметы ремонта (наряды на ремонт) — частый вид листа на предприятии:
        // общий промпт про наряд-допуск видит в них только заголовок и «меры не указаны»
        const val PROMPT_SHEET_ESTIMATE =
            "Это смета ремонта (наряд на ремонт). Кратко по-русски: номер документа и даты, " +
                "вид и состав работ, оборудование или участок, итоговая сумма, исполнители — " +
                "только то, что реально видно на снимке. 3-4 коротких предложения."

        // Встроенные готовые запросы по виду фото; пользователь добавляет свои в диалоге
        val SHEET_PRESETS = listOf(
            PromptPreset("Наряд-допуск — общий смысл", PROMPT_SHEET),
            PromptPreset("Смета ремонта — состав работ", PROMPT_SHEET_ESTIMATE),
            PromptPreset("Полный текст листа (подробно)", PROMPT_SHEET_FULL),
        )

        val RESULT_PRESETS = listOf(
            PromptPreset("Показания прибора", PROMPT_RESULT),
            PromptPreset("Полное описание прибора (подробно)", PROMPT_RESULT_FULL),
        )

        // Целевой лимит визуальных токенов по типу фото (уходит в nativeRecognize):
        // кодировщик снимка и предзаполнение растут с числом токенов, 1024 на
        // эталонном телефоне давало «Обрабатываем снимок» дольше 100 с (поверхностные
        // ответы тогда считались без KleidiAI-ядер кодировщика; с ядрами быстрее).
        // 512 — смысл скана и крупные цифры приборов читаются стабильно (замеры ПК),
        // а 256 уже путал цифры на приборе (tmp_llamaprobe/run_d256.log).
        // Подробный режим берёт 1024 — ровно как эталонный прогон на ПК, где
        // распознавание было полным и детальным; в нём скорость уже не главное.
        // Лимиты поджимают снимок в native (image_max_tokens mtmd задаётся
        // только при инициализации контекста, per-call меняется сжатием фото).
        const val IMAGE_TOKENS_SHEET = 512
        const val IMAGE_TOKENS_RESULT = 512
        const val IMAGE_TOKENS_SHEET_FULL = 1024
        const val IMAGE_TOKENS_RESULT_FULL = 1024

        // «Полоски» (сборка 35, жалоба 19–20.11 «номер всё также не распознал,
        // качество нужно добыться как на компе»): лист нарезается на 4 горизонтальные
        // полосы с перекрытием, каждая читается моделью отдельной картинкой одного
        // запроса (нативная нарезка crop_strip в ai_jni.cpp). Выгода двойная:
        // attention кодировщика квадратичен ВНУТРИ картинки — 4 полосы по 512 токенов
        // сопоставимы по времени с одним «подробным» кадром 1024, хотя пикселей
        // почти вдвое больше; и разрешение на строку мелкого текста в разы выше.
        // Лимит на полосу 512 — проверенный бюджет «кратко»; 4×512 ≈ 1900 реальных
        // токенов влезают в n_ctx=4096 вместе с запросом, потолок ответа натив
        // урезает сам (остаток контекста).
        // С сборки 36 включаются САМИ (лист + подробный режим): переключатель
        // пользователь отверг — «если потом пользователю нужно это указывать,
        // такой подход не подходит».
        const val IMAGE_TOKENS_STRIP = 512
        const val STRIP_COUNT = 4

        // без этого пояснения модель видит 4 снимка и транскрибирует каждый кусок
        // отдельно — дублированный текст вместо одного; клеится перед запросом
        const val STRIP_PREAMBLE =
            "Это один лист, снятый полосами: ниже идут снимки соседних горизонтальных " +
            "полос одного и того же листа сверху вниз, с перекрытием. Перекрывающиеся " +
            "куски полос — это одно и то же. Собери полосы воедино и выполни запрос " +
            "к целому листу ровно один раз:\n\n"

        // Потолок генерации (уходит в nativeRecognize как nPredict):
        // 96 — «кратко»: thinking-off, промпт просит 3–4 предложения, ответ
        // укладывается; прежние 160 съедал внутренний черновик.
        // 2048 — «подробно»: полный текст листа наряда с таблицами. По бюджету
        // контекста влезает в n_ctx=4096: 1024 токена снимка + ~200 запроса +
        // 2048 ответа ≈ 3300. Долго (минуты), поэтому только по переключателю.
        const val N_PREDICT_SHORT = 96
        const val N_PREDICT_FULL = 2048

        // точные размеры официальных файлов — по ним файл признаётся целым; прежние
        // пороги «>100 МБ» и «>20 МБ» пропускали и оборванные потоки, и чужие версии
        // (телефон три сборки грузил f16 mmproj вместо q8_0 — отсюда тормоз кодировщика)
        const val MODEL_BYTES = 1_049_615_648L
        const val MMPROJ_BYTES = 203_031_872L
    }

    private val aiDir = File(appContext.filesDir, "ai").apply { mkdirs() }
    val modelFile = File(aiDir, "model.gguf")
    val mmprojFile = File(aiDir, "mmproj.gguf")

    init {
        // журнал движка на диске: при нативном вылете буфер в памяти гибнет вместе
        // с процессом (крах сборки 14 при загрузке — снимать было нечего), файловая
        // копия переживает вылет, а строку о самом вылете дописывает обработчик
        // сигналов в ai_jni.cpp — точка краха видна по хвосту журнала
        if (LIB_OK) runCatching { nativeSetPaths(aiDir.absolutePath) }
        // прежние сборки: качали непарный Q4_K_M, а скачанный считали готовым
        // по одному размеру (>100 МБ) — оборванный поток проходил. Ровно один раз
        // чистим файлы модели под контроль точного размера (файлы модели — не фото).
        val marker = File(aiDir, "model.ver")
        if (runCatching { marker.readText().trim() }.getOrNull() != "qad2") {
            modelFile.delete()
            mmprojFile.delete()
            File(modelFile.path + ".download").delete()
            File(mmprojFile.path + ".download").delete()
            runCatching { marker.writeText("qad2") }
        }
        // отдельная одноразовая чистка mmproj: модель на телефоне целая (её проверил
        // маркер qad2), а mmproj остался старый f16 из ранних сборок — он проходил
        // готовность по порогу 20 МБ. Сбрасываем только mmproj; 1 ГБ модели не трогаем.
        val mmMarker = File(aiDir, "mmproj.ver")
        if (runCatching { mmMarker.readText().trim() }.getOrNull() != "q8v1") {
            mmprojFile.delete()
            File(mmprojFile.path + ".download").delete()
            File(mmprojFile.path + ".len").delete()
            runCatching { mmMarker.writeText("q8v1") }
        }
    }

    private var handle = 0L

    /**
     * Файл готов только при размере ровно как у официального файла — иначе это
     * оборванный поток или чужая версия. Для скачанных приложением размер сверяется
     * и с обещанным сервером (.len).
     */
    private fun readyExact(f: File, bytes: Long): Boolean {
        if (f.length() != bytes) return false
        val want = runCatching { File(f.absolutePath + ".len").readText().trim().toLongOrNull() }.getOrNull()
        return want == null || want == bytes
    }
    fun modelFileReady(): Boolean = readyExact(modelFile, MODEL_BYTES)
    fun mmprojFileReady(): Boolean = readyExact(mmprojFile, MMPROJ_BYTES)
    fun modelReady(): Boolean = modelFileReady() && mmprojFileReady()
    fun coreOk(): Boolean = LIB_OK && ABI_OK && SIMD_OK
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
                File(dst.absolutePath + ".len").delete() // метка прежней автозагрузки больше не указ
                ok = tmp.renameTo(dst)
            } catch (e: Exception) {
                ok = false
            } finally {
                if (!ok) tmp.delete()
            }
            ok
        }

    /**
     * Скачивает файл модели по ссылке (только http/https), возобновляемо:
     * полуфайл остаётся на диске при обрыве, отмене, закрытии приложения или
     * перезагрузке телефона, и следующий вызов продолжает с того же места
     * (заголовок Range). Отменяется отменой корутины вызывающего.
     */
    suspend fun downloadResumable(url: String, asMmproj: Boolean, onProgress: (Long, Long) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val dst = if (asMmproj) mmprojFile else modelFile
            val tmp = File(dst.absolutePath + ".download")
            val have = tmp.length()
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
                conn.connect()
                val code = conn.responseCode
                if (code == 416 && have > 0) {
                    // полуфайл уже не совпадает с тем, что умеет сервер — начинаем заново
                    conn.disconnect()
                    tmp.delete()
                    return@withContext downloadResumable(url, asMmproj, onProgress)
                }
                if (code != 200 && code != 206) {
                    conn.disconnect()
                    return@withContext false
                }
                val append = code == 206 && have > 0
                if (!append) tmp.delete()
                val total = if (append) {
                    conn.getHeaderField("Content-Range")?.substringAfterLast('/', "")?.toLongOrNull()
                        ?: (have + conn.contentLengthLong)
                } else conn.contentLengthLong
                var done = if (append) have else 0L
                conn.inputStream.use { src ->
                    FileOutputStream(tmp, append).use { out ->
                        val buf = ByteArray(1 shl 16)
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
                // сервер закрыл поток раньше без ошибки — файл оборван,
                // оставляем полуфайл, докачка продолжится с того же места
                if (total > 0 && done != total) return@withContext false
                dst.delete()
                val renamed = tmp.renameTo(dst)
                if (renamed && total > 0) File(dst.absolutePath + ".len").writeText(total.toString())
                renamed
            } catch (e: CancellationException) {
                throw e // полуфайл сохраняем — скачивание продолжится позже
            } catch (e: Exception) {
                false // полуфайл сохраняем ради возобновления; мусор сотрёт проверка размера
            }
        }

    private fun querySize(uri: Uri): Long = try {
        appContext.contentResolver
            .query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
    } catch (e: Exception) {
        -1L
    }

    /** Человекочитаемая причина последней неудачи (для показа в интерфейсе). */
    var lastError: String? = null
        private set
    var initError: String? = null
        private set

    /** Ход распознавания: этап 0 нет | 1 обработка снимка | 2 чтение фото и генерация. */
    data class Progress(val phase: Int = 0, val a: Int = 0, val b: Int = 0)
    val progress = MutableStateFlow(Progress())

    /**
     * Диагностика последнего прогона: где именно уходят секунды этапа
     * «Обрабатываем снимок» (чтение фото / vision-кодировщик / предзаполнение LLM)
     * и скорость генерации. Показывается под результатом — чтобы мерить скорость
     * без adb.
     */
    var lastStats: String? = null
        private set

    private val busyFlag = AtomicBoolean(false)
    fun isBusy(): Boolean = busyFlag.get()

    suspend fun load(): Boolean = withContext(Dispatchers.IO) {
        if (handle != 0L) return@withContext true
        if (!modelReady()) {
            initError = "файлы модели ещё не скачаны на телефон"
            return@withContext false
        }
        // Эксперимент сборки 34: потолок потоков 4→8. Прежний потолок выводился
        // с эталонного Snapdragon 8+ Gen 1, где кроме 4 быстрых ядер есть кластер
        // слабых A510 — лишние потоки попадали на них и тормозили барьеры слоёв.
        // Рабочий телефон — 8 Elite: все 8 ядер производительные Oryon
        // (два 4.32 + шесть 3.53 ГГц), кластера «слабых» нет вовсе; а кодировщик
        // снимка (43 с из 79, FA tiled-NEON) и предзаполнение — чистый
        // вычислительный batch, он должен масштабиться почти до 2×. Если генерация
        // просядет — разделим: decode 4, batch 8. Журнал различит прогоны по «нитей=8».
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        handle = nativeInit(modelFile.absolutePath, mmprojFile.absolutePath, threads)
        initError = if (handle == 0L) runCatching { nativeInitError() }.getOrNull() else null
        handle != 0L
    }

    /**
     * Выгрузка из ОЗУ. Ждёт, пока распознавание полностью не завершится
     * (нативная выгрузка тоже ждёт busy), и делает это вне главной нити,
     * чтобы интерфейс не зависал.
     */
    suspend fun unload() = withContext(Dispatchers.IO) {
        while (!busyFlag.compareAndSet(false, true)) delay(100)
        try {
            if (handle != 0L) {
                nativeUnload(handle)
                handle = 0L
            }
            progress.value = Progress()
        } finally {
            busyFlag.set(false)
        }
    }

    fun cancel() {
        if (handle != 0L) nativeCancel(handle)
    }

    /**
     * Текст распознавания; null — ошибка или отмена (причина в [lastError]).
     * [imageMaxTokens] — целевой лимит визуальных токенов этого типа фото
     * (IMAGE_TOKENS_*): чем меньше, тем быстрее этап «Обрабатываем снимок».
     * [nPredict] — потолок генерации (N_PREDICT_SHORT/N_PREDICT_FULL):
     * «кратко» короткий ответ, «подробно» — полный текст, до минут ожидания.
     */
    suspend fun recognize(
        image: File,
        prompt: String,
        imageMaxTokens: Int,
        nPredict: Int = N_PREDICT_SHORT,
        nStrips: Int = 1,
    ): String? = withContext(Dispatchers.IO) {
        if (handle == 0L) {
            lastError = "модель не загружена в память телефона"
            return@withContext null
        }
        if (!busyFlag.compareAndSet(false, true)) {
            lastError = "предыдущее распознавание ещё останавливается — подожди несколько секунд"
            return@withContext null
        }
        lastError = null
        lastStats = null
        progress.value = Progress()
        // опрос хода распознавания из натива, пока идёт blocking-вызов
        val poll = launch {
            while (true) {
                val v = nativeProgress(handle)
                progress.value = Progress(
                    ((v ushr 42) and 3L).toInt(),
                    ((v ushr 21) and 0x1FFFFFL).toInt(),
                    (v and 0x1FFFFFL).toInt(),
                )
                delay(300)
            }
        }
        val bytes = try {
            // потолок ответа задаёт режим: N_PREDICT_SHORT («кратко», ответ
            // укладывается) или N_PREDICT_FULL («подробно», полный текст листа);
            // в native цикл и так проверяет отмену на каждом токене
            nativeRecognize(handle, image.absolutePath, prompt, nPredict, imageMaxTokens, nStrips)
        } finally {
            poll.cancel()
            runCatching { poll.join() } // опросчик должен точно завершиться до выгрузки модели
            busyFlag.set(false)
        }
        // замеры читаем и при отмене/ошибке: часто именно они и есть интересное
        runCatching { nativeStats(handle) }.getOrNull()?.let { lastStats = formatStats(it) }
        if (bytes == null) {
            lastError = runCatching { nativeLastError(handle) }.getOrNull()?.takeIf { it.isNotEmpty() }
                ?: "ошибка или отмена"
            return@withContext null
        }
        String(bytes, Charsets.UTF_8).trim().ifEmpty { null }
    }

    /** Компактная строка замеров: секунды по этапам, число токенов, скорость генерации. */
    private fun formatStats(s: LongArray): String {
        fun sec(ms: Long) = String.format(java.util.Locale.US, "%.1f", ms / 1000.0)
        val rate = if (s[4] > 0 && s[7] > 0) (s[7] * 1000.0 / s[4]).toInt() else 0
        val textTok = (s[6] - s[5]).coerceAtLeast(0)
        return "замеры: всего ${sec(s[0])} с · фото и токенизация ${sec(s[1])} с · " +
            "кодировщик снимка ${sec(s[2])} с · предзаполнение промпта ${sec(s[3])} с " +
            "(${s[5]} визуальных + ${textTok} текстовых токенов) · " +
            "ответ ${sec(s[4])} с (${s[7]} ток." + (if (rate > 0) ", $rate ток/с)" else ")")
    }

    /** Журнал движка: выбор ускоряющих ядер, предупреждения llama/ggml и метки этапов.
     * Если приложение падало — в начало добавляем стек из CrashLog (его чинить
     * нужно именно по нему: runCatching не спасает от нативного вылета процесса).
     * Надёжнее кольцевого буфера в памяти его дисковая копия (engine.log): она
     * переживает нативный вылет, поэтому после краха журнал снимаем именно с неё. */
    fun engineLog(): String = engineLogBody(take = 13_000)

    private fun engineLogBody(take: Int): String {
        val crash = runCatching {
            val f = CrashLog.fileFor(appContext)
            if (f.exists()) "─── СБОЙ ПРИЛОЖЕНИЯ (хвост) ───\n" + f.readText().takeLast(minOf(take, 2000)) + "\n"
            else ""
        }.getOrDefault("")
        val disk = runCatching {
            val f = File(aiDir, "engine.log")
            // растущий файл читаем с конца: в буфер обмена и в одно сообщение чата
            // влезает не всё (40 тыс. знаков сообщение обрывается), а важен именно
            // хвост — последние события перед вылетом: упаковка mmproj и метка краха
            if (f.exists()) "─── ЖУРНАЛ ДВИЖКА (копии с диска, запуски подряд" +
                (if (take == Int.MAX_VALUE) ", целиком" else ", хвост") + ") ───\n" +
                f.readText().takeLast(take) + "\n"
            else ""
        }.getOrDefault("")
        return crash + if (disk.isNotEmpty()) disk
        else runCatching { nativeEngineLog() }.getOrDefault("")
    }

    /** Сохраняет весь журнал движка в файл «Загрузки» телефона — по просьбе владельца:
     * буфер обмена режет хвост (40 тыс. знаков на сообщение), а разбирать вылеты нужно
     * по полному файлу. Android 10+ пишет через MediaStore без разрешений; на старых —
     * в собственную папку «Загрузки» приложения (разрешение на память не просим никогда).
     * Возвращает понятное сообщение, куда лёг файл (или почему не вышло). */
    fun saveEngineLogFile(): String = try {
        val name = "naryadfoto-zhurnal-" +
            java.text.SimpleDateFormat("dd-MM-yyyy_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".txt"
        val bytes = engineLogBody(Int.MAX_VALUE).toByteArray()
        if (Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val uri = appContext.contentResolver
                .insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("телефон не дал файл в «Загрузках»")
            (appContext.contentResolver.openOutputStream(uri)
                ?: error("файл не открылся на запись")).use { it.write(bytes) }
            "Журнал сохранён в «Загрузки», файл $name"
        } else {
            val dir = appContext.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: aiDir
            val f = File(dir, name)
            f.writeBytes(bytes)
            "Журнал сохранён во «Загрузки» приложения: ${f.absolutePath}"
        }
    } catch (e: Exception) {
        "Не удалось сохранить журнал: ${e.message}"
    }

    /** Выгружает весь журнал движка в ящик на ПК разработчика (туннель aica,
     * путь с токеном). Только по явной кнопке; разрешение INTERNET уже есть —
     * скачивание модели (§7 SPEC). За окно — журнал движка, ни фото, ни тексты
     * нарядов. Ответ — понятная строка для кнопки. */
    suspend fun uploadEngineLog(): String = withContext(Dispatchers.IO) {
        try {
            val bytes = engineLogBody(Int.MAX_VALUE).toByteArray()
            val name = "naryadfoto-zhurnal-" +
                java.text.SimpleDateFormat("dd-MM-yyyy_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".txt"
            val boundary = "nrf-" + java.util.UUID.randomUUID().toString().replace("-", "")
            val conn = URL(AICA_UPLOAD_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.outputStream.use { os ->
                os.write(("--$boundary\r\nContent-Disposition: form-data; name=\"report\"; " +
                    "filename=\"$name\"\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n")
                    .toByteArray(java.nio.charset.StandardCharsets.US_ASCII))
                os.write(bytes)
                os.write("\r\n--$boundary--\r\n".toByteArray(java.nio.charset.StandardCharsets.US_ASCII))
            }
            when (val code = conn.responseCode) {
                200 -> "Журнал отправлен в ящик на ПК ✓"
                404 -> "ящик не узнал путь — токен в сборке и на ПК должны совпадать"
                else -> "ящик ответил кодом $code — запасной путь: файл из «Загрузок»"
            }
        } catch (e: Exception) {
            "отправка не вышла: ${e.message ?: e.javaClass.simpleName} — запасной путь: файл из «Загрузок»"
        }
    }

    external fun nativeInit(modelPath: String, mmprojPath: String, nThreads: Int): Long
    external fun nativeStats(handle: Long): LongArray?
    external fun nativeRecognize(handle: Long, imagePath: String, prompt: String, nPredict: Int, imageMaxTokens: Int, nStrips: Int): ByteArray?
    external fun nativeCancel(handle: Long)
    external fun nativeUnload(handle: Long)
    external fun nativeProgress(handle: Long): Long
    external fun nativeLastError(handle: Long): String?
    external fun nativeInitError(): String?
    external fun nativeEngineLog(): String
    external fun nativeSetPaths(dir: String)
}
