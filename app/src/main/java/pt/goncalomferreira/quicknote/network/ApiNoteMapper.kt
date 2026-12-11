package pt.goncalomferreira.quicknote.network

import com.google.gson.JsonElement
import pt.goncalomferreira.quicknote.model.Note
import pt.goncalomferreira.quicknote.model.NoteLocation
import pt.goncalomferreira.quicknote.model.NoteLocationChange
import pt.goncalomferreira.quicknote.model.withLocation
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

object ApiNoteMapper {

    fun toEntity(apiNote: ApiNote, ownerEmail: String, localId: Long = 0): Note? {
        val remoteId = apiNote.id ?: return null
        val note = Note(
            id = localId,
            title = apiNote.title ?: "",
            content = apiNote.content ?: "",
            createdAt = parseIsoDate(apiNote.createdAt),
            updatedAt = parseIsoDate(apiNote.updatedAt),
            remoteId = remoteId,
            ownerEmail = ownerEmail
        )
        return note.withLocation((locationChange(apiNote) as? NoteLocationChange.Replaced)?.location)
    }

    internal fun locationChange(apiNote: ApiNote): NoteLocationChange {
        val json = apiNote.location ?: return NoteLocationChange.Unchanged
        if (json.isJsonNull) return NoteLocationChange.Removed
        if (!json.isJsonObject) return NoteLocationChange.Unchanged

        val location = json.asJsonObject
        val latitude = location["latitude"].coordinate() ?: return NoteLocationChange.Unchanged
        val longitude = location["longitude"].coordinate() ?: return NoteLocationChange.Unchanged
        val rawAddress = location["address"]
        val address = when {
            rawAddress == null || rawAddress.isJsonNull -> null
            rawAddress.isJsonPrimitive && rawAddress.asJsonPrimitive.isString -> rawAddress.asString
            else -> return NoteLocationChange.Unchanged
        }
        return NoteLocation.validated(latitude, longitude, address)?.let { NoteLocationChange.Replaced(it) }
            ?: NoteLocationChange.Unchanged
    }

    private fun JsonElement?.coordinate(): Double? =
        if (this != null && isJsonPrimitive && asJsonPrimitive.isNumber) {
            asString.toDoubleOrNull()
        } else null

    fun parseIsoDate(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return System.currentTimeMillis()

        val patterns = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ssX",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )

        for (pattern in patterns) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val date = sdf.parse(dateStr)
                if (date != null) {
                    return date.time
                }
            } catch (_: Exception) {
                // Tenta o proximo padrao
            }
        }
        return System.currentTimeMillis()
    }
}
