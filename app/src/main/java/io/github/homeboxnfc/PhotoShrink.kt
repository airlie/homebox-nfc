package io.github.homeboxnfc

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.File

/**
 * Makes a camera photo smaller before it's uploaded: longest side at most [MAX_EDGE] pixels,
 * JPEG quality [QUALITY]. A typical 4000 px, 3–8 MB photo comes out around 300–600 KB.
 * The camera's rotation (stored in EXIF, which re-encoding drops) is applied to the pixels.
 */
object PhotoShrink {
    const val MAX_EDGE = 2000
    private const val QUALITY = 85

    /** Writes a smaller copy of [src] next to it and returns it, or null if it can't (use the original then). */
    fun shrink(src: File): File? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.path, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) {
            null
        } else {
            // Decode at the smallest power-of-two reduction that's still at least MAX_EDGE.
            var sample = 1
            while (longest / (sample * 2) >= MAX_EDGE) sample *= 2
            val decoded = BitmapFactory.decodeFile(src.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null
            val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(decoded.width, decoded.height))
            val matrix = Matrix().apply {
                postScale(scale, scale)
                postRotate(rotationOf(src))
            }
            val out = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            val dest = File(src.parentFile, src.nameWithoutExtension + "-small.jpg")
            dest.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }
            if (out !== decoded) out.recycle()
            decoded.recycle()
            dest.takeIf { it.length() > 0 }
        }
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }

    private fun rotationOf(file: File): Float = when (
        ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    ) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
}
