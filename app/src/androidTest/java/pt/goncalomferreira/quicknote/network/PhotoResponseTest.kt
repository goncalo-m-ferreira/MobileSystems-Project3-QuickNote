package pt.goncalomferreira.quicknote.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoResponseTest {
    private val gson = Gson()

    @Test
    fun photoListPreservesMetadataOrderAndNullableMimeType() {
        val json = """
            {
                "photos": [
                    {"id":"9007199254740993","note_id":42,"mime_type":null,"sort_order":0,
                     "created_at":"2026-12-10T09:00:00.000Z"},
                    {"id":"9007199254740992","note_id":42,"mime_type":"image/webp","sort_order":3,
                     "created_at":"2026-12-10T10:00:00.000Z"}
                ]
            }
        """.trimIndent()

        val response = gson.fromJson(json, PhotosResponse::class.java)
        assertEquals(listOf("9007199254740993", "9007199254740992"), response.photos.map { it.id })
        assertEquals(listOf(0, 3), response.photos.map { it.sortOrder })
        assertEquals(42L, response.photos.first().noteId)
        assertEquals("2026-12-10T09:00:00.000Z", response.photos.first().createdAt)
        assertNull(response.photos.first().mimeType)
        assertEquals("image/webp", response.photos.last().mimeType)
    }

    @Test
    fun emptyPhotoListIsValid() {
        val response = gson.fromJson("""{"photos":[]}""", PhotosResponse::class.java)
        assertTrue(response.photos.isEmpty())
    }

    @Test
    fun uploadResponsePreservesMaximumBigintIdAsString() {
        val json = """
            {
                "message":"Photo uploaded successfully.",
                "photo":{"id":"9223372036854775807","note_id":42,"mime_type":"image/jpeg",
                         "sort_order":4,"created_at":"2026-12-10T11:00:00.000Z"}
            }
        """.trimIndent()

        val response = gson.fromJson(json, PhotoUploadResponse::class.java)
        assertEquals("Photo uploaded successfully.", response.message)
        assertEquals("9223372036854775807", response.photo.id)
        assertEquals("image/jpeg", response.photo.mimeType)
        assertEquals(4, response.photo.sortOrder)
    }
}
