package ru.zavod.naryadfoto.util

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import ru.zavod.naryadfoto.data.AppDao
import ru.zavod.naryadfoto.data.Naryad
import ru.zavod.naryadfoto.data.PhotoKind
import ru.zavod.naryadfoto.data.PhotoRepo
import ru.zavod.naryadfoto.data.Zanie
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Итог приёма архива задания. */
data class ImportResult(val zanieId: Long, val naryadCount: Int, val photoCount: Int, val skippedPhotos: Int)

/** Приём архива формата `naryadfoto-zanie` v1 (SPEC §5.9). */
object Import {

    class ImportException(message: String) : Exception(message)

    /**
     * Принимает выбранный пользователем .zip: всегда создаёт НОВОЕ задание
     * (слияния нет), времена/подписи/номера оригинала сохраняются, файлы фото
     * получают новые уникальные имена. Битый архив — исключение ДО первой
     * записи в БД; нечитаемое/пропавшее фото пропускается со счётчиком.
     */
    suspend fun importZanieZip(context: Context, dao: AppDao, repo: PhotoRepo, uri: Uri): ImportResult =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "imports").apply { mkdirs() }
            val incoming = File(dir, "in_${UUID.randomUUID()}.zip")
            try {
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    incoming.outputStream().use { out -> inp.copyTo(out) }
                } ?: throw ImportException("не удалось прочитать выбранный файл")

                ZipFile(incoming).use { zip ->
                    val manifestEntry = zip.getEntry("manifest.json")
                        ?: throw ImportException("в архиве нет manifest.json — это не архив задания НарядФото")
                    val manifest = try {
                        JSONObject(zip.getInputStream(manifestEntry).bufferedReader().use { it.readText() })
                    } catch (e: Exception) {
                        throw ImportException("manifest.json не читается — архив повреждён")
                    }
                    if (manifest.optString("format") != Export.FORMAT_ZANIE ||
                        manifest.optInt("version") != Export.FORMAT_VERSION
                    ) {
                        throw ImportException("неизвестный формат архива (ожидается ${Export.FORMAT_ZANIE} v${Export.FORMAT_VERSION})")
                    }
                    val zJson = manifest.optJSONObject("zanie")
                        ?: throw ImportException("в архиве нет данных задания")
                    val nArr = zJson.optJSONArray("naryady") ?: JSONArray()
                    if (nArr.length() == 0) throw ImportException("в архиве нет нарядов — принимать нечего")

                    val zanieId = dao.insertZanie(
                        Zanie(
                            title = zJson.optString("title").ifBlank { "Задание" },
                            description = zJson.optString("description").ifBlank { null },
                            createdAt = zJson.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                    var photoCount = 0
                    var skipped = 0
                    for (i in 0 until nArr.length()) {
                        val nJson = nArr.optJSONObject(i) ?: continue
                        val naryadId = dao.insertNaryad(
                            Naryad(
                                zanieId = zanieId,
                                number = nJson.optString("number").ifBlank { (i + 1).toString() },
                                name = nJson.optString("name").ifBlank { null },
                                note = nJson.optString("note").ifBlank { null },
                                createdAt = nJson.optLong("createdAt", System.currentTimeMillis()),
                            )
                        )
                        val pArr = nJson.optJSONArray("photos") ?: JSONArray()
                        for (j in 0 until pArr.length()) {
                            val pJson = pArr.optJSONObject(j) ?: continue
                            val entryName = pJson.optString("file")
                            val entry = if (entryName.isNotBlank()) zip.getEntry(entryName) else null
                            if (entry == null) {
                                skipped++
                                continue
                            }
                            val bytes = zip.getInputStream(entry).use { it.readBytes() }
                            val kind = if (pJson.optString("kind") == "result") PhotoKind.RESULT else PhotoKind.SHEET
                            val photo = repo.importPhoto(
                                naryadId,
                                kind,
                                pJson.optString("label").ifBlank { null },
                                pJson.optLong("capturedAt", System.currentTimeMillis()),
                                bytes,
                            )
                            if (photo != null) photoCount++ else skipped++
                        }
                    }
                    ImportResult(zanieId, nArr.length(), photoCount, skipped)
                }
            } finally {
                incoming.delete()
            }
        }
}
