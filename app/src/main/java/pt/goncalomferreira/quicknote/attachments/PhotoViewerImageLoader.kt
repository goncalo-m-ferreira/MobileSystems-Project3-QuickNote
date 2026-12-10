package pt.goncalomferreira.quicknote.attachments

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import pt.goncalomferreira.quicknote.network.ApiService
import java.io.File
import java.io.IOException

private const val DISPLAY_DIMENSION = 2048
private const val MAX_DECODED_DIMENSION = 2560

internal sealed interface PhotoViewerImageResult {
    data class Loaded(val bitmap: Bitmap) : PhotoViewerImageResult
    data class Failed(val error: PhotoViewerError) : PhotoViewerImageResult
}

internal class PhotoViewerImageLoader(private val api: ApiService, private val cacheDir: File) {
    suspend fun load(source: PhotoViewerSource, noteId: Long?, token: String): PhotoViewerImageResult =
        when (source) {
            is PhotoViewerSource.Pending -> loadPending(source.file)
            is PhotoViewerSource.Remote -> if (noteId == null) {
                PhotoViewerImageResult.Failed(PhotoViewerError.SESSION_UNAVAILABLE)
            } else {
                loadRemote(noteId, source.photoId, token)
            }
        }

    private suspend fun loadPending(file: File): PhotoViewerImageResult {
        return try {
            runInterruptible(Dispatchers.IO) {
                if (!file.isFile) return@runInterruptible PhotoViewerImageResult.Failed(PhotoViewerError.MISSING_PHOTO)
                decoded(decodeAttachment(file, DISPLAY_DIMENSION, MAX_DECODED_DIMENSION))
            }
        } catch (_: IOException) {
            PhotoViewerImageResult.Failed(PhotoViewerError.MISSING_PHOTO)
        } catch (error: CancellationException) {
            throw error
        } catch (_: RuntimeException) {
            PhotoViewerImageResult.Failed(PhotoViewerError.INVALID_IMAGE)
        }
    }

    private suspend fun loadRemote(noteId: Long, photoId: String, token: String): PhotoViewerImageResult {
        return try {
            coroutineScope {
                val call = api.openNoteAttachment(token, noteId, photoId)
                // Keep cancellation attached to the socket after the response headers arrive.
                val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        call.cancel()
                    }
                }
                try {
                    withContext(Dispatchers.IO) {
                        val response = call.execute()
                        response.errorBody()?.close()
                        if (!response.isSuccessful) {
                            return@withContext PhotoViewerImageResult.Failed(when (response.code()) {
                                401, 403 -> PhotoViewerError.AUTHENTICATION
                                404 -> PhotoViewerError.MISSING_PHOTO
                                else -> PhotoViewerError.DOWNLOAD_FAILED
                            })
                        }
                        val body = response.body()
                            ?: return@withContext PhotoViewerImageResult.Failed(PhotoViewerError.INVALID_IMAGE)
                        decoded(decodeStreamedAttachment(body, cacheDir, DISPLAY_DIMENSION, MAX_DECODED_DIMENSION))
                    }
                } finally {
                    cancellation.cancel()
                }
            }
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            PhotoViewerImageResult.Failed(PhotoViewerError.DOWNLOAD_FAILED)
        } catch (error: CancellationException) {
            throw error
        } catch (_: RuntimeException) {
            PhotoViewerImageResult.Failed(PhotoViewerError.INVALID_IMAGE)
        }
    }

    private fun decoded(bitmap: Bitmap?): PhotoViewerImageResult =
        if (bitmap == null) PhotoViewerImageResult.Failed(PhotoViewerError.INVALID_IMAGE)
        else PhotoViewerImageResult.Loaded(bitmap)
}
