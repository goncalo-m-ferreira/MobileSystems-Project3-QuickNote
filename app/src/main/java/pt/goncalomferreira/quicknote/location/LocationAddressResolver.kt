package pt.goncalomferreira.quicknote.location

import pt.goncalomferreira.quicknote.model.NoteLocation

internal enum class AddressDetail { AREA, STREET }

internal sealed interface AddressResolutionResult {
    data class Resolved(val address: String) : AddressResolutionResult
    data object GeocoderUnavailable : AddressResolutionResult
    data object NoUsableAddress : AddressResolutionResult
    data object Timeout : AddressResolutionResult
    data object ProviderFailure : AddressResolutionResult
}

internal fun interface LocationAddressResolver {
    suspend fun resolve(location: NoteLocation, detail: AddressDetail): AddressResolutionResult
}
