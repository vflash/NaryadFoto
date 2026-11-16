package ru.zavod.naryadfoto.util

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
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

/** Упаковка наряда в ZIP (листы + результаты + описание) и отправка через системный диалог. */
object Export {

    fun buildZip(context: Context, repo: PhotoRepo, naryad: Naryad, zanie: Zanie?, photos: List<Photo>): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val safeNum = naryad.number.map {
            if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_'
        }.joinToString("").ifBlank { "naryad" }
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
            photos.forEach { p ->
                val entry = when (p.kind) {
                    PhotoKind.SHEET -> { sheets++; "листы/" + String.format(Locale.ROOT, "%02d", sheets) }
                    else -> { results++; "результаты/" + String.format(Locale.ROOT, "%02d", results) }
                }
                sb.appendLine("$entry.jpg | ${p.label ?: ""} | снято ${df.format(p.capturedAt)}")
            }
            z.putNextEntry(ZipEntry("описание.txt"))
            z.write(sb.toString().toByteArray(Charsets.UTF_8))
            z.closeEntry()

            var j = 0
            photos.forEach { p ->
                val f = repo.fileOf(p)
                if (!f.exists()) return@forEach
                val folder = if (p.kind == PhotoKind.SHEET) "листы" else "результаты"
                j++
                val name = "$folder/" + String.format(Locale.ROOT, "%02d", j) + ".jpg"
                z.putNextEntry(ZipEntry(name))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        return zip
    }

    fun shareZip(context: Context, zip: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", zip)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Отправить наряд"))
    }
}
