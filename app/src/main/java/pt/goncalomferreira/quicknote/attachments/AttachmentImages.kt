package pt.goncalomferreira.quicknote.attachments

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import pt.goncalomferreira.quicknote.network.ApiService
import java.io.File
import java.io.IOException

private const val MAX_PHOTO_BYTES = 5 * 1024 * 1024L
private const val CAMERA_DIMENSION = 1024

internal fun prepareCameraPhoto(source: File, destination: File) {
    val bitmap = decodeAttachment(source, CAMERA_DIMENSION) ?: throw IOException("Invalid camera photo.")
    try {
        destination.outputStream().use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 80, output)) {
                throw IOException("Could not encode the camera photo.")
            }
        }
        if (destination.length() !in 1..MAX_PHOTO_BYTES) throw IOException("Invalid prepared photo size.")
    } finally {
        bitmap.recycle()
    }
}

internal fun decodeAttachment(file: File, dimension: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sample = 1
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    while (longest / sample / 2 >= dimension) sample *= 2
    val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
        inSampleSize = sample
    }) ?: return null

    val orientation = try {
        ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: IOException) {
        ExifInterface.ORIENTATION_NORMAL
    }
    val matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(-90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
        }
        val scale = dimension.toFloat() / maxOf(bitmap.width, bitmap.height)
        if (scale < 1f) postScale(scale, scale)
    }
    if (matrix.isIdentity) return bitmap
    return try {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    } catch (error: RuntimeException) {
        bitmap.recycle()
        throw error
    }
}

internal suspend fun downloadAttachmentThumbnail(
    api: ApiService,
    token: String,
    noteId: Long,
    photoId: String,
    cacheDir: File,
    dimension: Int
): Bitmap? {
    val response = api.getNoteAttachment(token, noteId, photoId)
    response.errorBody()?.let { withContext(NonCancellable + Dispatchers.IO) { it.close() } }
    val body = response.body() ?: return null
    val context = currentCoroutineContext()
    return try {
        runInterruptible(Dispatchers.IO) {
            val file = File.createTempFile("note-thumbnail-", ".tmp", cacheDir)
            try {
                file.outputStream().use { output ->
                    val input = body.byteStream()
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var size = 0L
                    while (true) {
                        context.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        size += read
                        if (size > MAX_PHOTO_BYTES) return@runInterruptible null
                        output.write(buffer, 0, read)
                    }
                }
                decodeAttachment(file, dimension)
            } finally {
                file.delete()
            }
        }
    } finally {
        withContext(NonCancellable + Dispatchers.IO) { body.close() }
    }
}
