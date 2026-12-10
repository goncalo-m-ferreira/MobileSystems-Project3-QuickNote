package pt.goncalomferreira.quicknote.attachments

import androidx.lifecycle.ViewModel
import com.google.gson.JsonParseException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okio.BufferedSink
import pt.goncalomferreira.quicknote.network.ApiService
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private const val MAX_ATTACHMENTS = 10
private const val MAX_PHOTO_BYTES = 5 * 1024 * 1024L
private val supportedMimeTypes = mapOf(
    "image/jpeg" to "jpg",
    "image/png" to "png",
    "image/webp" to "webp"
)
private val busyProblem = AttachmentProblem(AttachmentProblemKind.BUSY)

class NoteAttachmentViewModel(
    private val api: ApiService,
    cacheDir: File,
    internal val ownerEmail: String,
    remoteNoteId: Long? = null
) : ViewModel() {
    init {
        require(ownerEmail.isNotBlank()) { "An attachment session needs an account." }
        require(remoteNoteId == null || remoteNoteId > 0) { "A valid remote note ID is required." }
    }

    internal val sessionId = UUID.randomUUID().toString()
    private val directory = File(cacheDir, "note-attachments-$sessionId")
    private val operation = Mutex()
    private val mutableState = MutableStateFlow(AttachmentState(remoteNoteId))
    val state = mutableState.asStateFlow()

    @Volatile
    private var cleared = false
    internal val isSessionActive: Boolean get() = !cleared

    suspend fun bindRemoteNote(noteId: Long) = edit {
        require(noteId > 0) { "A valid remote note ID is required." }
        val current = state.value
        check(current.remoteNoteId == null || current.remoteNoteId == noteId) {
            "This attachment session is already bound to another note."
        }
        mutableState.value = current.copy(remoteNoteId = noteId)
    }

    suspend fun loadRemoteAttachments(currentOwnerEmail: String, token: String): AttachmentProblem? =
        exclusive({ busyProblem }) {
            requestProblem(currentOwnerEmail, token)?.let { return@exclusive it }
            refresh(token, checkNotNull(state.value.remoteNoteId))
        }

    suspend fun addPendingAttachment(source: File, mimeType: String): PendingAttachment = edit {
        val current = state.value
        check(current.remoteNoteId == null || current.metadataLoaded) { "Load the note's attachments first." }
        check(current.effectiveCount < MAX_ATTACHMENTS) { "A note can have at most ten photos." }
        require(mimeType in supportedMimeTypes) { "Use a JPEG, PNG or WebP photo." }

        val id = UUID.randomUUID().toString()
        val staged = File(directory, "$id.${supportedMimeTypes.getValue(mimeType)}")
        try {
            withContext(Dispatchers.IO) {
                stageFile(source, staged)
                require(matchesMimeType(staged, mimeType)) { "The photo does not match its MIME type." }
            }
            check(!cleared) { "The attachment session has ended." }
            val pending = PendingAttachment(id, staged, mimeType)
            mutableState.value = current.copy(pendingUploads = current.pendingUploads + pending)
            pending
        } finally {
            if (state.value.pendingUploads.none { it.localId == id }) staged.delete()
        }
    }

    /** Call only after the user reviews the remote list and accepts the risk of a duplicate. */
    suspend fun approveUncertainUploadRetry(
        localId: String,
        currentOwnerEmail: String,
        token: String
    ): AttachmentProblem? = exclusive({ busyProblem }) {
        requestProblem(currentOwnerEmail, token)?.let { return@exclusive it }
        val pending = state.value.pendingUploads.find { it.localId == localId }
        if (pending?.problem?.kind != AttachmentProblemKind.UNCERTAIN_UPLOAD) {
            return@exclusive AttachmentProblem(AttachmentProblemKind.INVALID_REQUEST)
        }
        refresh(token, checkNotNull(state.value.remoteNoteId))?.let { return@exclusive it }
        val current = state.value
        mutableState.value = current.copy(pendingUploads = current.pendingUploads.map {
            if (it.localId == localId) it.copy(problem = null) else it
        })
        null
    }

    suspend fun removePendingAttachment(localId: String) = edit {
        val pending = state.value.pendingUploads.find { it.localId == localId } ?: return@edit
        forgetUpload(pending)
    }

    suspend fun markForDeletion(photoId: String) = edit {
        val current = state.value
        require(current.remotePhotos.any { it.id == photoId }) { "This photo is not part of the note." }
        mutableState.value = current.copy(pendingDeletions = current.pendingDeletions + photoId)
    }

    suspend fun undoDeletion(photoId: String) = edit {
        val current = state.value
        if (photoId !in current.pendingDeletions) return@edit
        check(current.effectiveCount < MAX_ATTACHMENTS) { "A note can have at most ten photos." }
        mutableState.value = current.copy(
            pendingDeletions = current.pendingDeletions - photoId,
            deletionProblems = current.deletionProblems - photoId
        )
    }

    suspend fun discardChanges() = edit {
        val current = state.value
        mutableState.value = current.copy(
            pendingUploads = emptyList(),
            pendingDeletions = emptySet(),
            deletionProblems = emptyMap()
        )
        current.pendingUploads.forEach { it.file.delete() }
    }

    suspend fun synchronise(currentOwnerEmail: String, token: String): AttachmentSyncResult =
        exclusive({ AttachmentSyncResult(problem = busyProblem) }) {
            requestProblem(currentOwnerEmail, token)?.let { return@exclusive AttachmentSyncResult(problem = it) }
            val noteId = checkNotNull(state.value.remoteNoteId)
            val uncertain = state.value.pendingUploads.firstOrNull {
                it.problem?.kind == AttachmentProblemKind.UNCERTAIN_UPLOAD
            }
            if (uncertain != null) {
                refresh(token, noteId)
                return@exclusive AttachmentSyncResult(problem = uncertain.problem)
            }
            if (!state.value.metadataLoaded) {
                refresh(token, noteId)?.let { return@exclusive AttachmentSyncResult(problem = it) }
            }

            var deleted = 0
            var uploaded = 0
            val deletions = state.value.remotePhotos.filter { it.id in state.value.pendingDeletions }
            for (photo in deletions) {
                if (photo.id !in state.value.pendingDeletions) continue
                deleteRemote(token, noteId, photo.id)?.let {
                    return@exclusive AttachmentSyncResult(uploaded, deleted, it)
                }
                deleted++
            }
            for (pending in state.value.pendingUploads) {
                uploadPending(token, noteId, pending)?.let {
                    return@exclusive AttachmentSyncResult(uploaded, deleted, it)
                }
                uploaded++
            }
            AttachmentSyncResult(uploaded, deleted)
        }

    private suspend fun refresh(token: String, noteId: Long): AttachmentProblem? {
        currentCoroutineContext().ensureActive()
        val problem = try {
            val response = api.getNotePhotos(token, noteId)
            val photos = response.body()?.photos
            when {
                !response.isSuccessful -> httpProblem(response.code())
                photos == null || photos.any { it.noteId != noteId } ->
                    AttachmentProblem(AttachmentProblemKind.INVALID_RESPONSE)
                else -> {
                    val current = state.value
                    val remainingDeletes = current.pendingDeletions.intersect(photos.map { it.id }.toSet())
                    mutableState.value = current.copy(
                        remotePhotos = photos.sortedBy { it.sortOrder },
                        pendingUploads = current.pendingUploads.map { pending ->
                            if (photos.size < MAX_ATTACHMENTS &&
                                pending.problem?.kind == AttachmentProblemKind.LIMIT_REACHED
                            ) pending.copy(problem = null) else pending
                        },
                        pendingDeletions = remainingDeletes,
                        deletionProblems = current.deletionProblems.filterKeys { it in remainingDeletes },
                        metadataLoaded = true,
                        loadProblem = null
                    )
                    return null
                }
            }
        } catch (_: IOException) {
            AttachmentProblem(AttachmentProblemKind.NETWORK_ERROR)
        } catch (_: JsonParseException) {
            AttachmentProblem(AttachmentProblemKind.INVALID_RESPONSE)
        }
        mutableState.value = state.value.copy(loadProblem = problem)
        return problem
    }

    private suspend fun deleteRemote(token: String, noteId: Long, photoId: String): AttachmentProblem? {
        currentCoroutineContext().ensureActive()
        val problem = try {
            val response = api.deleteNoteAttachment(token, noteId, photoId)
            if (response.isSuccessful) {
                val current = state.value
                mutableState.value = current.copy(
                    remotePhotos = current.remotePhotos.filterNot { it.id == photoId },
                    pendingDeletions = current.pendingDeletions - photoId,
                    deletionProblems = current.deletionProblems - photoId
                )
                return null
            }
            if (response.code() == 404 && refresh(token, noteId) == null &&
                state.value.remotePhotos.none { it.id == photoId }
            ) return null
            httpProblem(response.code())
        } catch (_: IOException) {
            AttachmentProblem(AttachmentProblemKind.NETWORK_ERROR)
        } catch (_: JsonParseException) {
            AttachmentProblem(AttachmentProblemKind.INVALID_RESPONSE)
        }
        val current = state.value
        mutableState.value = current.copy(deletionProblems = current.deletionProblems + (photoId to problem))
        return problem
    }

    private suspend fun uploadPending(token: String, noteId: Long, pending: PendingAttachment): AttachmentProblem? {
        if (state.value.remotePhotos.size >= MAX_ATTACHMENTS) {
            return recordUploadProblem(pending, AttachmentProblem(AttachmentProblemKind.LIMIT_REACHED))
        }
        val bytes = pending.file.length()
        if (!pending.file.isFile || bytes !in 1..MAX_PHOTO_BYTES) {
            return recordUploadProblem(pending, AttachmentProblem(AttachmentProblemKind.LOCAL_FILE))
        }

        val part = MultipartBody.Part.createFormData("photo", pending.file.name, uploadBody(pending, bytes))
        // Preserve the unknown outcome if cancellation interrupts the request.
        val uncertain = AttachmentProblem(AttachmentProblemKind.UNCERTAIN_UPLOAD)
        currentCoroutineContext().ensureActive()
        recordUploadProblem(pending, uncertain)
        val problem = try {
            val response = api.uploadNoteAttachment(token, noteId, part)
            val photo = response.body()?.photo
            when {
                response.isSuccessful && photo != null && photo.noteId == noteId && photo.id.isNotBlank() -> {
                    val current = state.value
                    mutableState.value = current.copy(
                        remotePhotos = (current.remotePhotos.filterNot { it.id == photo.id } + photo)
                            .sortedBy { it.sortOrder },
                        pendingUploads = current.pendingUploads.filterNot { it.localId == pending.localId }
                    )
                    pending.file.delete()
                    return null
                }
                response.isSuccessful || response.code() >= 500 ->
                    uncertain.copy(httpStatus = response.code())
                else -> httpProblem(response.code())
            }
        } catch (_: IOException) {
            uncertain
        } catch (_: JsonParseException) {
            uncertain
        }
        recordUploadProblem(pending, problem)
        if (problem.kind == AttachmentProblemKind.UNCERTAIN_UPLOAD ||
            problem.kind == AttachmentProblemKind.LIMIT_REACHED
        ) refresh(token, noteId)
        return problem
    }

    private fun recordUploadProblem(pending: PendingAttachment, problem: AttachmentProblem): AttachmentProblem {
        val current = state.value
        mutableState.value = current.copy(pendingUploads = current.pendingUploads.map {
            if (it.localId == pending.localId) it.copy(problem = problem) else it
        })
        return problem
    }

    private fun forgetUpload(pending: PendingAttachment) {
        val current = state.value
        mutableState.value = current.copy(pendingUploads = current.pendingUploads.filterNot { it.localId == pending.localId })
        pending.file.delete()
    }

    private fun uploadBody(pending: PendingAttachment, bytes: Long): RequestBody {
        val fileBody = RequestBody.create(MediaType.parse(pending.mimeType), pending.file)
        return object : RequestBody() {
            private val written = AtomicBoolean()

            override fun contentType(): MediaType? = fileBody.contentType()
            override fun contentLength(): Long = bytes
            override fun isOneShot(): Boolean = true

            override fun writeTo(sink: BufferedSink) {
                // Older OkHttp versions can retry the enclosing multipart body.
                if (!written.compareAndSet(false, true)) throw IOException("Photo upload body was already sent.")
                fileBody.writeTo(sink)
            }
        }
    }

    private fun stageFile(source: File, destination: File) {
        require(source.isFile && source.length() in 1..MAX_PHOTO_BYTES) {
            "A non-empty photo of at most 5 MiB is required."
        }
        val output = synchronized(directory) {
            check(!cleared) { "The attachment session has ended." }
            if (!directory.exists() && !directory.mkdir()) throw IOException("Could not create attachment cache.")
            destination.outputStream()
        }
        output.use {
            source.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    total += read
                    require(total <= MAX_PHOTO_BYTES) { "A photo must be at most 5 MiB." }
                    output.write(buffer, 0, read)
                }
                require(total > 0) { "A non-empty photo is required." }
            }
        }
    }

    private fun matchesMimeType(file: File, mimeType: String): Boolean {
        val prefix = ByteArray(minOf(file.length(), 12L).toInt())
        DataInputStream(file.inputStream()).use { it.readFully(prefix) }
        return when (mimeType) {
            "image/jpeg" -> prefix.size >= 3 &&
                prefix[0] == 0xff.toByte() && prefix[1] == 0xd8.toByte() && prefix[2] == 0xff.toByte()
            "image/png" -> prefix.size >= 8 && prefix.copyOf(8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
            )
            "image/webp" -> prefix.size == 12 &&
                String(prefix, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(prefix, 8, 4, Charsets.US_ASCII) == "WEBP"
            else -> false
        }
    }

    private fun requestProblem(currentOwnerEmail: String, token: String): AttachmentProblem? = when {
        currentOwnerEmail != ownerEmail -> AttachmentProblem(AttachmentProblemKind.ACCOUNT_CHANGED)
        token.isBlank() -> AttachmentProblem(AttachmentProblemKind.AUTHENTICATION)
        state.value.remoteNoteId == null -> AttachmentProblem(AttachmentProblemKind.NOTE_REQUIRED)
        else -> null
    }

    private fun httpProblem(code: Int): AttachmentProblem {
        val kind = when (code) {
            400 -> AttachmentProblemKind.INVALID_REQUEST
            401, 403 -> AttachmentProblemKind.AUTHENTICATION
            404 -> AttachmentProblemKind.NOT_FOUND
            409 -> AttachmentProblemKind.LIMIT_REACHED
            413 -> AttachmentProblemKind.TOO_LARGE
            in 500..599 -> AttachmentProblemKind.SERVER_ERROR
            else -> AttachmentProblemKind.INVALID_RESPONSE
        }
        return AttachmentProblem(kind, code)
    }

    private suspend fun <T> edit(action: suspend () -> T): T =
        exclusive({ throw IllegalStateException("Another attachment operation is in progress.") }, action)

    private suspend fun <T> exclusive(onBusy: () -> T, action: suspend () -> T): T {
        if (!operation.tryLock()) return onBusy()
        try {
            check(!cleared) { "The attachment session has ended." }
            mutableState.value = state.value.copy(isBusy = true)
            return action()
        } finally {
            mutableState.value = state.value.copy(isBusy = false)
            operation.unlock()
        }
    }

    override fun onCleared() {
        synchronized(directory) {
            cleared = true
            directory.deleteRecursively()
        }
        super.onCleared()
    }
}
