package pt.goncalomferreira.quicknote

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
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
import pt.goncalomferreira.quicknote.location.AddressDetail
import pt.goncalomferreira.quicknote.location.AddressResolutionResult
import pt.goncalomferreira.quicknote.location.DeviceLocationProvider
import pt.goncalomferreira.quicknote.location.LocationAddressResolver
import pt.goncalomferreira.quicknote.location.LocationAcquisitionResult
import pt.goncalomferreira.quicknote.location.LocationPermissionState
import pt.goncalomferreira.quicknote.model.Note
import pt.goncalomferreira.quicknote.model.NoteLocation
import pt.goncalomferreira.quicknote.model.cachedLocation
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

internal enum class EditorLocationOperation { RATIONALE, PERMISSION, PERMISSION_RESULT, ACQUIRING }

internal enum class EditorLocationFeedback {
    PERMISSION_DENIED, PERMISSION_CHANGED, DISABLED, PLAY_SERVICES, UNAVAILABLE, TIMEOUT, INVALID, FAILED, CANCELLED
}

internal data class EditorLocationReading(
    val permission: LocationPermissionState,
    val accuracyMetres: Float?,
    val ageMillis: Long
)

internal enum class EditorAddressLookup { FINDING, UNAVAILABLE }

internal data class EditorLocationDraft(
    val change: NoteLocationChange = NoteLocationChange.Unchanged,
    val reading: EditorLocationReading? = null,
    val operation: EditorLocationOperation? = null,
    val feedback: EditorLocationFeedback? = null,
    val unconfirmedSave: Boolean = false,
    val permissionCallbackPending: Boolean = false,
    val addressLookup: EditorAddressLookup? = null
)

internal data class EditorLocationAccess(
    val provider: DeviceLocationProvider,
    val permission: () -> LocationPermissionState
)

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
    val galleryImporting: Boolean = false,
    val location: EditorLocationDraft = EditorLocationDraft(),
    val sessionInvalidated: Boolean = false
) {
    val savedLocation get() = note?.cachedLocation()
    val effectiveLocation get() = when (val change = location.change) {
        NoteLocationChange.Unchanged -> savedLocation
        NoteLocationChange.Removed -> null
        is NoteLocationChange.Replaced -> change.location
    }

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
    private val api: ApiService = ApiClient.apiService,
    private val locationAccess: EditorLocationAccess? = null,
    observeSession: ((() -> Unit) -> (() -> Unit))? = null,
    private val addressResolver: LocationAddressResolver? = null
) : ViewModel() {
    private val captureDir = File(cacheDir, "note-camera")
    private val mutableState = MutableStateFlow(NoteEditorState(
        capturePending = saved.get<String>("capture") != null,
        galleryPickerMode = saved.get<String>("galleryPickerMode")?.let(GalleryPickerMode::valueOf),
        creationUncertain = saved["creationUncertain"] ?: false
    ))
    val state = mutableState.asStateFlow()
    // Keep the registry key across configuration changes, and use a fresh key after process death.
    val locationPermissionKey = "location-permission:${UUID.randomUUID()}"
    private var galleryResultReceived = false
    private val editorResumed = MutableStateFlow(false)
    private var locationJob: Job? = null
    private var locationGeneration = 0L
    private var addressJob: Job? = null
    private var addressGeneration = 0L
    private val stopObservingSession = observeSession?.invoke(::checkSession)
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

    fun checkSession(): Boolean {
        if (state.value.sessionInvalidated) return false
        if (tokenForOwner() != null) return true
        cancelLocation(showFeedback = false)
        cancelAddressLookup()
        mutableState.value = state.value.copy(note = null, location = EditorLocationDraft(), sessionInvalidated = true)
        return false
    }

    fun canInteract(): Boolean =
        state.value.ready && !operationsLocked() && tokenForOwner() != null

    fun canEditLocation(): Boolean = locationAccess != null && canInteract() && !state.value.creationUncertain

    fun canRequestLocation(): Boolean =
        canEditLocation() && !state.value.location.permissionCallbackPending

    fun onEditorResumed() {
        if (!checkSession()) return
        editorResumed.value = true
        if (state.value.location.operation == EditorLocationOperation.PERMISSION_RESULT) completeLocationPermission()
    }

    fun onEditorPaused() {
        editorResumed.value = false
    }

    fun onEditorStopped(changingConfigurations: Boolean) {
        if (changingConfigurations) return
        if (state.value.location.operation == EditorLocationOperation.ACQUIRING) cancelLocation()
        cancelAddressLookup()
    }

    /** Returns true only when this explicit action owns a new permission launcher invocation. */
    fun requestLocation(showRationale: Boolean = false): Boolean {
        val access = locationAccess ?: return false
        if (!editorResumed.value || !checkSession() || !canRequestLocation()) return false
        cancelAddressLookup()
        updateLocation(state.value.location.copy(feedback = null))
        if (access.permission() != LocationPermissionState.NONE) {
            startLocationAcquisition(access)
            return false
        }
        if (showRationale) {
            updateLocation(state.value.location.copy(operation = EditorLocationOperation.RATIONALE))
            return false
        }
        return beginLocationPermission()
    }

    fun continueLocationPermission(): Boolean {
        if (!editorResumed.value || !checkSession() ||
            state.value.location.operation != EditorLocationOperation.RATIONALE
        ) return false
        val access = checkNotNull(locationAccess)
        if (access.permission() != LocationPermissionState.NONE) {
            startLocationAcquisition(access)
            return false
        }
        return beginLocationPermission()
    }

    private fun beginLocationPermission(): Boolean {
        updateLocation(state.value.location.copy(
            operation = EditorLocationOperation.PERMISSION, permissionCallbackPending = true
        ))
        return true
    }

    fun onLocationPermissionResult() {
        if (!checkSession()) return
        val draft = state.value.location
        if (!draft.permissionCallbackPending) return
        val operation = if (draft.operation == EditorLocationOperation.PERMISSION) {
            EditorLocationOperation.PERMISSION_RESULT
        } else draft.operation
        updateLocation(draft.copy(operation = operation, permissionCallbackPending = false))
        if (operation == EditorLocationOperation.PERMISSION_RESULT && editorResumed.value) completeLocationPermission()
    }

    fun onLocationPermissionLaunchFailed() {
        val draft = state.value.location
        if (!draft.permissionCallbackPending) return
        updateLocation(draft.copy(
            operation = null, feedback = EditorLocationFeedback.PERMISSION_DENIED, permissionCallbackPending = false
        ))
    }

    private fun completeLocationPermission() {
        if (!checkSession()) return
        val access = checkNotNull(locationAccess)
        if (access.permission() == LocationPermissionState.NONE) {
            updateLocation(state.value.location.copy(operation = null, feedback = EditorLocationFeedback.PERMISSION_DENIED))
        } else {
            startLocationAcquisition(access)
        }
    }

    private fun startLocationAcquisition(access: EditorLocationAccess) {
        if (!editorResumed.value || !checkSession() || operationsLocked(ignoreLocation = true) ||
            state.value.creationUncertain
        ) {
            cancelLocation(showFeedback = false)
            return
        }
        val generation = ++locationGeneration
        val job = viewModelScope.launch(Dispatchers.Main, start = CoroutineStart.LAZY) {
            try {
                editorResumed.first { it }
                ensureActive()
                if (generation != locationGeneration || !checkSession()) return@launch
                val granted = access.permission()
                val result = if (granted == LocationPermissionState.NONE) {
                    LocationAcquisitionResult.PermissionRequired
                } else {
                    try {
                        access.provider.acquire()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: SecurityException) {
                        LocationAcquisitionResult.PermissionRequired
                    } catch (_: Exception) {
                        LocationAcquisitionResult.ProviderFailure
                    }
                }
                // A result received during recreation can only be applied once the editor is foreground again.
                editorResumed.first { it }
                val current = access.permission()
                ensureActive()
                if (generation != locationGeneration || !checkSession()) return@launch
                applyLocationResult(result, granted, current)
            } finally {
                if (generation == locationGeneration) {
                    locationJob = null
                    val draft = state.value.location
                    if (draft.operation == EditorLocationOperation.ACQUIRING) {
                        updateLocation(draft.copy(operation = null, feedback = EditorLocationFeedback.CANCELLED))
                    }
                }
            }
        }
        locationJob = job
        updateLocation(state.value.location.copy(operation = EditorLocationOperation.ACQUIRING, feedback = null))
        job.start()
    }

    private fun applyLocationResult(
        result: LocationAcquisitionResult,
        granted: LocationPermissionState,
        current: LocationPermissionState
    ) {
        if (result is LocationAcquisitionResult.Success && granted != LocationPermissionState.NONE &&
            result.permission == granted && current == granted
        ) {
            val location = result.location.copy(address = null)
            val change = if (location == state.value.savedLocation) NoteLocationChange.Unchanged
            else NoteLocationChange.Replaced(location)
            val reading = EditorLocationReading(
                result.permission, result.accuracyMetres?.takeIf { it.isFinite() && it >= 0f }, result.ageMillis
            )
            updateLocation(EditorLocationDraft(
                change = change,
                reading = reading.takeIf { change is NoteLocationChange.Replaced || addressResolver != null }
            ))
            startAddressLookup(location, reading)
            return
        }
        val feedback = when (result) {
            is LocationAcquisitionResult.Success, LocationAcquisitionResult.PermissionRequired ->
                EditorLocationFeedback.PERMISSION_CHANGED
            LocationAcquisitionResult.LocationDisabled -> EditorLocationFeedback.DISABLED
            LocationAcquisitionResult.PlayServicesUnavailable -> EditorLocationFeedback.PLAY_SERVICES
            LocationAcquisitionResult.Unavailable -> EditorLocationFeedback.UNAVAILABLE
            LocationAcquisitionResult.Timeout -> EditorLocationFeedback.TIMEOUT
            LocationAcquisitionResult.InvalidOrStale -> EditorLocationFeedback.INVALID
            LocationAcquisitionResult.ProviderFailure -> EditorLocationFeedback.FAILED
        }
        updateLocation(state.value.location.copy(operation = null, feedback = feedback))
    }

    fun cancelLocation(showFeedback: Boolean = true) {
        val draft = state.value.location
        if (draft.operation == null) return
        ++locationGeneration
        val cancelled = locationJob
        locationJob = null
        updateLocation(draft.copy(
            operation = null, feedback = if (showFeedback) EditorLocationFeedback.CANCELLED else null
        ))
        cancelled?.cancel()
    }

    fun canFindAddress(): Boolean =
        addressResolver != null && canInteract() && !state.value.creationUncertain &&
            state.value.effectiveLocation != null && state.value.location.addressLookup != EditorAddressLookup.FINDING

    fun findAddress() {
        if (!editorResumed.value || !checkSession() || !canFindAddress()) return
        startAddressLookup(checkNotNull(state.value.effectiveLocation), state.value.location.reading)
    }

    private fun startAddressLookup(location: NoteLocation, reading: EditorLocationReading?) {
        val resolver = addressResolver ?: return
        if (!editorResumed.value || !checkSession() || !canFindAddress()) return
        // Saved locations have no grant or accuracy metadata. Use an area description for them.
        val detail = if (reading?.permission == LocationPermissionState.PRECISE &&
            reading.accuracyMetres?.let { it <= 100f } == true
        ) AddressDetail.STREET else AddressDetail.AREA
        val generation = ++addressGeneration
        val job = viewModelScope.launch(Dispatchers.Main, start = CoroutineStart.LAZY) {
            try {
                editorResumed.first { it }
                ensureActive()
                if (generation != addressGeneration || !checkSession()) return@launch
                val result = try {
                    resolver.resolve(location, detail)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    AddressResolutionResult.ProviderFailure
                }
                editorResumed.first { it }
                ensureActive()
                if (generation != addressGeneration || !checkSession() || state.value.exit != null ||
                    state.value.effectiveLocation != location
                ) {
                    return@launch
                }
                val address = (result as? AddressResolutionResult.Resolved)?.address
                val enriched = address?.let { NoteLocation.validated(location.latitude, location.longitude, it) }
                val draft = state.value.location
                if (enriched == null) {
                    updateLocation(draft.copy(addressLookup = EditorAddressLookup.UNAVAILABLE))
                } else {
                    val change = if (enriched == state.value.savedLocation) NoteLocationChange.Unchanged
                        else NoteLocationChange.Replaced(enriched)
                    updateLocation(draft.copy(
                        change = change, addressLookup = null,
                        unconfirmedSave = draft.unconfirmedSave && change != NoteLocationChange.Unchanged
                    ))
                }
            } finally {
                if (generation == addressGeneration) {
                    addressJob = null
                    val draft = state.value.location
                    if (draft.addressLookup == EditorAddressLookup.FINDING) {
                        updateLocation(draft.copy(addressLookup = null))
                    }
                }
            }
        }
        addressJob = job
        updateLocation(state.value.location.copy(addressLookup = EditorAddressLookup.FINDING))
        job.start()
    }

    fun cancelAddressLookup() {
        if (state.value.location.addressLookup != EditorAddressLookup.FINDING) return
        ++addressGeneration
        val cancelled = addressJob
        addressJob = null
        updateLocation(state.value.location.copy(addressLookup = null))
        cancelled?.cancel()
    }

    fun locationForMap(): NoteLocation? =
        if (editorResumed.value && checkSession() && canInteract()) state.value.effectiveLocation else null

    fun removeLocation() {
        if (!canEditLocation() || state.value.effectiveLocation == null) return
        setLocationChange(if (state.value.savedLocation == null) {
            NoteLocationChange.Unchanged
        } else NoteLocationChange.Removed)
    }

    fun undoLocationChange() {
        if (canEditLocation()) setLocationChange(NoteLocationChange.Unchanged)
    }

    private fun setLocationChange(change: NoteLocationChange) {
        cancelAddressLookup()
        updateLocation(EditorLocationDraft(
            change = change, permissionCallbackPending = state.value.location.permissionCallbackPending
        ))
    }

    private fun updateLocation(draft: EditorLocationDraft) {
        mutableState.value = state.value.copy(location = draft)
    }

    fun beginPhotoViewing(key: String): Boolean {
        val photos = attachments.state.value
        if (!canInteract() || photos.viewerSources().none { it.key == key }) return false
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
        return canInteract() && canStageAttachments() &&
            attachments.state.value.effectiveCount < 10 && !hasUncertainUpload()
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
        location: NoteLocationChange = state.value.location.change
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

        cancelAddressLookup()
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
        if (!checkSession()) return@runOperation
        val remoteId = checkNotNull(apiNote.id)
        recordRemoteId(remoteId)
        if (!persistNote(apiNote, location)) return@runOperation
        if (!hasPendingAttachments()) {
            if (!state.value.location.unconfirmedSave) finish(EditorExit.SAVED)
            return@runOperation
        }

        val result = attachments.synchronise(ownerEmail, token)
        mutableState.value = state.value.copy(syncResult = result, attachmentProblem = result.problem)
        if (result.uploaded > 0 || result.deleted > 0 || result.problem?.kind == AttachmentProblemKind.UNCERTAIN_UPLOAD) {
            if (!refreshSavedNote(token, remoteId)) return@runOperation
        }
        if (result.isComplete && !state.value.location.unconfirmedSave) finish(EditorExit.SAVED)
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

    private suspend fun persistNote(
        apiNote: ApiNote,
        submittedLocation: NoteLocationChange = NoteLocationChange.Unchanged
    ): Boolean {
        if (!checkSession()) return false
        val authoritative = ApiNoteMapper.locationChange(apiNote) != NoteLocationChange.Unchanged
        val record = checkNotNull(ApiNoteMapper.toEntity(apiNote, ownerEmail))
        val stored = dao.storeRemoteNote(record, preserveLocation = !authoritative)
        if (!checkSession()) return false
        val draft = state.value.location
        val reconciled = when {
            authoritative -> EditorLocationDraft()
            submittedLocation != NoteLocationChange.Unchanged -> draft.copy(
                change = submittedLocation,
                reading = draft.reading.takeIf { draft.change == submittedLocation },
                unconfirmedSave = true
            )
            else -> draft
        }
        saved["localId"] = stored.id
        mutableState.value = state.value.copy(
            note = stored, location = reconciled.copy(permissionCallbackPending = draft.permissionCallbackPending)
        )
        return true
    }

    private suspend fun refreshSavedNote(token: String, remoteId: Long): Boolean {
        try {
            val response = api.getNote(token, remoteId)
            val note = response.body()?.note
            if (response.isSuccessful && note?.id == remoteId) {
                return persistNote(note)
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

    private fun operationsLocked(
        allowExternalSelection: Boolean = false,
        ignoreLocation: Boolean = false
    ): Boolean {
        val current = state.value
        return isViewingPhoto || current.busy || current.exit != null || current.sessionInvalidated ||
            attachments.state.value.isBusy || (!ignoreLocation && current.location.operation != null) ||
            (!allowExternalSelection && (current.capturePending || current.galleryPickerMode != null))
    }

    private fun runOperation(
        allowExternalSelection: Boolean = false,
        block: suspend () -> Unit
    ) = if (operationsLocked(allowExternalSelection)) null else {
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

    fun hasUnsavedChanges(title: String, content: String): Boolean {
        val current = state.value
        return current.hasUnsavedText(title, content) || hasPendingAttachments() ||
            current.creationUncertain || current.location.change != NoteLocationChange.Unchanged
    }

    private fun requireToken(): String? = tokenForOwner().takeUnless { state.value.sessionInvalidated }.also {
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
        cancelAddressLookup()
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
        stopObservingSession?.invoke()
        cancelLocation(showFeedback = false)
        cancelAddressLookup()
        captureFile()?.delete()
        super.onCleared()
    }
}
