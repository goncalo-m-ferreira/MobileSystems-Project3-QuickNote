package pt.goncalomferreira.quicknote.model

data class NoteLocation(val latitude: Double, val longitude: Double, val address: String? = null) {
    init {
        require(isValid(latitude, longitude, address)) { "Invalid note location." }
    }

    companion object {
        // Match migration 002's Unicode whitespace set.
        private val whitespace = Regex("[\u0009-\u000D\u0020\u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]*")

        internal fun validated(latitude: Double, longitude: Double, address: String?): NoteLocation? =
            if (isValid(latitude, longitude, address)) NoteLocation(latitude, longitude, address) else null

        internal fun isValid(latitude: Double, longitude: Double, address: String?): Boolean =
            latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
                (address == null || isValidAddress(address))

        private fun isValidAddress(address: String): Boolean {
            if (address.length > 1000 || whitespace.matches(address)) return false
            var index = 0
            var count = 0
            while (index < address.length) {
                val point = address.codePointAt(index)
                if (point == 0 || point in 0xD800..0xDFFF || ++count > 500) return false
                index += Character.charCount(point)
            }
            return true
        }
    }
}

sealed interface NoteLocationChange {
    data object Unchanged : NoteLocationChange
    data object Removed : NoteLocationChange
    data class Replaced(val location: NoteLocation) : NoteLocationChange
}

internal fun Note.withLocation(location: NoteLocation?): Note = copy(
    latitude = location?.latitude,
    longitude = location?.longitude,
    locationAddress = location?.address,
)

internal fun Note.cachedLocation(): NoteLocation? =
    if (latitude != null && longitude != null) NoteLocation.validated(latitude, longitude, locationAddress)
    else null
