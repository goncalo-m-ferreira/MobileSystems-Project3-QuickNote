package pt.goncalomferreira.quicknote.attachments

import pt.goncalomferreira.quicknote.network.ApiPhoto
import java.io.File

data class PendingAttachment(
    val localId: String,
    val file: File,
    val mimeType: String,
    val problem: AttachmentProblem? = null
)

data class AttachmentState(
    val remoteNoteId: Long?,
    val metadataLoaded: Boolean = false,
    val remotePhotos: List<ApiPhoto> = emptyList(),
    val pendingUploads: List<PendingAttachment> = emptyList(),
    val pendingDeletions: Set<String> = emptySet(),
    val deletionProblems: Map<String, AttachmentProblem> = emptyMap(),
    val loadProblem: AttachmentProblem? = null,
    val isBusy: Boolean = false
) {
    val effectiveCount: Int
        get() = remotePhotos.count { it.id !in pendingDeletions } + pendingUploads.size
}

enum class AttachmentProblemKind {
    INVALID_REQUEST,
    AUTHENTICATION,
    NOT_FOUND,
    LIMIT_REACHED,
    TOO_LARGE,
    SERVER_ERROR,
    NETWORK_ERROR,
    INVALID_RESPONSE,
    LOCAL_FILE,
    BUSY,
    NOTE_REQUIRED,
    ACCOUNT_CHANGED,
    UNCERTAIN_UPLOAD
}

data class AttachmentProblem(
    val kind: AttachmentProblemKind,
    val httpStatus: Int? = null
)

data class AttachmentSyncResult(
    val uploaded: Int = 0,
    val deleted: Int = 0,
    val problem: AttachmentProblem? = null
) {
    val isComplete: Boolean get() = problem == null
}
