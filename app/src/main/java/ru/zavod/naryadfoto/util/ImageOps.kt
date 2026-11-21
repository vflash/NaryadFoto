package ru.zavod.naryadfoto.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

object ImageOps {
    // 4096: родное разрешение камеры телефона (12 МП = 4032×3024) сохраняется
    // целиком — снимок не урезается до 2048, как было в ИИ-эпохе (модель
    // видела только 2048 и этого хватало; теперь качество нужно пользователю)
    private const val MAX_EDGE = 4096
    private const val THUMB_EDGE = 480

    /**
     * Принимает JPEG с камеры или изображение из галереи/файла (JPEG, PNG, HEIC),
     * возвращает (основной bitmap ~4096px, превью ~480px) уже без EXIF-поворота.
     */
    fun processImage(bytes: ByteArray): Pair<Bitmap, Bitmap> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val viaFactory = bounds.outWidth > 0 && bounds.outHeight > 0

        var usedDecoder = false
        val decoded: Bitmap = if (viaFactory) {
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_EDGE * 2) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: decodeWithDecoder(bytes).also { if (it != null) usedDecoder = true }
                ?: throw IllegalStateException("Не удалось декодировать изображение")
        } else {
            decodeWithDecoder(bytes)
                ?: throw IllegalStateException("Неподдерживаемый формат изображения")
        }

        // ImageDecoder сам применяет EXIF-поворот, BitmapFactory — нет
        val rotated = if (usedDecoder) decoded else applyExif(decoded, readOrientation(bytes))
        val main = scaleTo(rotated, MAX_EDGE)
        if (main !== rotated) rotated.recycle()
        val thumb = scaleTo(main, THUMB_EDGE)
        return main to thumb
    }

    private fun decodeWithDecoder(bytes: ByteArray): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
        } catch (e: Exception) {
            null
        }
    }

    private fun readOrientation(bytes: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (e: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun applyExif(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> { m.postRotate(180f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
        }
        if (m.isIdentity) return src
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true).also {
            if (it !== src) src.recycle()
        }
    }

    fun scaleTo(src: Bitmap, maxEdge: Int): Bitmap {
        val max = maxOf(src.width, src.height)
        if (max <= maxEdge) return src
        val k = maxEdge.toFloat() / max
        return Bitmap.createScaledBitmap(
            src,
            (src.width * k).toInt().coerceAtLeast(1),
            (src.height * k).toInt().coerceAtLeast(1),
            true,
        )
    }
}
