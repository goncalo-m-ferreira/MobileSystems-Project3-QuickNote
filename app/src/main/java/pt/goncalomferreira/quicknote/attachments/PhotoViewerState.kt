package pt.goncalomferreira.quicknote.attachments

import java.io.File

internal sealed interface PhotoViewerSource {
    val key: String

    data class Remote(val photoId: String) : PhotoViewerSource {
        override val key: String get() = "remote:$photoId"
    }

    data class Pending(val localId: String, val file: File) : PhotoViewerSource {
        override val key: String get() = "local:$localId"
    }
}

internal fun AttachmentState.viewerSources(): List<PhotoViewerSource> {
    val remote = remotePhotos
        .filter { it.noteId == remoteNoteId && it.id !in pendingDeletions }
        .map { PhotoViewerSource.Remote(it.id) }
    return remote + pendingUploads.map { PhotoViewerSource.Pending(it.localId, it.file) }
}

internal enum class PhotoViewerError {
    SESSION_UNAVAILABLE, MISSING_PHOTO, INVALID_IMAGE, AUTHENTICATION, DOWNLOAD_FAILED
}

internal sealed interface PhotoViewerStatus {
    data object Closed : PhotoViewerStatus
    data object Loading : PhotoViewerStatus
    data object Ready : PhotoViewerStatus
    data class Failed(val error: PhotoViewerError) : PhotoViewerStatus
}

internal data class PhotoViewerState(
    val photoKeys: List<String> = emptyList(),
    val index: Int = -1,
    val status: PhotoViewerStatus = PhotoViewerStatus.Closed
) {
    val currentKey: String? get() = photoKeys.getOrNull(index)
    val total: Int get() = photoKeys.size
    val hasPrevious: Boolean get() = index > 0
    val hasNext: Boolean get() = index >= 0 && index < total - 1
}
