package pt.goncalomferreira.quicknote.network

import com.google.gson.annotations.SerializedName

data class PhotosResponse(
    @SerializedName("photos") val photos: List<ApiPhoto>
)
