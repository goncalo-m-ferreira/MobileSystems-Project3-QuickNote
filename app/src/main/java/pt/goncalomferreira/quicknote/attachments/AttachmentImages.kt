package pt.goncalomferreira.quicknote.attachments

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.ResponseBody
import pt.goncalomferreira.quicknote.network.ApiService
import java.io.File
import java.io.IOException

private const val MAX_PHOTO_BYTES = 5 * 1024 * 1024L
private const val PREPARED_DIMENSION = 1024
internal const val MAX_GALLERY_SOURCE_BYTES = 25 * 1024 * 1024L

internal class InvalidAttachmentImage : IOException("The source is not a decodable image.")
internal class GallerySourceTooLarge : IOException("The gallery source exceeds 25 MiB.")

internal fun prepareCameraPhoto(source: File, destination: File) {
    preparePhoto(source, destination, flattenTransparency = false)
}

internal suspend fun prepareGalleryPhoto(source: GalleryImageSource, destination: File, cacheDir: File) {
    val context = currentCoroutineContext()
    runInterruptible(Dispatchers.IO) {
        val copy = File.createTempFile("gallery-source-", ".tmp", cacheDir)
        try {
            val stream = source.openStream() ?: throw IOException("Could not open the gallery source.")
            stream.use { input ->
                copy.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var size = 0L
                    while (true) {
                        context.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        size += read
                        if (size > MAX_GALLERY_SOURCE_BYTES) throw GallerySourceTooLarge()
                        output.write(buffer, 0, read)
                    }
                    if (size == 0L) throw InvalidAttachmentImage()
                }
            }
            context.ensureActive()
            preparePhoto(copy, destination, flattenTransparency = true)
        } finally {
            copy.delete()
        }
    }
}

private fun preparePhoto(source: File, destination: File, flattenTransparency: Boolean) {
    val bitmap = decodeAttachment(source, PREPARED_DIMENSION) ?: throw InvalidAttachmentImage()
    var prepared = bitmap
    try {
        if (flattenTransparency && bitmap.hasAlpha()) {
            prepared = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            Canvas(prepared).apply {
                drawColor(Color.WHITE)
                drawBitmap(bitmap, 0f, 0f, null)
            }
        }
        destination.outputStream().use { output ->
            if (!prepared.compress(Bitmap.CompressFormat.JPEG, 80, output)) {
                throw IOException("Could not encode the photo.")
            }
        }
        if (destination.length() !in 1..MAX_PHOTO_BYTES) throw IOException("Invalid prepared photo size.")
    } finally {
        if (prepared !== bitmap) prepared.recycle()
        bitmap.recycle()
    }
}

internal fun decodeAttachment(
    file: File,
    dimension: Int,
    maxDecodedDimension: Int = 2 * dimension - 1
): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sample = 1
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    while (longest / sample > maxDecodedDimension) sample *= 2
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
    return decodeStreamedAttachment(body, cacheDir, dimension)
}

internal suspend fun decodeStreamedAttachment(
    body: ResponseBody,
    cacheDir: File,
    dimension: Int,
    maxDecodedDimension: Int = 2 * dimension - 1
): Bitmap? {
    val context = currentCoroutineContext()
    return try {
        runInterruptible(Dispatchers.IO) {
            val file = File.createTempFile("note-attachment-image-", ".tmp", cacheDir)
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
                decodeAttachment(file, dimension, maxDecodedDimension)
            } finally {
                file.delete()
            }
        }
    } finally {
        withContext(NonCancellable + Dispatchers.IO) { body.close() }
    }
}
