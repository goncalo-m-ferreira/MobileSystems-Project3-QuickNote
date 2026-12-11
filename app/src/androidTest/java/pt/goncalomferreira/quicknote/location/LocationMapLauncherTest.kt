package pt.goncalomferreira.quicknote.location

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.model.NoteLocation
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class LocationMapLauncherTest {
    @Test
    fun geoIntentUsesOriginalCoordinatesAndLocaleIndependentDecimalPoints() {
        val originalLocale = Locale.getDefault()
        try {
            for (locale in listOf("pl-PL", "pt-PT")) {
                Locale.setDefault(Locale.forLanguageTag(locale))
                val cases = listOf(
                    NoteLocation(52.229712345678, 21.012234567891) to "52.229712345678,21.012234567891",
                    NoteLocation(-38.7, -9.1) to "-38.7,-9.1",
                    NoteLocation(0.0, 0.0) to "0.0,0.0",
                    NoteLocation(-90.0, 180.0) to "-90.0,180.0",
                    NoteLocation(0.000000001, -0.000000002) to "0.0000000010,-0.0000000020"
                )
                for ((location, query) in cases) {
                    val intents = mutableListOf<Intent>()
                    assertTrue(openLocationInMaps(location, intents::add))
                    assertEquals("geo:0,0?q=$query", intents.single().dataString)
                    assertSafeIntent(intents.single())
                }
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun missingGeoHandlerFallsBackToFixedEncodedHttpsSearchWithoutAnAddress() {
        val intents = mutableListOf<Intent>()
        val point = NoteLocation(52.1, -21.2, "Private address?api=0&query=https://example.invalid/")
        assertTrue(openLocationInMaps(point) {
            intents += it
            if (it.scheme == "geo") throw ActivityNotFoundException()
        })
        assertEquals(2, intents.size)
        intents.forEach(::assertSafeIntent)
        assertEquals("geo:0,0?q=52.1,-21.2", intents[0].dataString)
        assertEquals("https://www.google.com/maps/search/?api=1&query=52.1%2C-21.2", intents[1].dataString)
    }

    @Test
    fun launchErrorsAndMissingBrowserReturnFailure() {
        val schemes = mutableListOf<String?>()
        assertFalse(openLocationInMaps(NoteLocation(1.0, 2.0)) {
            schemes += it.scheme
            if (it.scheme == "geo") throw SecurityException()
            throw IllegalStateException()
        })
        assertEquals(listOf("geo", "https"), schemes)
        assertFalse(openLocationInMaps(NoteLocation(1.0, 2.0)) { throw ActivityNotFoundException() })
    }

    private fun assertSafeIntent(intent: Intent) {
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertNull(intent.`package`)
        assertNull(intent.component)
        assertNull(intent.extras)
        assertEquals(0, intent.flags)
    }
}
