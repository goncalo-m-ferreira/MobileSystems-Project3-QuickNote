package pt.goncalomferreira.quicknote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.util.LruCache
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.CreationExtras
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pt.goncalomferreira.quicknote.attachments.AttachmentProblem
import pt.goncalomferreira.quicknote.attachments.AttachmentProblemKind
import pt.goncalomferreira.quicknote.attachments.AttachmentState
import pt.goncalomferreira.quicknote.attachments.GalleryImportFailureReason
import pt.goncalomferreira.quicknote.attachments.GalleryImportResult
import pt.goncalomferreira.quicknote.attachments.GalleryPickerMode
import pt.goncalomferreira.quicknote.attachments.NoteAttachmentViewModel
import pt.goncalomferreira.quicknote.attachments.PhotoViewerAccount
import pt.goncalomferreira.quicknote.attachments.PhotoViewerDialogFragment
import pt.goncalomferreira.quicknote.attachments.PhotoViewerImageLoader
import pt.goncalomferreira.quicknote.attachments.PhotoViewerSource
import pt.goncalomferreira.quicknote.attachments.PhotoViewerViewModel
import pt.goncalomferreira.quicknote.attachments.decodeAttachment
import pt.goncalomferreira.quicknote.attachments.downloadAttachmentThumbnail
import pt.goncalomferreira.quicknote.auth.SessionManager
import pt.goncalomferreira.quicknote.data.AppDatabase
import pt.goncalomferreira.quicknote.dictation.AndroidDictationRecognizer
import pt.goncalomferreira.quicknote.dictation.DictationLanguage
import pt.goncalomferreira.quicknote.dictation.DictationPreferences
import pt.goncalomferreira.quicknote.dictation.DictationRecognizer
import pt.goncalomferreira.quicknote.dictation.dictationErrorMessage
import pt.goncalomferreira.quicknote.dictation.dictationIntent
import pt.goncalomferreira.quicknote.location.AndroidLocationAddressResolver
import pt.goncalomferreira.quicknote.location.FusedDeviceLocationProvider
import pt.goncalomferreira.quicknote.location.LocationAddressResolver
import pt.goncalomferreira.quicknote.location.LocationPermissionState
import pt.goncalomferreira.quicknote.location.openLocationInMaps
import pt.goncalomferreira.quicknote.model.NoteLocationChange
import pt.goncalomferreira.quicknote.network.ApiClient
import java.io.File

class NoteEditActivity : AppCompatActivity() {

    private data class PendingDictation(val language: DictationLanguage, var granted: Boolean? = null)

    private lateinit var dictationPreferences: DictationPreferences
    private var pendingDictation: PendingDictation? = null
    private var microphoneRequestInFlight = false
    private var dictationResumed = false
    private var recognition: DictationRecognizer? = null
    private val recognitionHandler = Handler(Looper.getMainLooper())
    private val recognitionTimeout = Runnable {
        if (recognition != null) {
            val showTimeout = canUseDictation()
            cancelDictation()
            if (showTimeout) toast(R.string.speech_recognition_timeout)
        }
    }
    private lateinit var editTextConteudo: EditText
    private lateinit var editTextTitulo: EditText
    private lateinit var buttonGuardar: Button
    private lateinit var buttonEliminar: Button
    private lateinit var buttonDitado: MaterialButton
    private lateinit var buttonDictationLanguage: Button
    private lateinit var buttonCamera: Button
    private lateinit var buttonGallery: Button
    private lateinit var refreshButton: Button
    private lateinit var attachmentStrip: LinearLayout
    private lateinit var editor: NoteEditorViewModel
    private lateinit var photoViewer: PhotoViewerViewModel
    internal val photoViewerForDialog get() = if (::photoViewer.isInitialized) photoViewer else null
    internal val photoViewerAttachmentState get() = editor.attachments.state
    private lateinit var sessionManager: SessionManager
    private lateinit var ownerEmail: String

    private var textInitialized = false
    private var renderedRows: List<AttachmentRow>? = null
    private var thumbnailRefreshNeeded = false
    private val thumbnails = LruCache<String, Bitmap>(12)
    private val thumbnailRequests = MutableStateFlow(emptyList<ThumbnailRequest>())

    private data class AttachmentRow(
        val key: String,
        val remoteId: String? = null,
        val localId: String? = null,
        val file: File? = null,
        val marked: Boolean = false,
        val uploadProblem: AttachmentProblemKind? = null
    )

    private data class ThumbnailRequest(
        val row: AttachmentRow,
        val image: ImageView,
        val status: TextView
    )

    private val requestPermissionLauncher = registerForActivityResult(
        microphonePermissionContractForTest ?: ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        microphoneRequestInFlight = false
        pendingDictation?.granted = isGranted
        completeMicrophonePermission()
        updateDictationControls()
    }

    private lateinit var locationPermissionLauncher: ActivityResultLauncher<Array<String>>

    private val takePictureLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        if (::editor.isInitialized) editor.completeCapture(success)
    }

    private val pickSinglePhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (::editor.isInitialized) {
            editor.completeGallerySelection(GalleryPickerMode.SINGLE, applicationContext.contentResolver, listOfNotNull(uri))
        }
    }

    private val pickMultiplePhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        if (::editor.isInitialized) {
            editor.completeGallerySelection(GalleryPickerMode.MULTIPLE, applicationContext.contentResolver, uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val context = applicationContext
        sessionManager = SessionManager(context)
        val account = sessionManager.getUserEmail()
        if (account.isNullOrBlank() || sessionManager.getAuthorizationHeader() == null) {
            redirectToLogin()
            return
        }
        ownerEmail = account

        val accountSession = sessionManager
        val sessionRevision = accountSession.sessionRevision()
        val cache = context.cacheDir
        val api = ApiClient.apiService
        val dao = AppDatabase.getDatabase(context).noteDao()
        val editorNoteId = intent.getLongExtra("NOTE_ID", -1).takeIf { it > 0 }
        val attachments = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                checkNotNull(modelClass.cast(NoteAttachmentViewModel(api, cache, account)))
        })[NoteAttachmentViewModel::class.java]
        editor = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                checkNotNull(modelClass.cast(NoteEditorViewModel(
                    extras.createSavedStateHandle(), dao, cache, account, editorNoteId,
                    {
                        accountSession.getAuthorizationHeader().takeIf {
                            accountSession.getUserEmail() == account && accountSession.sessionRevision() == sessionRevision
                        }
                    },
                    attachments, api,
                    locationAccessForTest ?: EditorLocationAccess(FusedDeviceLocationProvider.create(context)) {
                        LocationPermissionState.current(context)
                    },
                    accountSession::observeSessionAccess,
                    addressResolverForTest ?: if (locationAccessForTest == null) {
                        AndroidLocationAddressResolver.create(context)
                    } else null
                )))
        })[NoteEditorViewModel::class.java]

        if (!editor.belongsToAccount(account) || !editor.checkSession()) {
            finish()
            return
        }

        locationPermissionLauncher = activityResultRegistry.register(
            editor.locationPermissionKey,
            this,
            locationPermissionContractForTest ?: ActivityResultContracts.RequestMultiplePermissions()
        ) {
            if (!isFinishing) editor.onLocationPermissionResult()
        }

        val viewerLoader = PhotoViewerImageLoader(api, cache)
        photoViewer = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                checkNotNull(modelClass.cast(PhotoViewerViewModel(
                    extras.createSavedStateHandle(), attachments,
                    {
                        val email = accountSession.getUserEmail()
                        val token = accountSession.getAuthorizationHeader()
                        if (email != null && token != null) PhotoViewerAccount(email, token) else null
                    },
                    viewerLoader::load
                )))
        })[PhotoViewerViewModel::class.java]

        dictationPreferences = DictationPreferences(context)
        microphoneRequestInFlight = savedInstanceState?.getBoolean(MICROPHONE_REQUEST_IN_FLIGHT) ?: false
        textInitialized = savedInstanceState?.getBoolean("textInitialized") ?: false
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
        )
        setContentView(R.layout.activity_note_edit)
        val document = findViewById<View>(R.id.main)
        if (savedInstanceState == null) document.requestFocus()
        ViewCompat.setOnApplyWindowInsetsListener(document) { view, insets ->
            applyNoteEditorInsets(view, insets)
            insets
        }

        editTextTitulo = findViewById<EditText>(R.id.editTextTitulo).apply {
            // Wrap visually while retaining the title's single-line input contract with the IME.
            maxLines = Int.MAX_VALUE
            setHorizontallyScrolling(false)
        }
        editTextConteudo = findViewById(R.id.editTextConteudo)
        buttonGuardar = findViewById(R.id.buttonGuardar)
        buttonEliminar = findViewById(R.id.buttonEliminar)
        buttonDitado = findViewById(R.id.buttonDitado)
        buttonDictationLanguage = findViewById(R.id.buttonDictationLanguage)
        updateDictationLanguageLabel()
        buttonCamera = findViewById(R.id.buttonCamera)
        buttonGallery = findViewById(R.id.buttonGallery)
        refreshButton = findViewById(R.id.attachmentRefresh)
        attachmentStrip = findViewById(R.id.attachmentStrip)
        findViewById<View>(R.id.buttonBack).setOnClickListener { requestLeave() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = requestLeave()
        })
        buttonDitado.setOnClickListener { checkSpeechAndStart() }
        buttonDictationLanguage.setOnClickListener { showDictationLanguages() }
        buttonCamera.setOnClickListener { launchCamera() }
        buttonGallery.setOnClickListener { launchGallery() }
        buttonGuardar.setOnClickListener { saveNote() }
        ViewCompat.setAccessibilityHeading(findViewById(R.id.textViewEditorTitulo), true)
        ViewCompat.setAccessibilityHeading(findViewById(R.id.locationHeading), true)
        ViewCompat.setAccessibilityHeading(findViewById(R.id.attachmentsHeading), true)
        findViewById<View>(R.id.locationRequest).setOnClickListener {
            if (editor.canRequestLocation()) {
                cancelDictation()
                if (editor.requestLocation(showLocationPermissionRationale())) launchLocationPermission()
            }
        }
        findViewById<View>(R.id.locationRemove).setOnClickListener {
            cancelDictation()
            editor.removeLocation()
        }
        findViewById<View>(R.id.locationUndo).setOnClickListener {
            cancelDictation()
            editor.undoLocationChange()
        }
        findViewById<View>(R.id.locationFindAddress).setOnClickListener {
            if (editor.state.value.location.addressLookup == EditorAddressLookup.FINDING) editor.cancelAddressLookup()
            else {
                cancelDictation()
                editor.findAddress()
            }
        }
        findViewById<View>(R.id.locationOpenMaps).setOnClickListener { openMaps() }
        findViewById<View>(R.id.locationCancel).setOnClickListener { editor.cancelLocation() }
        findViewById<View>(R.id.locationContinue).setOnClickListener {
            if (editor.continueLocationPermission()) launchLocationPermission()
        }
        findViewById<View>(R.id.locationSettings).setOnClickListener {
            if (editor.canInteract()) {
                cancelDictation()
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        }
        buttonEliminar.setOnClickListener {
            cancelDictation()
            MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_QuickNote_Editorial_Dialog)
                .setTitle(R.string.delete_note)
                .setMessage(R.string.delete_note_confirmation)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete_note) { _, _ -> editor.deleteNote() }
                .showDestructiveDialog()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(editor.state, attachments.state) { note, photos -> note to photos }.collect { (note, photos) ->
                        render(note, photos)
                        if (!isFinishing) showGalleryFeedback()
                    }
                }
                launch {
                    thumbnailRequests.collectLatest { requests ->
                        for (request in requests) loadThumbnail(request)
                    }
                }
            }
        }
        render(editor.state.value, attachments.state.value)
    }

    override fun onStart() {
        super.onStart()
        if (::editor.isInitialized && !editor.checkSession()) finish()
    }

    override fun onPostResume() {
        super.onPostResume()
        dictationResumed = true
        if (::editor.isInitialized && !isFinishing) editor.onEditorResumed()
        if (::buttonDictationLanguage.isInitialized) updateDictationLanguageLabel()
        completeMicrophonePermission()
        updateDictationControls()
    }

    override fun onPause() {
        dictationResumed = false
        if (recognition != null) cancelDictation()
        if (::editor.isInitialized) editor.onEditorPaused()
        super.onPause()
    }

    override fun onStop() {
        cancelDictation()
        if (::editor.isInitialized) editor.onEditorStopped(isChangingConfigurations)
        super.onStop()
    }

    private fun showLocationPermissionRationale(): Boolean =
        shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun launchLocationPermission() {
        try {
            locationPermissionLauncher.launch(LocationPermissionState.foregroundPermissions())
        } catch (_: RuntimeException) {
            editor.onLocationPermissionLaunchFailed()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("textInitialized", textInitialized)
        outState.putBoolean(MICROPHONE_REQUEST_IN_FLIGHT, microphoneRequestInFlight)
    }

    private fun launchCamera() {
        val file = editor.beginCapture() ?: return
        cancelDictation()
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            takePictureLauncher.launch(uri)
        } catch (_: RuntimeException) {
            editor.completeCapture(success = false, launchFailed = true)
        }
    }

    private fun launchGallery() {
        val mode = editor.beginGallerySelection() ?: return
        cancelDictation()
        val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        try {
            when (mode) {
                GalleryPickerMode.SINGLE -> pickSinglePhoto.launch(request)
                GalleryPickerMode.MULTIPLE -> pickMultiplePhotos.launch(request)
            }
        } catch (_: RuntimeException) {
            editor.galleryLaunchFailed(mode)
        }
    }

    private fun showGalleryFeedback() {
        val result = editor.consumeGalleryImportResult() ?: return
        val message = result.feedback(resources)
        if (result.failures.isNotEmpty() || result.skippedForCapacity > 0 || result.skippedDuplicates > 0) {
            MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_QuickNote_Editorial_Dialog)
                .setTitle(R.string.gallery_import_summary)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        } else {
            Snackbar.make(findViewById(R.id.main), message, Snackbar.LENGTH_LONG)
                .setAnchorView(R.id.layoutBottomBar)
                .show()
        }
    }

    private fun saveNote() {
        val title = editTextTitulo.text.toString().trim()
        val content = editTextConteudo.text.toString().trim()
        if (title.isEmpty()) {
            editTextTitulo.error = getString(R.string.note_title_required)
            return
        }
        if (content.isEmpty()) {
            editTextConteudo.error = getString(R.string.note_content_required)
            return
        }
        cancelDictation()
        editor.save(title, content)
    }

    private fun render(note: NoteEditorState, photos: AttachmentState) {
        if (note.sessionInvalidated || sessionManager.getUserEmail() != ownerEmail) {
            cancelDictation()
            finish()
            return
        }
        note.exit?.let {
            cancelDictation()
            if (!isFinishing) {
                toast(when (it) {
                    EditorExit.SAVED -> R.string.note_saved
                    EditorExit.DELETED -> R.string.note_deleted
                    EditorExit.MISSING -> R.string.note_not_found
                })
                finish()
            }
            return
        }
        if (!textInitialized && (note.note != null || !note.busy)) {
            note.note?.let {
                editTextTitulo.setText(it.title)
                editTextConteudo.setText(it.content)
            }
            textInitialized = true
        }
        if (note.note != null || photos.remoteNoteId != null) {
            findViewById<TextView>(R.id.textViewEditorTitulo).setText(R.string.editor_edit_note_title)
        }
        val enabled = editor.canInteract()
        renderLocation(note)
        val uncertain = photos.pendingUploads.any { it.problem?.kind == AttachmentProblemKind.UNCERTAIN_UPLOAD }
        buttonGuardar.isEnabled = enabled && !note.creationUncertain
        buttonEliminar.isVisible = note.note != null
        buttonEliminar.isEnabled = enabled
        if (!enabled) cancelDictation() else updateDictationControls()
        // Keep typing and scrolling available while a location is being acquired.
        val textEnabled = note.ready && !note.busy && !note.capturePending &&
            note.galleryPickerMode == null && !photos.isBusy && !editor.isViewingPhoto
        editTextTitulo.isEnabled = textEnabled
        editTextConteudo.isEnabled = textEnabled
        val canAdd = enabled && editor.canAddAttachment()
        buttonCamera.isEnabled = canAdd
        buttonGallery.isEnabled = canAdd

        findViewById<TextView>(R.id.attachmentCount).text = when {
            uncertain -> getString(R.string.attachment_count_uncertain, photos.effectiveCount)
            photos.remoteNoteId != null && !photos.metadataLoaded -> getString(R.string.attachment_count_unknown)
            else -> getString(R.string.attachment_count, photos.effectiveCount)
        }
        val attachmentProblem = note.attachmentProblem
            ?: photos.pendingUploads.firstNotNullOfOrNull { it.problem }
            ?: photos.deletionProblems.values.firstOrNull()
            ?: photos.loadProblem
        val authRequired = note.notice == EditorNotice.AUTHENTICATION ||
            attachmentProblem?.kind == AttachmentProblemKind.AUTHENTICATION
        refreshButton.isVisible = authRequired || (photos.remoteNoteId != null &&
            (photos.loadProblem != null || attachmentProblem?.kind in setOf(AttachmentProblemKind.NOT_FOUND, AttachmentProblemKind.LIMIT_REACHED) ||
                uncertain || thumbnailRefreshNeeded))
        refreshButton.isEnabled = enabled
        refreshButton.setText(if (authRequired) R.string.login_button else R.string.attachment_refresh)
        refreshButton.setOnClickListener {
            if (authRequired) requestLeave(signIn = true)
            else {
                thumbnails.evictAll()
                thumbnailRefreshNeeded = false
                renderedRows = null
                cancelDictation()
                editor.refreshAttachments()
            }
        }

        val rows = photos.remotePhotos.map {
            AttachmentRow("remote:${it.id}:${it.createdAt}:${it.mimeType}", remoteId = it.id, marked = it.id in photos.pendingDeletions)
        } + photos.pendingUploads.map {
            AttachmentRow("local:${it.localId}", localId = it.localId, file = it.file,
                uploadProblem = it.problem?.kind)
        }
        renderRows(rows, enabled, photos.effectiveCount < 10)
        val status = mutableListOf<String>()
        note.syncResult?.takeIf { !it.isComplete }?.let {
            status += getString(R.string.attachment_partial, it.uploaded, it.deleted,
                photos.pendingUploads.size + photos.pendingDeletions.size)
        }
        if (uncertain) status += getString(R.string.attachment_uncertain)
        if (attachmentProblem != null && attachmentProblem.kind != AttachmentProblemKind.UNCERTAIN_UPLOAD) {
            status += attachmentMessage(attachmentProblem, photos.loadProblem == attachmentProblem)
        } else if (photos.loadProblem != null && photos.loadProblem != attachmentProblem) {
            status += attachmentMessage(photos.loadProblem, loadingList = true)
        }
        if (note.creationUncertain && !note.busy) status += getString(R.string.note_create_uncertain)
        note.notice?.takeUnless { it == EditorNotice.CREATE_UNCERTAIN }?.let { status += getString(noticeMessage(it)) }
        if (!uncertain && photos.effectiveCount >= 10) status += getString(R.string.attachment_capacity_reached)
        val progress = when {
            note.galleryImporting -> R.string.gallery_preparing
            note.galleryPickerMode != null -> R.string.gallery_waiting
            note.busy || photos.isBusy -> R.string.attachment_working
            else -> null
        }
        progress?.let { status.add(0, getString(it)) }
        if (status.isEmpty()) {
            if (rows.isEmpty()) status += getString(R.string.attachment_empty)
        }
        findViewById<TextView>(R.id.attachmentStatus).apply {
            isVisible = status.isNotEmpty()
            text = status.distinct().joinToString("\n")
        }
    }

    private fun renderLocation(note: NoteEditorState) {
        val draft = note.location
        val location = note.effectiveLocation
        val approximate = draft.reading?.permission == LocationPermissionState.APPROXIMATE
        findViewById<TextView>(R.id.locationDetails).text = when {
            location != null -> getString(
                if (approximate) R.string.location_coordinates_approximate else R.string.location_coordinates,
                location.latitude, location.longitude
            )
            draft.change == NoteLocationChange.Removed -> getString(R.string.location_pending_removal)
            else -> getString(R.string.location_empty)
        }
        findViewById<TextView>(R.id.locationAddress).apply {
            isVisible = location?.address != null
            text = location?.address
        }
        findViewById<TextView>(R.id.locationAccuracy).apply {
            val accuracy = draft.reading?.accuracyMetres
            val details = listOfNotNull(
                getString(R.string.location_approximate).takeIf { approximate },
                accuracy?.let { getString(R.string.location_accuracy, it) }
            )
            isVisible = details.isNotEmpty()
            text = details.joinToString("\n")
        }
        val status = when {
            draft.operation == EditorLocationOperation.RATIONALE -> R.string.location_permission_rationale
            draft.operation == EditorLocationOperation.ACQUIRING -> R.string.location_acquiring
            draft.operation != null || draft.permissionCallbackPending -> R.string.location_waiting_permission
            draft.unconfirmedSave -> R.string.location_save_unconfirmed
            draft.change is NoteLocationChange.Replaced -> R.string.location_pending_save
            else -> null
        }
        findViewById<TextView>(R.id.locationStatus).apply {
            isVisible = status != null
            text = status?.let { getString(it) }
        }
        findViewById<TextView>(R.id.locationFeedback).apply {
            val feedback = draft.feedback?.let { getString(locationFeedbackMessage(it)) }
            isVisible = feedback != null
            text = if (feedback != null && location != null && draft.feedback != EditorLocationFeedback.CANCELLED) {
                getString(R.string.location_retained, feedback)
            } else feedback
        }
        val findingAddress = draft.addressLookup == EditorAddressLookup.FINDING
        val addressStatus = when (draft.addressLookup) {
            EditorAddressLookup.FINDING -> R.string.address_finding
            EditorAddressLookup.UNAVAILABLE -> if (location?.address == null) R.string.address_unavailable
                else R.string.address_previous_kept
            null -> null
        }
        findViewById<TextView>(R.id.locationAddressStatus).apply {
            isVisible = location != null && addressStatus != null
            text = addressStatus?.let { getString(it) }
        }
        findViewById<Button>(R.id.locationFindAddress).apply {
            isVisible = location != null && (location.address == null || draft.addressLookup != null)
            isEnabled = findingAddress || editor.canFindAddress()
            setText(when (draft.addressLookup) {
                EditorAddressLookup.FINDING -> R.string.address_cancel
                EditorAddressLookup.UNAVAILABLE -> R.string.address_retry
                null -> R.string.address_find
            })
        }
        findViewById<View>(R.id.locationOpenMaps).apply {
            isVisible = location != null
            isEnabled = editor.canInteract()
        }
        val canEdit = editor.canEditLocation()
        findViewById<Button>(R.id.locationRequest).apply {
            isVisible = draft.operation == null
            isEnabled = editor.canRequestLocation()
            setText(if (location == null && draft.change != NoteLocationChange.Removed) {
                R.string.location_add
            } else R.string.location_replace)
        }
        findViewById<View>(R.id.locationRemove).apply {
            isVisible = draft.operation == null && location != null
            isEnabled = canEdit
        }
        findViewById<View>(R.id.locationUndo).apply {
            isVisible = draft.operation == null && draft.change != NoteLocationChange.Unchanged
            isEnabled = canEdit
        }
        findViewById<View>(R.id.locationCancel).isVisible = draft.operation != null
        findViewById<View>(R.id.locationContinue).isVisible = draft.operation == EditorLocationOperation.RATIONALE
        findViewById<View>(R.id.locationSettings).apply {
            isVisible = draft.operation == null && draft.feedback == EditorLocationFeedback.PERMISSION_DENIED &&
                !showLocationPermissionRationale()
            isEnabled = canEdit
        }
    }

    private fun openMaps() {
        if (isFinishing || isDestroyed) return
        val location = editor.locationForMap() ?: return
        cancelDictation()
        if (openLocationInMaps(location, mapLaunchForTest ?: { startActivity(it) })) {
            editor.cancelAddressLookup()
        } else {
            toast(R.string.location_map_unavailable)
        }
    }

    private fun locationFeedbackMessage(feedback: EditorLocationFeedback): Int = when (feedback) {
        EditorLocationFeedback.PERMISSION_DENIED -> R.string.location_permission_denied
        EditorLocationFeedback.PERMISSION_CHANGED -> R.string.location_permission_changed
        EditorLocationFeedback.DISABLED -> R.string.location_services_disabled
        EditorLocationFeedback.PLAY_SERVICES -> R.string.location_play_services_unavailable
        EditorLocationFeedback.UNAVAILABLE -> R.string.location_unavailable
        EditorLocationFeedback.TIMEOUT -> R.string.location_timeout
        EditorLocationFeedback.INVALID -> R.string.location_invalid
        EditorLocationFeedback.FAILED -> R.string.location_failed
        EditorLocationFeedback.CANCELLED -> R.string.location_cancelled
    }

    private fun openPhotoViewer(key: String) {
        val fragments = supportFragmentManager
        if (fragments.isStateSaved || fragments.findFragmentByTag(PhotoViewerDialogFragment.TAG) != null ||
            !editor.beginPhotoViewing(key)
        ) return
        cancelDictation()
        photoViewer.open(key)
        try {
            PhotoViewerDialogFragment().showNow(fragments, PhotoViewerDialogFragment.TAG)
        } catch (_: IllegalStateException) {
            closePhotoViewer()
        }
    }

    internal fun closePhotoViewer() {
        photoViewerForDialog?.close()
        if (::editor.isInitialized) {
            editor.endPhotoViewing()
            if (::buttonCamera.isInitialized && !isFinishing) {
                render(editor.state.value, editor.attachments.state.value)
            }
        }
    }

    internal fun observePhotoViewerAccess(onChanged: () -> Unit): () -> Unit =
        sessionManager.observeSessionAccess(onChanged)

    private fun renderRows(rows: List<AttachmentRow>, enabled: Boolean, canUndo: Boolean) {
        findViewById<View>(R.id.attachmentScroll).isVisible = rows.isNotEmpty()
        if (rows != renderedRows) {
            renderedRows = rows
            attachmentStrip.removeAllViews()
            thumbnailRequests.value = rows.mapIndexed { index, row ->
                val item = layoutInflater.inflate(R.layout.item_note_attachment, attachmentStrip, false)
                val image = item.findViewById<ImageView>(R.id.attachmentThumbnail)
                val caption = item.findViewById<TextView>(R.id.attachmentThumbnailStatus)
                image.clipToOutline = true
                image.tag = row.key
                image.alpha = if (row.marked) 0.45f else 1f
                val viewerSource = when {
                    row.marked -> null
                    row.remoteId != null -> PhotoViewerSource.Remote(row.remoteId)
                    row.localId != null && row.file != null -> PhotoViewerSource.Pending(row.localId, row.file)
                    else -> null
                }
                image.bindPhotoViewerClick(viewerSource, ::openPhotoViewer)
                image.contentDescription = getString(
                    when {
                        row.marked -> R.string.attachment_marked_description
                        row.localId != null -> R.string.attachment_pending_description
                        else -> R.string.attachment_photo_description
                    }, index + 1
                )
                item.findViewById<TextView>(R.id.attachmentItemState).apply {
                    val stateLabel = when {
                        row.marked -> R.string.attachment_state_removed
                        row.uploadProblem == AttachmentProblemKind.UNCERTAIN_UPLOAD -> R.string.attachment_state_unconfirmed
                        row.uploadProblem != null -> R.string.attachment_state_failed
                        row.localId != null -> R.string.attachment_state_pending
                        else -> null
                    }
                    isVisible = stateLabel != null
                    stateLabel?.let(::setText)
                }
                item.findViewById<Button>(R.id.attachmentItemAction).apply {
                    setText(if (row.marked) R.string.attachment_undo else R.string.attachment_remove)
                    contentDescription = getString(
                        if (row.marked) R.string.attachment_undo_description else R.string.attachment_remove_description,
                        index + 1
                    )
                    setOnClickListener {
                        cancelDictation()
                        when {
                            row.localId != null -> editor.removePending(row.localId)
                            row.marked && row.remoteId != null -> editor.undoDeletion(row.remoteId)
                            row.remoteId != null -> editor.markForDeletion(row.remoteId)
                        }
                    }
                }
                item.findViewById<Button>(R.id.attachmentItemRetry).apply {
                    isVisible = row.uploadProblem == AttachmentProblemKind.UNCERTAIN_UPLOAD
                    if (isVisible) setOnClickListener { confirmUploadRetry(checkNotNull(row.localId)) }
                }
                attachmentStrip.addView(item)
                ThumbnailRequest(row, image, caption)
            }
        }
        rows.forEachIndexed { index, row ->
            val item = attachmentStrip.getChildAt(index)
            item.findViewById<ImageView>(R.id.attachmentThumbnail).isEnabled = enabled && !row.marked
            item.findViewById<Button>(R.id.attachmentItemAction).isEnabled = enabled && (!row.marked || canUndo)
            item.findViewById<Button>(R.id.attachmentItemRetry).isEnabled = enabled
        }
    }

    private suspend fun loadThumbnail(request: ThumbnailRequest) {
        val row = request.row
        val initialOwner = sessionManager.getUserEmail()
        if (initialOwner != ownerEmail) return
        val dimension = resources.getDimensionPixelSize(R.dimen.editor_thumbnail_width).coerceIn(120, 480)
        val bitmap = thumbnails.get(row.key) ?: try {
            if (row.file != null) {
                withContext(Dispatchers.IO) { decodeAttachment(row.file, dimension) }
            } else {
                val noteId = editor.attachments.state.value.remoteNoteId ?: return
                val token = sessionManager.getAuthorizationHeader() ?: return
                downloadAttachmentThumbnail(ApiClient.apiService, token, noteId, checkNotNull(row.remoteId), cacheDir, dimension)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (sessionManager.getUserEmail() != ownerEmail ||
            thumbnailRequests.value.none { it.image === request.image } || request.image.tag != row.key
        ) return
        if (bitmap == null) {
            request.status.setText(R.string.attachment_thumbnail_error)
            request.status.isVisible = true
            if (row.remoteId != null && !thumbnailRefreshNeeded) {
                thumbnailRefreshNeeded = true
                render(editor.state.value, editor.attachments.state.value)
            }
        } else {
            thumbnails.put(row.key, bitmap)
            request.image.setImageBitmap(bitmap)
            request.status.isVisible = false
        }
    }

    private fun confirmUploadRetry(localId: String) {
        cancelDictation()
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_QuickNote_Editorial_Dialog)
            .setTitle(R.string.attachment_retry_title)
            .setMessage(R.string.attachment_retry_confirmation)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.attachment_retry) { _, _ -> editor.approveUploadRetry(localId) }
            .show()
    }

    private fun requestLeave(signIn: Boolean = false) {
        if (!::editor.isInitialized) return
        cancelDictation()
        editor.cancelLocation(showFeedback = false)
        val note = editor.state.value
        val photos = editor.attachments.state.value
        if (note.busy || note.capturePending || photos.isBusy) {
            toast(R.string.attachment_working)
            return
        }
        val leave = {
            editor.cancelAddressLookup()
            if (note.galleryPickerMode != null) editor.cancelGallerySelection()
            if (signIn) redirectToLogin() else finish()
        }
        if (!editor.hasUnsavedChanges(editTextTitulo.text.toString(), editTextConteudo.text.toString())) {
            leave()
        } else {
            MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_QuickNote_Editorial_Dialog)
                .setTitle(R.string.attachment_discard_title)
                .setMessage(R.string.attachment_discard_confirmation)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.attachment_discard) { _, _ -> leave() }
                .showDestructiveDialog()
        }
    }

    private fun MaterialAlertDialogBuilder.showDestructiveDialog() {
        show().getButton(AlertDialog.BUTTON_POSITIVE)
            .setTextColor(ContextCompat.getColor(context, R.color.quicknote_error))
    }

    private fun attachmentMessage(problem: AttachmentProblem, loadingList: Boolean): String = getString(when (problem.kind) {
        AttachmentProblemKind.AUTHENTICATION, AttachmentProblemKind.ACCOUNT_CHANGED -> R.string.attachment_sign_in
        AttachmentProblemKind.NOT_FOUND ->
            if (loadingList) R.string.attachment_note_unavailable else R.string.attachment_not_found
        AttachmentProblemKind.INVALID_REQUEST -> R.string.attachment_invalid
        AttachmentProblemKind.LIMIT_REACHED -> R.string.attachment_limit
        AttachmentProblemKind.TOO_LARGE -> R.string.attachment_too_large
        AttachmentProblemKind.LOCAL_FILE -> R.string.attachment_file_missing
        AttachmentProblemKind.NETWORK_ERROR -> R.string.error_connection
        AttachmentProblemKind.UNCERTAIN_UPLOAD -> R.string.attachment_uncertain
        else -> R.string.error_photo_load
    })

    private fun noticeMessage(notice: EditorNotice): Int = when (notice) {
        EditorNotice.CAMERA -> R.string.attachment_camera_error
        EditorNotice.GALLERY_PICKER -> R.string.gallery_launch_error
        EditorNotice.AUTHENTICATION -> R.string.attachment_sign_in
        EditorNotice.SERVER -> R.string.error_server
        EditorNotice.CONNECTION -> R.string.error_connection
        EditorNotice.INVALID_NOTE -> R.string.error_invalid_data
        EditorNotice.NOTE_MISSING -> R.string.error_note_not_found_server
        EditorNotice.LEGACY_NOTE -> R.string.error_legacy_note_operation
        EditorNotice.CACHE_REFRESH -> R.string.attachment_cache_refresh_error
        EditorNotice.CREATE_UNCERTAIN -> R.string.note_create_uncertain
        EditorNotice.ATTACHMENT_LIMIT -> R.string.attachment_limit
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun redirectToLogin() {
        sessionManager.clearSession()
        startActivity(Intent(this, LoginActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        })
        finish()
    }

    private fun showDictationLanguages() {
        if (!canUseDictation() || dictationInProgress()) return
        val languages = DictationLanguage.entries
        var selected = dictationPreferences.language
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_QuickNote_Editorial_Dialog)
            .setTitle(R.string.dictation_language_title)
            .setSingleChoiceItems(
                languages.map { getString(it.displayNameRes) }.toTypedArray(),
                selected.ordinal
            ) { _, which -> selected = languages[which] }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (canUseDictation() && !dictationInProgress()) {
                    dictationPreferences.language = selected
                    updateDictationLanguageLabel()
                }
            }
            .show()
    }

    private fun updateDictationLanguageLabel() {
        val language = dictationPreferences.language
        val code = when (language) {
            DictationLanguage.PORTUGUESE_PORTUGAL -> "PT"
            DictationLanguage.ENGLISH_UNITED_KINGDOM -> "EN"
            DictationLanguage.POLISH_POLAND -> "PL"
        }
        buttonDictationLanguage.text = getString(R.string.dictation_language_short, code)
        buttonDictationLanguage.contentDescription =
            getString(R.string.dictation_language_description, getString(language.displayNameRes))
    }

    private fun canUseDictation(): Boolean =
        dictationResumed && !isFinishing && !isDestroyed && editor.canInteract()

    private fun dictationInProgress(): Boolean =
        microphoneRequestInFlight || pendingDictation != null || recognition != null

    private fun updateDictationControls() {
        if (!::buttonDictationLanguage.isInitialized) return
        val enabled = canUseDictation() && !dictationInProgress()
        buttonDitado.isEnabled = enabled
        buttonDictationLanguage.isEnabled = enabled
        val listening = recognition != null
        if (buttonDitado.isSelected != listening) {
            buttonDitado.isSelected = listening
            buttonDitado.setIconResource(if (listening) R.drawable.editor_mic_listening else R.drawable.ic_editorial_mic)
            buttonDitado.contentDescription = getString(if (listening) R.string.listening else R.string.note_dictate)
        }
    }

    private fun hasMicrophonePermission(): Boolean =
        microphonePermissionForTest?.invoke() ?: (
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )

    private fun isSpeechAvailable(): Boolean =
        recognizerFactoryForTest != null || SpeechRecognizer.isRecognitionAvailable(this)

    private fun checkSpeechAndStart() {
        if (!canUseDictation() || dictationInProgress()) return
        if (!isSpeechAvailable()) {
            toast(R.string.speech_not_available)
            return
        }

        val language = dictationPreferences.language
        if (hasMicrophonePermission()) {
            startDictation(language)
            return
        }
        pendingDictation = PendingDictation(language)
        microphoneRequestInFlight = true
        updateDictationControls()
        try {
            requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } catch (_: RuntimeException) {
            microphoneRequestInFlight = false
            cancelDictation()
            toast(R.string.microphone_permission_required)
        }
    }

    private fun completeMicrophonePermission() {
        val pending = pendingDictation ?: return
        val granted = pending.granted ?: return
        if (!dictationResumed) return
        pendingDictation = null
        if (canUseDictation()) {
            if (granted && hasMicrophonePermission()) startDictation(pending.language)
            else toast(R.string.microphone_permission_required)
        }
    }

    private fun startDictation(language: DictationLanguage) {
        if (!canUseDictation() || recognition != null) return
        if (!isSpeechAvailable()) {
            toast(R.string.speech_not_available)
            return
        }
        try {
            val attempt = recognizerFactoryForTest?.invoke(this) ?: AndroidDictationRecognizer(this)
            recognition = attempt
            recognitionHandler.postDelayed(
                recognitionTimeout,
                recognitionTimeoutMillisForTest ?: RECOGNITION_TIMEOUT_MILLIS
            )
            updateDictationControls()
            attempt.start(
                dictationIntent(language),
                onReady = {
                    if (recognition === attempt && canUseDictation()) toast(R.string.listening)
                },
                onResult = { text ->
                    if (finishRecognition(attempt)) {
                        if (text.isNullOrBlank()) toast(R.string.speech_no_match)
                        else appendRecognizedText(text)
                    }
                },
                onError = { error ->
                    if (finishRecognition(attempt)) toast(dictationErrorMessage(error))
                }
            )
        } catch (_: SecurityException) {
            cancelDictation()
            toast(R.string.microphone_permission_required)
        } catch (_: RuntimeException) {
            cancelDictation()
            toast(R.string.speech_recognition_error)
        }
    }

    private fun finishRecognition(attempt: DictationRecognizer): Boolean {
        if (recognition !== attempt) return false
        val canApplyResult = canUseDictation()
        recognitionHandler.removeCallbacks(recognitionTimeout)
        recognition = null
        attempt.destroy()
        updateDictationControls()
        return canApplyResult
    }

    private fun cancelDictation() {
        recognitionHandler.removeCallbacks(recognitionTimeout)
        pendingDictation = null
        // The permission dialog still owns its result, even if its dictation action was abandoned.
        val attempt = recognition
        recognition = null
        if (attempt != null) {
            try {
                attempt.cancel()
            } finally {
                attempt.destroy()
            }
        }
        updateDictationControls()
    }

    private fun appendRecognizedText(recognizedText: String) {
        if (recognizedText.isBlank() || !editor.canInteract()) return

        val existingText = editTextConteudo.text.toString()

        val newText = if (existingText.isEmpty()) {
            recognizedText
        } else if (existingText.endsWith(" ") || existingText.endsWith("\n")) {
            existingText + recognizedText
        } else {
            "$existingText $recognizedText"
        }

        editTextConteudo.setText(newText)
        editTextConteudo.setSelection(editTextConteudo.text.length)
    }

    override fun onDestroy() {
        if (::editor.isInitialized && !isChangingConfigurations) {
            editor.cancelLocation(showFeedback = false)
            editor.cancelAddressLookup()
        }
        cancelDictation()
        super.onDestroy()
    }

    internal companion object {
        private const val MICROPHONE_REQUEST_IN_FLIGHT = "microphoneRequestInFlight"
        private const val RECOGNITION_TIMEOUT_MILLIS = 60_000L

        @VisibleForTesting
        var recognitionTimeoutMillisForTest: Long? = null

        @VisibleForTesting
        var recognizerFactoryForTest: ((Context) -> DictationRecognizer)? = null

        @VisibleForTesting
        var microphonePermissionForTest: (() -> Boolean)? = null

        @VisibleForTesting
        var microphonePermissionContractForTest: ActivityResultContract<String, Boolean>? = null

        @VisibleForTesting
        var locationAccessForTest: EditorLocationAccess? = null

        @VisibleForTesting
        var locationPermissionContractForTest: ActivityResultContract<Array<String>, Map<String, Boolean>>? = null

        @VisibleForTesting
        var addressResolverForTest: LocationAddressResolver? = null

        @VisibleForTesting
        var mapLaunchForTest: ((Intent) -> Unit)? = null
    }
}

internal fun GalleryImportResult.feedback(resources: Resources): String = buildList {
    add(resources.getQuantityString(R.plurals.gallery_imported, imported, imported))
    if (failures.isNotEmpty()) {
        add(resources.getQuantityString(R.plurals.gallery_failed, failures.size, failures.size))
        if (imported > 0) add(resources.getString(R.string.gallery_keep_imported))
        for (reason in failures.map { it.reason }.distinct()) {
            add(resources.getString(when (reason) {
                GalleryImportFailureReason.INVALID_IMAGE -> R.string.gallery_invalid_image
                GalleryImportFailureReason.SOURCE_TOO_LARGE -> R.string.gallery_source_too_large
                GalleryImportFailureReason.READ_OR_PREPARATION_FAILED -> R.string.gallery_read_failed
                GalleryImportFailureReason.STAGING_FAILED -> R.string.gallery_staging_failed
                GalleryImportFailureReason.SESSION_UNAVAILABLE -> R.string.gallery_session_unavailable
            }))
        }
    }
    if (skippedForCapacity > 0) {
        add(resources.getQuantityString(R.plurals.gallery_skipped_capacity, skippedForCapacity, skippedForCapacity))
    }
    if (skippedDuplicates > 0) {
        add(resources.getQuantityString(R.plurals.gallery_skipped_duplicates, skippedDuplicates, skippedDuplicates))
    }
}.joinToString(" ")

internal fun ImageView.bindPhotoViewerClick(source: PhotoViewerSource?, open: (String) -> Unit) {
    setOnClickListener(source?.let { photo -> View.OnClickListener { open(photo.key) } })
    isClickable = source != null
    isFocusable = source != null
}

internal fun applyNoteEditorInsets(view: View, insets: WindowInsetsCompat) {
    val safeArea = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
    )
    val horizontal = view.resources.getDimensionPixelSize(R.dimen.editorial_screen_margin)
    val vertical = view.resources.getDimensionPixelSize(
        if (insets.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0) R.dimen.editorial_space_4
        else R.dimen.editorial_space_16
    )
    view.setPadding(safeArea.left + horizontal, safeArea.top + vertical, safeArea.right + horizontal, safeArea.bottom + vertical)
}
