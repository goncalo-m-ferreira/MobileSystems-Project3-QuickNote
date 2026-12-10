package pt.goncalomferreira.quicknote.attachments

import android.net.Uri
import java.io.InputStream

internal enum class GalleryPickerMode { SINGLE, MULTIPLE }

internal data class GalleryImageSource(val uri: Uri, val openStream: () -> InputStream?)

internal enum class GalleryImportFailureReason {
    INVALID_IMAGE, SOURCE_TOO_LARGE, READ_OR_PREPARATION_FAILED, STAGING_FAILED, SESSION_UNAVAILABLE
}

internal data class GalleryImportFailure(val selectionIndex: Int, val reason: GalleryImportFailureReason)

internal data class GalleryImportResult(
    val imported: Int,
    val failures: List<GalleryImportFailure>,
    val skippedForCapacity: Int,
    val skippedDuplicates: Int
)
