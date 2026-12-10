package pt.goncalomferreira.quicknote.attachments

import android.graphics.Bitmap
import androidx.annotation.MainThread
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PhotoViewerAccount(val email: String, val bearerHeader: String)

internal class PhotoViewerViewModel(
    private val saved: SavedStateHandle,
    private val attachments: NoteAttachmentViewModel,
    private val currentAccount: () -> PhotoViewerAccount?,
    private val loadImage: suspend (PhotoViewerSource, Long?, String) -> PhotoViewerImageResult
) : ViewModel() {
    private val mutableState = MutableStateFlow(PhotoViewerState())
    val state = mutableState.asStateFlow()

    private val loading = Mutex()
    private var loadJob: Job? = null
    private var requestId = 0L
    private var currentBitmap: Bitmap? = null
    private var sources = emptyList<PhotoViewerSource>()
    private var boundNoteId: Long? = null
    private var boundAuthorizationHeader: String? = null
    private var isOpen = false

    init {
        saved.get<String>("viewerPhotoKey")?.let { key ->
            if (saved.get<String>("viewerSessionId") == attachments.sessionId &&
                saved.get<Long>("viewerNoteId") == attachments.state.value.remoteNoteId
            ) {
                open(key)
            } else {
                clear(PhotoViewerStatus.Failed(PhotoViewerError.SESSION_UNAVAILABLE))
            }
        }
    }

    @MainThread
    fun open(key: String) {
        clear(PhotoViewerStatus.Closed)
        val account = authenticatedAccount()
        if (account == null) {
            clear(PhotoViewerStatus.Failed(PhotoViewerError.SESSION_UNAVAILABLE))
            return
        }
        val snapshot = attachments.state.value
        sources = snapshot.viewerSources()
        val index = sources.indexOfFirst { it.key == key }
        if (index < 0) {
            clear(PhotoViewerStatus.Failed(PhotoViewerError.MISSING_PHOTO))
            return
        }
        isOpen = true
        boundNoteId = snapshot.remoteNoteId
        boundAuthorizationHeader = account.bearerHeader
        saved["viewerSessionId"] = attachments.sessionId
        saved["viewerNoteId"] = boundNoteId
        mutableState.value = PhotoViewerState(photoKeys = sources.map { it.key })
        select(index)
    }

    @MainThread
    fun select(key: String) {
        if (!validateSession() || state.value.currentKey == key) return
        val index = sources.indexOfFirst { it.key == key }
        if (index >= 0) select(index)
    }

    @MainThread
    fun previous() {
        if (validateSession() && state.value.hasPrevious) select(state.value.index - 1)
    }

    @MainThread
    fun next() {
        if (validateSession() && state.value.hasNext) select(state.value.index + 1)
    }

    @MainThread
    fun retry() {
        if (validateSession() && state.value.status is PhotoViewerStatus.Failed) {
            select(state.value.index)
        }
    }

    @MainThread
    fun bitmapFor(key: String): Bitmap? =
        if (validateSession() && state.value.currentKey == key) currentBitmap else null

    /** Call on resume as well as when binding a bitmap to the visible page. */
    @MainThread
    fun validateSession(): Boolean {
        if (!isOpen) return false
        val account = authenticatedAccount()
        if (account != null && account.bearerHeader == boundAuthorizationHeader &&
            attachments.state.value.remoteNoteId == boundNoteId
        ) return true
        clear(PhotoViewerStatus.Failed(PhotoViewerError.SESSION_UNAVAILABLE))
        return false
    }

    @MainThread
    fun close() = clear(PhotoViewerStatus.Closed)

    private fun select(index: Int) {
        loadJob?.cancel()
        currentBitmap = null
        val id = ++requestId
        val source = sources[index]
        val noteId = boundNoteId
        saved["viewerPhotoKey"] = source.key
        mutableState.value = state.value.copy(index = index, status = PhotoViewerStatus.Loading)
        loadJob = viewModelScope.launch {
            val result = loading.withLock {
                if (!validateSession()) return@launch
                val account = authenticatedAccount() ?: return@launch
                loadImage(source, noteId, account.bearerHeader)
            }
            ensureActive()
            if (id != requestId || !validateSession()) return@launch
            val status = when (result) {
                is PhotoViewerImageResult.Loaded -> {
                    currentBitmap = result.bitmap
                    PhotoViewerStatus.Ready
                }
                is PhotoViewerImageResult.Failed -> PhotoViewerStatus.Failed(result.error)
            }
            mutableState.value = state.value.copy(status = status)
        }
    }

    private fun authenticatedAccount(): PhotoViewerAccount? =
        if (attachments.isSessionActive) {
            currentAccount()?.takeIf { it.email == attachments.ownerEmail && it.bearerHeader.isNotBlank() }
        } else null

    private fun clear(status: PhotoViewerStatus) {
        requestId++
        loadJob?.cancel()
        loadJob = null
        currentBitmap = null
        sources = emptyList()
        boundNoteId = null
        boundAuthorizationHeader = null
        isOpen = false
        saved.remove<String>("viewerSessionId")
        saved.remove<Long>("viewerNoteId")
        saved.remove<String>("viewerPhotoKey")
        mutableState.value = PhotoViewerState(status = status)
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }
}
