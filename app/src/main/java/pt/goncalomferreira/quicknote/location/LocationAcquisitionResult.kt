package pt.goncalomferreira.quicknote.location

import pt.goncalomferreira.quicknote.model.NoteLocation

internal sealed interface LocationAcquisitionResult {
    data class Success(
        val location: NoteLocation,
        val accuracyMetres: Float?,
        val ageMillis: Long,
        val permission: LocationPermissionState,
    ) : LocationAcquisitionResult

    data object PermissionRequired : LocationAcquisitionResult
    data object LocationDisabled : LocationAcquisitionResult
    data object PlayServicesUnavailable : LocationAcquisitionResult
    data object Unavailable : LocationAcquisitionResult
    data object Timeout : LocationAcquisitionResult
    data object InvalidOrStale : LocationAcquisitionResult
    data object ProviderFailure : LocationAcquisitionResult
}
