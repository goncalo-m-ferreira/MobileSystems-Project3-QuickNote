package pt.goncalomferreira.quicknote.network

import com.google.gson.annotations.SerializedName

data class ApiPhoto(
    @SerializedName("id") val id: String,
    @SerializedName("note_id") val noteId: Long,
    @SerializedName("mime_type") val mimeType: String?,
    @SerializedName("sort_order") val sortOrder: Int,
    @SerializedName("created_at") val createdAt: String
)
