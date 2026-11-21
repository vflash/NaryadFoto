package ru.zavod.naryadfoto.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import ru.zavod.naryadfoto.util.ImageOps
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PhotoRepo(private val appContext: Context, private val dao: AppDao) {

    private fun dirFor(naryadId: Long): File =
        File(appContext.filesDir, "photos/naryad_$naryadId").apply { mkdirs() }

    /** Снимает/импортирует изображение, сжимает, сохраняет файлы и запись в БД. */
    suspend fun savePhoto(naryadId: Long, kind: PhotoKind, label: String?, imageBytes: ByteArray): Photo =
        withContext(Dispatchers.IO) {
            val dir = dirFor(naryadId)
            val (main, thumb) = ImageOps.processImage(imageBytes)
            val uid = UUID.randomUUID().toString().take(12)
            val fileName = "p_$uid.jpg"
            val thumbName = "t_$uid.jpg"
            // q90: визуально неотличимо от снимка камеры; 84 давал заметные
            // артефакты пересжатия на тексте нарядов при зуме
            File(dir, fileName).outputStream().use { main.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            File(dir, thumbName).outputStream().use { thumb.compress(Bitmap.CompressFormat.JPEG, 70, it) }
            if (main !== thumb) thumb.recycle()
            main.recycle()
            val id = dao.insertPhoto(
                Photo(naryadId = naryadId, kind = kind, label = label, fileName = fileName, thumbName = thumbName)
            )
            dao.getPhoto(id)!!
        }

    /**
     * Фото из архива задания (Import): основные байты пишутся как есть — без
     * пересжатия (в архиве уже q90, повторное сжатие деградировало бы качество),
     * миниатюра генерируется заново. Декодируемая картинка обязательна:
     * нечитаемое фото — null, ничего на диск и в БД не попадает.
     */
    suspend fun importPhoto(
        naryadId: Long,
        kind: PhotoKind,
        label: String?,
        capturedAt: Long,
        mainBytes: ByteArray,
    ): Photo? = withContext(Dispatchers.IO) {
        val decoded = BitmapFactory.decodeByteArray(mainBytes, 0, mainBytes.size)
            ?: return@withContext null
        try {
            val dir = dirFor(naryadId)
            val uid = UUID.randomUUID().toString().take(12)
            val fileName = "p_$uid.jpg"
            val thumbName = "t_$uid.jpg"
            File(dir, fileName).writeBytes(mainBytes)
            val t = ImageOps.scaleTo(decoded, 480)
            File(dir, thumbName).outputStream().use { t.compress(Bitmap.CompressFormat.JPEG, 70, it) }
            if (t !== decoded) t.recycle()
            val id = dao.insertPhoto(
                Photo(
                    naryadId = naryadId, kind = kind, label = label,
                    fileName = fileName, thumbName = thumbName, capturedAt = capturedAt,
                )
            )
            dao.getPhoto(id)!!
        } finally {
            decoded.recycle()
        }
    }

    /**
     * Поворот хранящегося фото на 90° по часовой: пиксели пересохраняются,
     * файлы получают новые имена (чтобы просмотрщик перезагрузил картинку).
     */
    suspend fun rotatePhoto(photo: Photo) = withContext(Dispatchers.IO) {
        val dir = dirFor(photo.naryadId)
        val src: Bitmap = BitmapFactory.decodeFile(File(dir, photo.fileName).absolutePath)
            ?: return@withContext
        val m = Matrix()
        m.postRotate(90f)
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (rotated !== src) src.recycle()
        val uid = UUID.randomUUID().toString().take(12)
        val newMain = "p_$uid.jpg"
        val newThumb = "t_$uid.jpg"
        File(dir, newMain).outputStream().use { rotated.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        val t = ImageOps.scaleTo(rotated, 480)
        File(dir, newThumb).outputStream().use { t.compress(Bitmap.CompressFormat.JPEG, 70, it) }
        if (t !== rotated) t.recycle()
        rotated.recycle()
        dao.updatePhoto(photo.copy(fileName = newMain, thumbName = newThumb))
        File(dir, photo.fileName).delete()
        File(dir, photo.thumbName).delete()
    }

    suspend fun deletePhoto(photo: Photo) = withContext(Dispatchers.IO) {
        val dir = dirFor(photo.naryadId)
        File(dir, photo.fileName).delete()
        File(dir, photo.thumbName).delete()
        dao.deletePhoto(photo)
    }

    suspend fun deleteNaryad(naryad: Naryad) = withContext(Dispatchers.IO) {
        dirFor(naryad.id).deleteRecursively()
        dao.deleteNaryad(naryad)
    }

    suspend fun deleteZanie(zanie: Zanie) = withContext(Dispatchers.IO) {
        for (naryadId in dao.getNaryadIds(zanie.id)) dirFor(naryadId).deleteRecursively()
        dao.deleteZanie(zanie)
    }

    fun fileOf(photo: Photo): File = File(dirFor(photo.naryadId), photo.fileName)

    fun thumbOf(photo: Photo): File = File(dirFor(photo.naryadId), photo.thumbName)
}
