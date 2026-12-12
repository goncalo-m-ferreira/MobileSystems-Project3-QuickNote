package pt.goncalomferreira.quicknote.location

import android.location.Address
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.model.NoteLocation
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class AndroidLocationAddressResolverTest {
    private val point = NoteLocation(52.123456, 21.987654)
    private val polish = Locale.forLanguageTag("pl-PL")
    private val portuguese = Locale.forLanguageTag("pt-PT")

    @Test
    fun immediateResponseUsesCompleteUnicodeAddressAndIgnoresDuplicateCallbacks() = runBlocking {
        val expected = "Rua de São João, Łódź, 😀"
        val resolver = modern { requested, reply ->
            assertEquals(point, requested)
            reply(Result.success(listOf(Address(portuguese).apply { setAddressLine(0, expected) })))
            reply(Result.failure(IOException()))
            reply(Result.success(emptyList()))
        }
        assertEquals(AddressResolutionResult.Resolved(expected), resolver.resolve(point, AddressDetail.STREET))
    }

    @Test
    fun structuredAddressSkipsMissingAndDuplicateComponents() = runBlocking {
        val address = Address(polish).apply {
            thoroughfare = "Święty Marcin"
            subThoroughfare = "12"
            locality = "Poznań"
            adminArea = "POZNAŃ"
            postalCode = "61-803"
            countryName = "Polska"
        }
        assertEquals(AddressResolutionResult.Resolved("Święty Marcin 12, Poznań, Polska, 61-803"),
            from(address, AddressDetail.STREET))
    }

    @Test
    fun areaDescriptionOmitsStreetAndHouseEvenWhenCompleteLineExists() = runBlocking {
        val address = Address(portuguese).apply {
            setAddressLine(0, "Rua da Praia 12, São João, Portugal")
            thoroughfare = "Rua da Praia"
            subThoroughfare = "12"
            locality = "São João"
            countryName = "Portugal"
        }
        assertEquals(AddressResolutionResult.Resolved("São João, Portugal"), from(address, AddressDetail.AREA))
        assertEquals(AddressResolutionResult.Resolved("Łódź"),
            from(Address(polish).apply { locality = "Łódź" }, AddressDetail.AREA))
        assertEquals(AddressResolutionResult.NoUsableAddress,
            from(Address(polish).apply { setAddressLine(0, "Street 10") }, AddressDetail.AREA))
    }

    @Test
    fun invalidLinesFallBackToValidComponentsWithoutTruncatingUnicode() = runBlocking {
        for (invalid in listOf(" ", "\u0085", "\u0000Street", "\uD800", "😀".repeat(501))) {
            val address = Address(portuguese).apply {
                setAddressLine(0, invalid)
                locality = "Évora"
            }
            assertEquals(AddressResolutionResult.Resolved("Évora"), from(address, AddressDetail.STREET))
            address.locality = null
            assertEquals(AddressResolutionResult.NoUsableAddress, from(address, AddressDetail.STREET))
        }
        val longest = "😀".repeat(500)
        val address = Address(portuguese).apply { setAddressLine(0, longest) }
        assertEquals(AddressResolutionResult.Resolved(longest), from(address, AddressDetail.STREET))
    }

    @Test
    fun nullAndEmptyResultsAreUnavailableAddresses() = runBlocking {
        for (result in listOf(null, emptyList<Address>())) {
            val resolver = modern { _, reply -> reply(Result.success(result)) }
            assertEquals(AddressResolutionResult.NoUsableAddress, resolver.resolve(point, AddressDetail.STREET))
        }
    }

    @Test
    fun absentPlatformDoesNotDispatchAndProviderErrorsAreClassified() = runBlocking {
        val unavailable = modern(present = false) { _, _ -> throw AssertionError("Unexpected dispatch") }
        assertEquals(AddressResolutionResult.GeocoderUnavailable, unavailable.resolve(point, AddressDetail.STREET))
        for (error in listOf(IOException(), SecurityException(), IllegalArgumentException(), IllegalStateException())) {
            val resolver = modern { _, _ -> throw error }
            assertEquals(AddressResolutionResult.ProviderFailure, resolver.resolve(point, AddressDetail.STREET))
        }
        val callbackFailure = modern { _, reply -> reply(Result.failure(IOException())) }
        assertEquals(AddressResolutionResult.ProviderFailure, callbackFailure.resolve(point, AddressDetail.STREET))
    }

    @Test
    fun delayedCallbackIsAcceptedAndOtherCallbacksAreIgnored() = runBlocking {
        val registered = CompletableDeferred<(Result<List<Address>?>) -> Unit>()
        val resolver = modern { _, reply -> registered.complete(reply) }
        val request = async { resolver.resolve(point, AddressDetail.AREA) }
        val reply = withTimeout(5_000) { registered.await() }
        reply(Result.success(listOf(Address(polish).apply { locality = "Kraków" })))
        reply(Result.failure(IOException()))
        assertEquals(AddressResolutionResult.Resolved("Kraków"), request.await())
    }

    @Test
    fun timeoutAndExternalCancellationDiscardLateResults() = runBlocking {
        lateinit var timedOutReply: (Result<List<Address>?>) -> Unit
        val timed = modern(deadline = 40) { _, reply -> timedOutReply = reply }
        assertEquals(AddressResolutionResult.Timeout, timed.resolve(point, AddressDetail.AREA))
        timedOutReply(Result.success(listOf(Address(polish).apply { locality = "Kraków" })))

        val registered = CompletableDeferred<(Result<List<Address>?>) -> Unit>()
        val cancelled = modern { _, reply -> registered.complete(reply) }
        val request = async { cancelled.resolve(point, AddressDetail.AREA) }
        val reply = withTimeout(5_000) { registered.await() }
        request.cancelAndJoin()
        reply(Result.failure(IOException()))
        assertTrue(request.isCancelled)
    }

    @Test
    fun legacyDispatchDoesNotBlockCallerOrQueueAfterTimeout() = runBlocking {
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val onMain = CompletableDeferred<Boolean>()
        val resolver = AndroidLocationAddressResolver(
            isPresent = { true },
            useAsyncApi = false,
            requestAsync = { _, _ -> throw AssertionError("Unexpected modern dispatch") },
            requestBlocking = {
                calls.incrementAndGet()
                onMain.complete(Looper.myLooper() == Looper.getMainLooper())
                entered.countDown()
                try {
                    // Simulate a system call that ignores interruption after cancellation.
                    while (true) {
                        try {
                            check(release.await(5, TimeUnit.SECONDS))
                            break
                        } catch (_: InterruptedException) {
                            continue
                        }
                    }
                    listOf(Address(polish).apply { locality = "Kraków" })
                } finally {
                    returned.countDown()
                }
            },
            deadlineMillis = 300
        )
        try {
            assertEquals(AddressResolutionResult.Timeout,
                withTimeout(2_000) { resolver.resolve(point, AddressDetail.AREA) })
            assertEquals(0L, entered.count)
            assertFalse(onMain.await())
            assertEquals(AddressResolutionResult.ProviderFailure, resolver.resolve(point, AddressDetail.AREA))
            assertEquals(1, calls.get())
            assertEquals(1L, returned.count)
        } finally {
            release.countDown()
            assertTrue(returned.await(5, TimeUnit.SECONDS))
        }
    }

    private suspend fun from(address: Address, detail: AddressDetail): AddressResolutionResult =
        modern { _, reply -> reply(Result.success(listOf(address))) }.resolve(point, detail)

    private fun modern(
        present: Boolean = true,
        deadline: Long = 5_000,
        request: (NoteLocation, (Result<List<Address>?>) -> Unit) -> Unit
    ) = AndroidLocationAddressResolver(
        isPresent = { present },
        useAsyncApi = true,
        requestAsync = request,
        requestBlocking = { throw AssertionError("Unexpected legacy dispatch") },
        deadlineMillis = deadline
    )
}
