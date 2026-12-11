package pt.goncalomferreira.quicknote

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink
import pt.goncalomferreira.quicknote.attachments.AttachmentProblem
import pt.goncalomferreira.quicknote.attachments.AttachmentProblemKind
import pt.goncalomferreira.quicknote.attachments.AttachmentSyncResult
import pt.goncalomferreira.quicknote.attachments.GalleryImageSource
import pt.goncalomferreira.quicknote.attachments.GalleryImportFailure
import pt.goncalomferreira.quicknote.attachments.GalleryImportFailureReason
import pt.goncalomferreira.quicknote.attachments.GalleryImportResult
import pt.goncalomferreira.quicknote.attachments.GalleryPickerMode
import pt.goncalomferreira.quicknote.attachments.GallerySourceTooLarge
import pt.goncalomferreira.quicknote.attachments.InvalidAttachmentImage
import pt.goncalomferreira.quicknote.attachments.NoteAttachmentViewModel
import pt.goncalomferreira.quicknote.attachments.prepareCameraPhoto
import pt.goncalomferreira.quicknote.attachments.prepareGalleryPhoto
import pt.goncalomferreira.quicknote.attachments.viewerSources
import pt.goncalomferreira.quicknote.data.NoteDao
import pt.goncalomferreira.quicknote.model.Note
import pt.goncalomferreira.quicknote.model.NoteLocationChange
import pt.goncalomferreira.quicknote.network.ApiClient
import pt.goncalomferreira.quicknote.network.ApiNote
import pt.goncalomferreira.quicknote.network.ApiNoteMapper
import pt.goncalomferreira.quicknote.network.ApiService
import pt.goncalomferreira.quicknote.network.NoteRequest
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal enum class EditorNotice {
    CAMERA, GALLERY_PICKER, AUTHENTICATION, SERVER, CONNECTION, INVALID_NOTE, NOTE_MISSING, LEGACY_NOTE,
    CACHE_REFRESH, CREATE_UNCERTAIN, ATTACHMENT_LIMIT
}

internal enum class EditorExit { SAVED, DELETED, MISSING }

internal data class NoteEditorState(
    val note: Note? = null,
    val ready: Boolean = false,
    val busy: Boolean = false,
    val capturePending: Boolean = false,
    val notice: EditorNotice? = null,
    val attachmentProblem: AttachmentProblem? = null,
    val syncResult: AttachmentSyncResult? = null,
    val creationUncertain: Boolean = false,
    val exit: EditorExit? = null,
    val galleryImportResult: GalleryImportResult? = null,
    val galleryPickerMode: GalleryPickerMode? = null,
    val galleryImporting: Boolean = false
) {
    fun hasUnsavedText(title: String, content: String): Boolean =
        title.trim() != note?.title.orEmpty().trim() || content.trim() != note?.content.orEmpty().trim()
}

internal class NoteEditorViewModel(
    private val saved: SavedStateHandle,
    private val dao: NoteDao,
    private val cacheDir: File,
    private val ownerEmail: String,
    initialLocalId: Long?,
    private val tokenForOwner: () -> String?,
    val attachments: NoteAttachmentViewModel,
    private val api: ApiService = ApiClient.apiService
) : ViewModel() {
    private val captureDir = File(cacheDir, "note-camera")
    private val mutableState = MutableStateFlow(NoteEditorState(
        capturePending = saved.get<String>("capture") != null,
        galleryPickerMode = saved.get<String>("galleryPickerMode")?.let(GalleryPickerMode::valueOf),
        creationUncertain = saved["creationUncertain"] ?: false
    ))
    val state = mutableState.asStateFlow()
    private var galleryResultReceived = false
    var isViewingPhoto = false
        private set

    init {
        if (saved.get<String>("owner") != null && saved.get<String>("owner") != ownerEmail) {
            mutableState.value = state.value.copy(exit = EditorExit.MISSING)
        } else {
            saved["owner"] = ownerEmail
            open(initialLocalId)
        }
    }

    private fun open(initialLocalId: Long?) = runOperation(allowExternalSelection = true) {
        val localId = saved.get<Long>("localId") ?: initialLocalId
        val remoteId = saved.get<Long>("remoteId")
        val note = if (localId != null) dao.getById(localId) else remoteId?.let {
            dao.getByRemoteId(ownerEmail, it)
        }
        if ((localId != null && note == null) || (note != null && note.ownerEmail != ownerEmail)) {
            mutableState.value = state.value.copy(exit = EditorExit.MISSING)
            return@runOperation
        }
        mutableState.value = state.value.copy(note = note, ready = true)
        val boundId = note?.remoteId ?: remoteId
        if (boundId != null) {
            recordRemoteId(boundId)
            val token = requireToken() ?: return@runOperation
            attachments.loadRemoteAttachments(ownerEmail, token)
        }
    }

    fun belongsToAccount(account: String): Boolean = account == ownerEmail

    fun beginPhotoViewing(key: String): Boolean {
        val note = state.value
        val photos = attachments.state.value
        if (!note.ready || note.busy || note.capturePending || note.galleryPickerMode != null ||
            note.exit != null || photos.isBusy || tokenForOwner() == null || isViewingPhoto ||
            photos.viewerSources().none { it.key == key }
        ) return false
        isViewingPhoto = true
        return true
    }

    fun endPhotoViewing() {
        isViewingPhoto = false
    }

    fun beginCapture(): File? {
        if (!canAddAttachment()) return null
        return try {
            if (!captureDir.isDirectory && !captureDir.mkdirs()) throw IOException("Camera cache unavailable.")
            File.createTempFile("capture-", ".jpg", captureDir).also {
                saved["capture"] = it.name
                mutableState.value = state.value.copy(capturePending = true, notice = null)
            }
        } catch (_: IOException) {
            showNotice(EditorNotice.CAMERA)
            null
        }
    }

    fun canAddAttachment(): Boolean {
        val current = state.value
        val photos = attachments.state.value
        return !isViewingPhoto && canStageAttachments() && tokenForOwner() != null && !current.busy && !photos.isBusy &&
            !current.capturePending && current.galleryPickerMode == null && current.exit == null &&
            photos.effectiveCount < 10 && !hasUncertainUpload()
    }

    private fun hasUncertainUpload(): Boolean =
        attachments.state.value.pendingUploads.any { it.problem?.kind == AttachmentProblemKind.UNCERTAIN_UPLOAD }

    fun beginGallerySelection(): GalleryPickerMode? {
        if (!canAddAttachment()) return null
        val mode = if (attachments.state.value.effectiveCount == 9) GalleryPickerMode.SINGLE else GalleryPickerMode.MULTIPLE
        saved["galleryPickerMode"] = mode.name
        mutableState.value = state.value.copy(galleryPickerMode = mode, galleryImportResult = null, notice = null)
        return mode
    }

    fun cancelGallerySelection() {
        saved.remove<String>("galleryPickerMode")
        galleryResultReceived = false
        mutableState.value = state.value.copy(galleryPickerMode = null)
    }

    fun galleryLaunchFailed(mode: GalleryPickerMode) {
        if (state.value.galleryPickerMode != mode) return
        cancelGallerySelection()
        showNotice(EditorNotice.GALLERY_PICKER)
    }

    fun completeGallerySelection(mode: GalleryPickerMode, resolver: ContentResolver, uris: List<Uri>) =
        deliverGalleryResult(mode, uris.isEmpty()) { importGalleryImages(resolver, uris) }

    internal fun completeGallerySelection(mode: GalleryPickerMode, sources: List<GalleryImageSource>) =
        deliverGalleryResult(mode, sources.isEmpty()) { importGalleryImages(sources) }

    private fun deliverGalleryResult(mode: GalleryPickerMode, empty: Boolean, import: () -> Job?): Job? {
        if (state.value.galleryPickerMode != mode || galleryResultReceived) return null
        if (empty || tokenForOwner() == null || state.value.exit != null) {
            cancelGallerySelection()
            return null
        }
        galleryResultReceived = true
        // A restored editor may still be loading the bound note when the registry delivers a result.
        return viewModelScope.launch {
            state.first { !it.busy }
            if (state.value.galleryPickerMode != mode || !galleryResultReceived) return@launch
            cancelGallerySelection()
            import()?.join()
        }
    }

    fun consumeGalleryImportResult(): GalleryImportResult? = state.value.galleryImportResult?.also {
        mutableState.value = state.value.copy(galleryImportResult = null)
    }

    private fun canStageAttachments(): Boolean {
        val current = state.value
        val photos = attachments.state.value
        return current.ready && !current.creationUncertain &&
            (current.note == null || current.note.remoteId != null) &&
            (photos.remoteNoteId == null || (photos.metadataLoaded && photos.loadProblem == null))
    }

    /** Pass the application ContentResolver so the operation can outlive an Activity instance. */
    fun importGalleryImages(resolver: ContentResolver, uris: List<Uri>) =
        importGalleryImages(gallerySources(resolver, uris))

    private fun gallerySources(resolver: ContentResolver, uris: List<Uri>) =
        uris.map { uri ->
            val contentUri = uri.normalizeScheme()
            GalleryImageSource(contentUri) {
                if (contentUri.scheme == ContentResolver.SCHEME_CONTENT) resolver.openInputStream(contentUri) else null
            }
        }

    internal fun importGalleryImages(sources: List<GalleryImageSource>) = runOperation {
        if (sources.isEmpty() || requireToken() == null) return@runOperation
        if (!canStageAttachments() || hasUncertainUpload()) {
            mutableState.value = state.value.copy(galleryImportResult = GalleryImportResult(
                imported = 0,
                failures = sources.indices.map { GalleryImportFailure(it + 1, GalleryImportFailureReason.SESSION_UNAVAILABLE) },
                skippedForCapacity = 0,
                skippedDuplicates = 0
            ))
            return@runOperation
        }

        mutableState.value = state.value.copy(galleryImporting = true)
        val seen = mutableSetOf<Uri>()
        val failures = mutableListOf<GalleryImportFailure>()
        var imported = 0
        var skippedForCapacity = 0
        var skippedDuplicates = 0
        for ((index, source) in sources.withIndex()) {
            when {
                !seen.add(source.uri.normalizeScheme()) -> skippedDuplicates++
                attachments.state.value.effectiveCount >= 10 -> skippedForCapacity++
                else -> {
                    val failure = importGalleryImage(source)
                    if (failure == null) imported++
                    else failures += GalleryImportFailure(index + 1, failure)
                }
            }
        }
        mutableState.value = state.value.copy(
            galleryImportResult = GalleryImportResult(imported, failures.toList(), skippedForCapacity, skippedDuplicates)
        )
    }

    private suspend fun importGalleryImage(source: GalleryImageSource): GalleryImportFailureReason? {
        if (tokenForOwner() == null) return GalleryImportFailureReason.SESSION_UNAVAILABLE
        val prepared = File(cacheDir, "gallery-prepared-${UUID.randomUUID()}.jpg")
        try {
            try {
                prepareGalleryPhoto(source, prepared, cacheDir)
            } catch (error: CancellationException) {
                throw error
            } catch (_: GallerySourceTooLarge) {
                return GalleryImportFailureReason.SOURCE_TOO_LARGE
            } catch (_: InvalidAttachmentImage) {
                return GalleryImportFailureReason.INVALID_IMAGE
            } catch (_: IOException) {
                return GalleryImportFailureReason.READ_OR_PREPARATION_FAILED
            } catch (_: RuntimeException) {
                return GalleryImportFailureReason.READ_OR_PREPARATION_FAILED
            }

            if (tokenForOwner() == null) return GalleryImportFailureReason.SESSION_UNAVAILABLE
            return try {
                val pending = attachments.addPendingAttachment(prepared, "image/jpeg")
                if (tokenForOwner() != null) null else {
                    attachments.removePendingAttachment(pending.localId)
                    GalleryImportFailureReason.SESSION_UNAVAILABLE
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: IOException) {
                GalleryImportFailureReason.STAGING_FAILED
            } catch (_: IllegalArgumentException) {
                GalleryImportFailureReason.STAGING_FAILED
            } catch (_: IllegalStateException) {
                GalleryImportFailureReason.STAGING_FAILED
            }
        } finally {
            prepared.delete()
        }
    }

    fun completeCapture(success: Boolean, launchFailed: Boolean = false) {
        val source = captureFile() ?: return
        saved.remove<String>("capture")
        if (!success || tokenForOwner() == null) {
            source.delete()
            mutableState.value = state.value.copy(capturePending = false)
            if (launchFailed) showNotice(EditorNotice.CAMERA)
            return
        }
        mutableState.value = state.value.copy(capturePending = false)
        val processing = runOperation {
            var prepared: File? = null
            try {
                val destination = File.createTempFile("prepared-", ".jpg", cacheDir)
                prepared = destination
                withContext(Dispatchers.IO) { prepareCameraPhoto(source, destination) }
                attachments.addPendingAttachment(destination, "image/jpeg")
            } catch (error: CancellationException) {
                throw error
            } catch (_: IOException) {
                showNotice(EditorNotice.CAMERA)
            } catch (_: IllegalArgumentException) {
                showNotice(EditorNotice.CAMERA)
            } catch (_: IllegalStateException) {
                showNotice(EditorNotice.ATTACHMENT_LIMIT)
            } finally {
                prepared?.delete()
                source.delete()
            }
        }
        if (processing == null) showNotice(EditorNotice.CAMERA)
        // The completion handler also runs when the coroutine is cancelled before it starts.
        if (processing == null) source.delete() else processing.invokeOnCompletion { source.delete() }
    }

    fun refreshAttachments() = runOperation {
        val token = requireToken() ?: return@runOperation
        val problem = attachments.loadRemoteAttachments(ownerEmail, token)
        if (problem == null) reconcileAttachmentStatus()
    }

    fun removePending(localId: String) = runOperation {
        if (requireToken() != null) {
            attachments.removePendingAttachment(localId)
            reconcileAttachmentStatus()
        }
    }

    fun markForDeletion(photoId: String) = runOperation {
        if (requireToken() != null) attachments.markForDeletion(photoId)
    }

    fun undoDeletion(photoId: String) = runOperation {
        if (requireToken() == null) return@runOperation
        if (attachments.state.value.effectiveCount >= 10) showNotice(EditorNotice.ATTACHMENT_LIMIT)
        else {
            attachments.undoDeletion(photoId)
            reconcileAttachmentStatus()
        }
    }

    fun approveUploadRetry(localId: String) = runOperation {
        val token = requireToken() ?: return@runOperation
        val problem = attachments.approveUncertainUploadRetry(localId, ownerEmail, token)
        mutableState.value = state.value.copy(attachmentProblem = problem, syncResult = null)
    }

    fun save(
        title: String,
        content: String,
        location: NoteLocationChange = NoteLocationChange.Unchanged
    ) = runOperation {
        if (!state.value.ready) return@runOperation
        val token = requireToken() ?: return@runOperation
        if (state.value.creationUncertain) {
            showNotice(EditorNotice.CREATE_UNCERTAIN)
            return@runOperation
        }
        val current = state.value.note
        val existingId = saved.get<Long>("remoteId") ?: current?.remoteId
        if (current != null && existingId == null) {
            showNotice(EditorNotice.LEGACY_NOTE)
            return@runOperation
        }

        mutableState.value = state.value.copy(attachmentProblem = null, syncResult = null)
        val request = NoteRequest(title, content, location)
        val apiNote = if (existingId == null) {
            createNote(token, request) ?: return@runOperation
        } else {
            val response = api.updateNote(token, existingId, request)
            if (!response.isSuccessful) {
                if (response.code() == 404 && current != null && !hasPendingAttachments()) {
                    dao.delete(current)
                    finish(EditorExit.MISSING)
                } else {
                    showNotice(httpNotice(response.code()))
                }
                return@runOperation
            }
            response.body()?.note?.takeIf { it.id == existingId } ?: run {
                showNotice(EditorNotice.SERVER)
                return@runOperation
            }
        }
        val remoteId = checkNotNull(apiNote.id)
        recordRemoteId(remoteId)
        persistNote(apiNote)
        if (!hasPendingAttachments()) {
            finish(EditorExit.SAVED)
            return@runOperation
        }

        val result = attachments.synchronise(ownerEmail, token)
        mutableState.value = state.value.copy(syncResult = result, attachmentProblem = result.problem)
        if (result.uploaded > 0 || result.deleted > 0 || result.problem?.kind == AttachmentProblemKind.UNCERTAIN_UPLOAD) {
            if (!refreshSavedNote(token, remoteId)) return@runOperation
        }
        if (result.isComplete) finish(EditorExit.SAVED)
    }

    private suspend fun createNote(token: String, request: NoteRequest): ApiNote? {
        // Record uncertainty before dispatch. Retrying this editor must never issue a second POST.
        val body = createNoteBody(request)
        setCreationUncertain(true)
        val response = api.createNoteOnce(token, body)
        val apiNote = response.body()?.note
        if (response.isSuccessful && apiNote?.id?.let { it > 0 } == true) {
            saved["remoteId"] = apiNote.id
            setCreationUncertain(false)
            return apiNote
        }
        if (response.code() in listOf(400, 401, 403, 404, 409, 413)) {
            setCreationUncertain(false)
            showNotice(httpNotice(response.code()))
        } else {
            showNotice(EditorNotice.CREATE_UNCERTAIN)
        }
        return null
    }

    private suspend fun recordRemoteId(id: Long) {
        saved["remoteId"] = id
        attachments.bindRemoteNote(id)
    }

    private suspend fun persistNote(apiNote: ApiNote) {
        val record = checkNotNull(ApiNoteMapper.toEntity(apiNote, ownerEmail))
        val stored = dao.storeRemoteNote(
            record, preserveLocation = ApiNoteMapper.locationChange(apiNote) == NoteLocationChange.Unchanged
        )
        saved["localId"] = stored.id
        mutableState.value = state.value.copy(note = stored)
    }

    private suspend fun refreshSavedNote(token: String, remoteId: Long): Boolean {
        try {
            val response = api.getNote(token, remoteId)
            val note = response.body()?.note
            if (response.isSuccessful && note?.id == remoteId) {
                persistNote(note)
                return true
            }
            if (response.code() == 401 || response.code() == 403 || response.code() == 404) {
                showNotice(httpNotice(response.code()))
                return false
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The mutation was already confirmed. Keep the saved result and report the refresh failure.
        }
        showNotice(EditorNotice.CACHE_REFRESH)
        return false
    }

    fun deleteNote() = runOperation {
        val token = requireToken() ?: return@runOperation
        val note = state.value.note ?: return@runOperation
        val id = note.remoteId ?: run {
            showNotice(EditorNotice.LEGACY_NOTE)
            return@runOperation
        }
        val response = api.deleteNote(token, id)
        if (response.isSuccessful || response.code() == 404) {
            dao.delete(note)
            finish(if (response.isSuccessful) EditorExit.DELETED else EditorExit.MISSING)
        } else {
            showNotice(httpNotice(response.code()))
        }
    }

    private fun runOperation(
        allowExternalSelection: Boolean = false,
        block: suspend () -> Unit
    ) = if (isViewingPhoto || state.value.busy || (!allowExternalSelection &&
        (state.value.capturePending || state.value.galleryPickerMode != null)) ||
        state.value.exit != null || attachments.state.value.isBusy
    ) null else {
        mutableState.value = state.value.copy(busy = true, notice = null, galleryImportResult = null)
        viewModelScope.launch {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (_: IOException) {
                showNotice(if (state.value.creationUncertain) EditorNotice.CREATE_UNCERTAIN else EditorNotice.CONNECTION)
            } catch (_: Exception) {
                showNotice(if (state.value.creationUncertain) EditorNotice.CREATE_UNCERTAIN else EditorNotice.SERVER)
            } finally {
                mutableState.value = state.value.copy(busy = false, galleryImporting = false)
            }
        }
    }

    private fun reconcileAttachmentStatus() {
        val current = state.value
        mutableState.value = current.copy(
            attachmentProblem = null,
            syncResult = current.syncResult.takeIf { hasPendingAttachments() }
        )
    }

    private fun hasPendingAttachments(): Boolean = attachments.state.value.let {
        it.pendingUploads.isNotEmpty() || it.pendingDeletions.isNotEmpty()
    }

    private fun requireToken(): String? = tokenForOwner().also {
        if (it == null) showNotice(EditorNotice.AUTHENTICATION)
    }

    private fun captureFile(): File? = saved.get<String>("capture")?.let { File(captureDir, it) }

    private fun setCreationUncertain(value: Boolean) {
        saved["creationUncertain"] = value
        mutableState.value = state.value.copy(creationUncertain = value)
    }

    private fun showNotice(notice: EditorNotice) {
        mutableState.value = state.value.copy(notice = notice)
    }

    private fun finish(exit: EditorExit) {
        mutableState.value = state.value.copy(exit = exit)
    }

    private fun httpNotice(code: Int): EditorNotice = when (code) {
        400 -> EditorNotice.INVALID_NOTE
        401, 403 -> EditorNotice.AUTHENTICATION
        404 -> EditorNotice.NOTE_MISSING
        else -> EditorNotice.SERVER
    }

    private fun createNoteBody(request: NoteRequest): RequestBody {
        val jsonBody = RequestBody.create(MediaType.parse("application/json"), Gson().toJson(request))
        return object : RequestBody() {
            private val written = AtomicBoolean()

            override fun contentType(): MediaType? = jsonBody.contentType()
            override fun contentLength(): Long = jsonBody.contentLength()
            override fun isOneShot(): Boolean = true

            override fun writeTo(sink: BufferedSink) {
                if (!written.compareAndSet(false, true)) throw IOException("Note creation body was already sent.")
                jsonBody.writeTo(sink)
            }
        }
    }

    override fun onCleared() {
        captureFile()?.delete()
        super.onCleared()
    }
}
