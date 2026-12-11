package pt.goncalomferreira.quicknote.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.Gson
import com.google.gson.JsonNull
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.model.NoteLocation
import pt.goncalomferreira.quicknote.model.NoteLocationChange
import pt.goncalomferreira.quicknote.model.cachedLocation
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

@RunWith(AndroidJUnit4::class)
class NoteLocationNetworkTest {
    private val gson = Gson()

    @Test
    fun mapsValidCoordinatesAndInternationalAddresses() {
        val samples = listOf(
            """{"latitude":52.2297,"longitude":-21.0122,"address":" Praça do Comércio "}""" to
                NoteLocation(52.2297, -21.0122, " Praça do Comércio "),
            """{"latitude":0,"longitude":0}""" to NoteLocation(0.0, 0.0),
            """{"latitude":-90,"longitude":180,"address":null}""" to NoteLocation(-90.0, 180.0),
            """{"latitude":90,"longitude":-180}""" to NoteLocation(90.0, -180.0),
        )
        for ((json, expected) in samples) {
            val note = gson.fromJson("""{"id":42,"title":"Fixture","location":$json}""", ApiNote::class.java)
            assertEquals(NoteLocationChange.Replaced(expected), ApiNoteMapper.locationChange(note))
            val local = checkNotNull(ApiNoteMapper.toEntity(note, "fixture@example.invalid"))
            assertEquals(expected, local.cachedLocation())
            assertEquals(42L, local.remoteId)
        }
    }

    @Test
    fun distinguishesExplicitNullMissingAndMalformedResponses() {
        val missing = gson.fromJson("""{"id":42}""", ApiNote::class.java)
        val cleared = gson.fromJson("""{"id":42,"location":null}""", ApiNote::class.java)
        assertEquals(NoteLocationChange.Unchanged, ApiNoteMapper.locationChange(missing))
        assertEquals(NoteLocationChange.Removed, ApiNoteMapper.locationChange(cleared))
        for (invalid in listOf(
            "false", "[]", "\"unknown\"", "{}",
            """{"latitude":0}""", """{"longitude":0}""",
            """{"latitude":null,"longitude":1}""",
            """{"latitude":"0","longitude":0}""", """{"latitude":0,"longitude":false}""",
            """{"latitude":91,"longitude":0}""", """{"latitude":0,"longitude":-181}""",
            """{"latitude":1e309,"longitude":0}""", """{"latitude":0,"longitude":0,"address":5}""",
            """{"latitude":0,"longitude":0,"address":"\uD800"}""",
            """{"latitude":0,"longitude":0,"address":"\u00A0\u2003"}""",
        )) {
            val note = gson.fromJson("""{"id":42,"title":"Still readable","location":$invalid}""", ApiNote::class.java)
            assertEquals("Still readable", note.title)
            assertEquals(invalid, NoteLocationChange.Unchanged, ApiNoteMapper.locationChange(note))
        }
    }

    @Test
    fun validatesTheSameUnicodeAndCoordinateLimitsAsTheBackend() {
        val supplementary = "𠮷".repeat(500)
        assertEquals(supplementary, NoteLocation(0.0, 0.0, supplementary).address)
        assertEquals("\uFEFF", NoteLocation(0.0, 0.0, "\uFEFF").address)
        for (address in listOf("", " \t\u0085\u00A0\u2003\u3000", "\u0000x", "\uD800", "\uDC00", supplementary + "x")) {
            assertTrue(runCatching { NoteLocation(0.0, 0.0, address) }.exceptionOrNull() is IllegalArgumentException)
        }
        for (number in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 90.01, -90.01)) {
            assertTrue(runCatching { NoteLocation(number, 0.0) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { NoteLocation(0.0, 180.01) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun retrofitWritesAllThreeStatesAndKeepsDefaultNullHandlingForOtherRequests() = runBlocking {
        val sent = mutableListOf<Pair<String, String>>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer()
            checkNotNull(request.body()).writeTo(body)
            sent += request.method() to body.readUtf8()
            okhttp3.Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ResponseBody.create(MediaType.parse("application/json"), """{"note":{"id":42,"location":null}}"""))
                .build()
        }.build()
        val retrofit = Retrofit.Builder()
            .baseUrl("https://location-test.example.invalid/")
            .client(http)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val api = retrofit.create(ApiService::class.java)
        val requests = listOf(
            NoteRequest("Example", "Updated text"),
            NoteRequest("Example", "Updated text", NoteLocationChange.Removed),
            NoteRequest("Example", "Updated text", NoteLocationChange.Replaced(NoteLocation(52.2297, 21.0122, "Warsaw, Poland"))),
            NoteRequest("Example", "Updated text", NoteLocationChange.Replaced(NoteLocation(0.0, -180.0))),
        )
        for (request in requests) {
            val response = api.updateNote("Bearer synthetic", 42, request)
            assertTrue(response.isSuccessful)
            assertEquals(NoteLocationChange.Removed, ApiNoteMapper.locationChange(checkNotNull(response.body()?.note)))
        }
        assertTrue(api.createNote("Bearer synthetic", requests[1]).isSuccessful)
        assertEquals(listOf("PUT", "PUT", "PUT", "PUT", "POST"), sent.map { it.first })
        val bodies = sent.map { JsonParser.parseString(it.second).asJsonObject }
        assertFalse(bodies[0].has("location"))
        assertEquals(JsonNull.INSTANCE, bodies[1]["location"])
        assertEquals(
            JsonParser.parseString("""{"latitude":52.2297,"longitude":21.0122,"address":"Warsaw, Poland"}"""),
            bodies[2]["location"]
        )
        assertEquals(JsonParser.parseString("""{"latitude":0,"longitude":-180}"""), bodies[3]["location"])
        assertEquals(bodies[1], bodies[4])
        requests.forEachIndexed { index, request ->
            assertEquals("Example", bodies[index]["title"].asString)
            assertEquals("Updated text", bodies[index]["content"].asString)
            assertEquals(bodies[index], JsonParser.parseString(gson.toJson(request)))
        }
        val unrelated = UnrelatedRequest("fixture@example.invalid", null)
        assertEquals("""{"email":"fixture@example.invalid"}""", gson.toJson(unrelated))
    }

    private data class UnrelatedRequest(val email: String, val displayName: String?)
}
