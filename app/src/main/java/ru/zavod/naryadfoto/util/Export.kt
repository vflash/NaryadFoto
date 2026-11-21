package ru.zavod.naryadfoto.util

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import ru.zavod.naryadfoto.data.Naryad
import ru.zavod.naryadfoto.data.Photo
import ru.zavod.naryadfoto.data.PhotoKind
import ru.zavod.naryadfoto.data.PhotoRepo
import ru.zavod.naryadfoto.data.Zanie
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Упаковка наряда/задания в ZIP и отправка через системный диалог. */
object Export {

    /** Формат восстанавливаемого архива задания (SPEC §5.9). */
    const val FORMAT_ZANIE = "naryadfoto-zanie"
    const val FORMAT_VERSION = 1

    private fun safeName(s: String, fallback: String): String =
        s.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
            .joinToString("").ifBlank { fallback }

    /**
     * Задание → ZIP формата `naryadfoto-zanie` v1: manifest.json (машиночитаемая
     * мета для восстановления на другом устройстве) + описание.txt (для человека
     * без приложения) + основные фото по папкам нарядов. Миниатюры не кладём —
     * их генерирует приём.
     */
    fun buildTaskZip(
        context: Context,
        repo: PhotoRepo,
        zanie: Zanie,
        naryads: List<Naryad>,
        photosByNaryad: Map<Long, List<Photo>>,
        appVersion: String,
    ): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val zip = File(dir, "zanie_${safeName(zanie.title, "zanie")}.zip")

        // Один проход: и манифест, и описание, и файлы опираются на один список
        // (папка и имя записи не могут разойтись).
        data class Item(val naryad: Naryad, val folder: String, val photos: List<Pair<Photo, String>>)
        val items = naryads.mapIndexed { idx, n ->
            val folder = "наряд_" + String.format(Locale.ROOT, "%02d", idx + 1) +
                "_" + safeName(n.number, "naryad")
            var sheets = 0
            var results = 0
            val photos = photosByNaryad[n.id].orEmpty().map { p ->
                val (part, num) = when (p.kind) {
                    PhotoKind.SHEET -> { sheets++; "листы" to sheets }
                    else -> { results++; "результаты" to results }
                }
                p to "$folder/$part/" + String.format(Locale.ROOT, "%02d", num) + ".jpg"
            }
            Item(n, folder, photos)
        }

        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            val df = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault())

            val manifest = JSONObject()
            manifest.put("format", FORMAT_ZANIE)
            manifest.put("version", FORMAT_VERSION)
            manifest.put("appVersion", appVersion)
            manifest.put("exportedAt", System.currentTimeMillis())
            val zJson = JSONObject()
            zJson.put("title", zanie.title)
            zanie.description?.let { zJson.put("description", it) }
            zJson.put("createdAt", zanie.createdAt)

            val sb = StringBuilder()
            sb.appendLine("ЗАДАНИЕ: ${zanie.title}")
            zanie.description?.let { sb.appendLine("Описание: $it") }
            sb.appendLine("Создано: ${df.format(zanie.createdAt)}")
            sb.appendLine("Архив формата $FORMAT_ZANIE v1 — принимается приложением")
            sb.appendLine("«НарядФото»: список заданий → «Принять задание» → выбрать этот файл.")
            sb.appendLine()

            val nArr = JSONArray()
            items.forEach { item ->
                val nJson = JSONObject()
                nJson.put("number", item.naryad.number)
                item.naryad.name?.let { nJson.put("name", it) }
                item.naryad.note?.let { nJson.put("note", it) }
                nJson.put("createdAt", item.naryad.createdAt)
                val pArr = JSONArray()
                sb.appendLine("НАРЯД ${item.naryad.number} — папка «${item.folder}»")
                item.naryad.name?.let { sb.appendLine("Объект/оборудование: $it") }
                item.naryad.note?.let { sb.appendLine("Примечание: $it") }
                sb.appendLine("Создан: ${df.format(item.naryad.createdAt)}")
                item.photos.forEach { (p, entry) ->
                    val pJson = JSONObject()
                    pJson.put("kind", if (p.kind == PhotoKind.SHEET) "sheet" else "result")
                    p.label?.let { pJson.put("label", it) }
                    pJson.put("capturedAt", p.capturedAt)
                    pJson.put("file", entry)
                    pArr.put(pJson)
                    sb.appendLine("  $entry | ${p.label ?: ""} | снято ${df.format(p.capturedAt)}")
                }
                nJson.put("photos", pArr)
                nArr.put(nJson)
                sb.appendLine()
            }
            zJson.put("naryady", nArr)
            manifest.put("zanie", zJson)

            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
            z.closeEntry()

            z.putNextEntry(ZipEntry("описание.txt"))
            z.write(sb.toString().toByteArray(Charsets.UTF_8))
            z.closeEntry()

            items.forEach { item ->
                item.photos.forEach { (p, entry) ->
                    val f = repo.fileOf(p)
                    if (!f.exists()) return@forEach // пропавший файл: манифест честнее молчать не будет — приём сочтёт фото пропущенным
                    z.putNextEntry(ZipEntry(entry))
                    f.inputStream().use { it.copyTo(z) }
                    z.closeEntry()
                }
            }
        }
        return zip
    }

    /** Наряд → ZIP (листы + результаты + описание) — человекочитаемый, SPEC §5.8. */
    fun buildZip(context: Context, repo: PhotoRepo, naryad: Naryad, zanie: Zanie?, photos: List<Photo>): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val safeNum = safeName(naryad.number, "naryad")
        val zip = File(dir, "naryad_${safeNum}.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            val df = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault())
            val sb = StringBuilder()
            if (zanie != null) {
                sb.appendLine("ЗАДАНИЕ: ${zanie.title}")
                zanie.description?.let { sb.appendLine("Описание: $it") }
                sb.appendLine()
            }
            sb.appendLine("НАРЯД ${naryad.number}")
            naryad.name?.let { sb.appendLine("Объект/оборудование: $it") }
            naryad.note?.let { sb.appendLine("Примечание: $it") }
            sb.appendLine("Создан: ${df.format(naryad.createdAt)}")
            sb.appendLine()
            var sheets = 0
            var results = 0
            // Записи и описание нумеруются одинаково (в прежней версии результаты
            // в описании нумеровались с 1, а в архиве продолжали нумерацию листов)
            val entries = photos.map { p ->
                val entry = when (p.kind) {
                    PhotoKind.SHEET -> { sheets++; "листы/" + String.format(Locale.ROOT, "%02d", sheets) }
                    else -> { results++; "результаты/" + String.format(Locale.ROOT, "%02d", results) }
                }
                sb.appendLine("$entry.jpg | ${p.label ?: ""} | снято ${df.format(p.capturedAt)}")
                p to entry + ".jpg"
            }
            z.putNextEntry(ZipEntry("описание.txt"))
            z.write(sb.toString().toByteArray(Charsets.UTF_8))
            z.closeEntry()

            entries.forEach { (p, name) ->
                val f = repo.fileOf(p)
                if (!f.exists()) return@forEach
                z.putNextEntry(ZipEntry(name))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        return zip
    }

    fun shareZip(context: Context, zip: File, title: String = "Отправить наряд") {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", zip)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, title))
    }
}
