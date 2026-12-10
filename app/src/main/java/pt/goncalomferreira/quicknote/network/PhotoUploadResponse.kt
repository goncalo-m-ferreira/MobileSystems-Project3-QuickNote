package pt.goncalomferreira.quicknote.network

import com.google.gson.annotations.SerializedName

data class PhotoUploadResponse(
    @SerializedName("message") val message: String,
    @SerializedName("photo") val photo: ApiPhoto
)
