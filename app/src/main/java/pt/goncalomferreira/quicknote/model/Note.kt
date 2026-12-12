package pt.goncalomferreira.quicknote.model

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey

// Entidade Room que representa uma nota armazenada localmente.
@Entity(
    tableName = "notes",
    indices = [
        Index(value = ["ownerEmail", "remoteId"], unique = true),
    ],
)
data class Note(
    // O identificador e gerado automaticamente pelo Room.
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val title: String,
    val content: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val remoteId: Long? = null,
    val ownerEmail: String = LEGACY_OWNER,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val locationAddress: String? = null,
) {
    init {
        require(
            if (latitude == null || longitude == null) {
                latitude == null && longitude == null && locationAddress == null
            } else {
                NoteLocation.isValid(latitude, longitude, locationAddress)
            }
        ) { "Invalid note location." }
    }

    companion object {
        const val LEGACY_OWNER = "__legacy__"
    }
}
