package pt.goncalomferreira.quicknote.location

import android.Manifest
import android.location.Location
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationToken
import com.google.android.gms.tasks.TaskCompletionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.model.NoteLocation
import java.io.IOException
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class FusedDeviceLocationProviderTest {
    @Test
    fun permissionStatesAndCombinedForegroundRequest() {
        assertEquals(LocationPermissionState.NONE, LocationPermissionState.fromGrants(false, false))
        assertEquals(LocationPermissionState.APPROXIMATE, LocationPermissionState.fromGrants(true, false))
        assertEquals(LocationPermissionState.PRECISE, LocationPermissionState.fromGrants(true, true))
        assertEquals(LocationPermissionState.PRECISE, LocationPermissionState.fromGrants(false, true))
        assertArrayEquals(
            arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
            LocationPermissionState.foregroundPermissions(),
        )
    }

    @Test
    fun deniedPermissionTakesPrecedenceAndDoesNotStartAcquisition() = runBlocking {
        val fake = Platform(permission = LocationPermissionState.NONE, enabled = false, available = false)
        assertSame(LocationAcquisitionResult.PermissionRequired, fake.provider().acquire())
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun disabledLocationAndUnavailablePlayServicesAreDistinct() = runBlocking {
        val disabled = Platform(enabled = false)
        val missing = Platform(available = false)
        assertSame(LocationAcquisitionResult.LocationDisabled, disabled.provider().acquire())
        assertSame(LocationAcquisitionResult.PlayServicesUnavailable, missing.provider().acquire())
        assertTrue(disabled.requests.isEmpty())
        assertTrue(missing.requests.isEmpty())
    }

    @Test
    fun preciseRequestUsesHighAccuracyAndReturnsRecentFixMetadata() = runBlocking {
        val fake = Platform().apply { immediate = { it.setResult(reading(ageMillis = 4_250)) } }
        val result = fake.provider().acquire()
        assertEquals(
            LocationAcquisitionResult.Success(NoteLocation(52.2297, -21.0122), 25f, 4_250, LocationPermissionState.PRECISE),
            result,
        )
        val request = fake.requests.single().request
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, request.priority)
        assertEquals(Granularity.GRANULARITY_PERMISSION_LEVEL, request.granularity)
        assertEquals(30_000L, request.maxUpdateAgeMillis)
        assertEquals(15_000L, request.durationMillis)
    }

    @Test
    fun approximateRequestUsesBalancedPowerAndAcceptsLowMeasuredAccuracy() = runBlocking {
        val fake = Platform(permission = LocationPermissionState.APPROXIMATE).apply {
            immediate = { it.setResult(reading(latitude = 0.0, longitude = 0.0, accuracy = 8_000f)) }
        }
        assertEquals(
            LocationAcquisitionResult.Success(NoteLocation(0.0, 0.0), 8_000f, 0, LocationPermissionState.APPROXIMATE),
            fake.provider().acquire(),
        )
        val request = fake.requests.single().request
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, request.priority)
        assertEquals(Granularity.GRANULARITY_PERMISSION_LEVEL, request.granularity)
        assertEquals(30_000L, request.maxUpdateAgeMillis)
        assertEquals(15_000L, request.durationMillis)
    }

    @Test
    fun acceptsBoundariesMaximumAgeAndMissingOptionalAccuracy() = runBlocking {
        for ((latitude, longitude) in listOf(-90.0 to 180.0, 90.0 to -180.0)) {
            val fake = Platform().apply {
                immediate = { it.setResult(reading(latitude, longitude, ageMillis = 30_000, accuracy = null)) }
            }
            assertEquals(
                LocationAcquisitionResult.Success(
                    NoteLocation(latitude, longitude, address = null), null, 30_000, LocationPermissionState.PRECISE
                ),
                fake.provider().acquire(),
            )
        }
    }

    @Test
    fun rejectsInvalidCoordinatesAndElapsedRealtime() = runBlocking {
        for (invalid in listOf(
            reading(latitude = Double.NaN), reading(longitude = Double.POSITIVE_INFINITY),
            reading(latitude = Double.NEGATIVE_INFINITY), reading(latitude = -90.01), reading(longitude = 180.01),
            reading().apply { elapsedRealtimeNanos = 0 },
            reading().apply { elapsedRealtimeNanos = -1 },
            reading().apply { elapsedRealtimeNanos = NOW + 1 },
        )) {
            val fake = Platform().apply { immediate = { it.setResult(invalid) } }
            assertSame(LocationAcquisitionResult.InvalidOrStale, fake.provider().acquire())
            assertEquals(1, fake.requests.size)
        }
    }

    @Test
    fun rejectsStaleFixByNanosecondAgeWithoutAFallback() = runBlocking {
        val stale = reading(ageMillis = 30_000).apply { elapsedRealtimeNanos -= 1 }
        val fake = Platform().apply { immediate = { it.setResult(stale) } }
        assertSame(LocationAcquisitionResult.InvalidOrStale, fake.provider().acquire())
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun rejectsInvalidAccuracyWhenSupplied() = runBlocking {
        for (accuracy in listOf(-1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val fake = Platform().apply { immediate = { it.setResult(reading(accuracy = accuracy)) } }
            assertSame(LocationAcquisitionResult.InvalidOrStale, fake.provider().acquire())
        }
    }

    @Test
    fun nullAndCancelledPlatformTasksAreUnavailableWithoutFallback() = runBlocking {
        val fake = Platform().apply { immediate = { it.setResult(null) } }
        assertSame(LocationAcquisitionResult.Unavailable, fake.provider().acquire())
        assertEquals(1, fake.requests.size)
        val cancelled = com.google.android.gms.tasks.CancellationTokenSource()
        val completion = TaskCompletionSource<Location>(cancelled.token)
        val provider = FusedDeviceLocationProvider(
            permission = { LocationPermissionState.PRECISE },
            locationEnabled = { true },
            playServicesAvailable = { true },
            requestLocation = { _, _ -> completion.task },
        )
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { provider.acquire() }
        cancelled.cancel()
        assertSame(LocationAcquisitionResult.Unavailable, withTimeout(2_000) { waiting.await() })
    }

    @Test
    fun securityExceptionsAndFailedTasksHaveDistinctResults() = runBlocking {
        val denied = Platform().apply { thrown = SecurityException("synthetic") }
        val asyncDenied = Platform().apply { immediate = { it.setException(SecurityException("synthetic")) } }
        val failed = Platform().apply { immediate = { it.setException(IOException("synthetic")) } }
        assertSame(LocationAcquisitionResult.PermissionRequired, denied.provider().acquire())
        assertSame(LocationAcquisitionResult.PermissionRequired, asyncDenied.provider().acquire())
        assertSame(LocationAcquisitionResult.ProviderFailure, failed.provider().acquire())
    }

    @Test
    fun permissionIsRecheckedBeforeDispatch() = runBlocking {
        var probes = 0
        val fake = Platform()
        val provider = fake.provider(permissionCheck = {
            if (++probes == 1) LocationPermissionState.PRECISE else LocationPermissionState.NONE
        })
        assertSame(LocationAcquisitionResult.PermissionRequired, provider.acquire())
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun revokedPermissionRejectsAnInFlightFix() = runBlocking {
        val fake = Platform()
        val deferred = async(start = CoroutineStart.UNDISPATCHED) { fake.provider().acquire() }
        fake.permission = LocationPermissionState.NONE
        fake.requests.single().completion.setResult(reading())
        assertSame(LocationAcquisitionResult.PermissionRequired, deferred.await())
    }

    @Test
    fun downgradeRejectsPreciseFixAndAllowsASeparateApproximateRequest() = runBlocking {
        val fake = Platform()
        val provider = fake.provider()
        val precise = async(start = CoroutineStart.UNDISPATCHED) { provider.acquire() }
        val firstRequest = fake.requests.single()
        fake.permission = LocationPermissionState.APPROXIMATE
        firstRequest.completion.setResult(reading())
        assertSame(LocationAcquisitionResult.PermissionRequired, precise.await())

        val approximate = async(start = CoroutineStart.UNDISPATCHED) { provider.acquire() }
        val secondRequest = fake.requests.last()
        assertNotSame(firstRequest.token, secondRequest.token)
        secondRequest.completion.setResult(reading(latitude = 0.0, longitude = 0.0))
        assertEquals(
            LocationAcquisitionResult.Success(NoteLocation(0.0, 0.0), 25f, 0, LocationPermissionState.APPROXIMATE),
            approximate.await(),
        )
    }

    @Test
    fun deadlineCancelsTheTaskAndLateSuccessCannotReplaceTimeout() = runBlocking {
        val fake = Platform()
        val provider = fake.provider(timeout = 40)
        assertSame(LocationAcquisitionResult.Timeout, provider.acquire())
        val finished = fake.requests.single()
        assertTrue(finished.token.isCancellationRequested)
        assertTrue(finished.completion.trySetResult(reading()))
        assertFalse(finished.completion.trySetException(IOException("synthetic second completion")))
    }

    @Test
    fun callerCancellationCancelsTheTaskAndIgnoresLateCallbacks() = runBlocking {
        for (failure in listOf(false, true)) {
            val fake = Platform()
            val active = async(start = CoroutineStart.UNDISPATCHED) { fake.provider().acquire() }
            val request = fake.requests.single()
            active.cancelAndJoin()
            assertTrue(request.token.isCancellationRequested)
            if (failure) request.completion.setException(IOException("synthetic late failure"))
            else request.completion.setResult(reading())
            assertTrue(runCatching { active.await() }.exceptionOrNull() is CancellationException)
        }
    }

    @Test
    fun callbackQueuedBeforeCancellationDoesNotExposeAResult() = runBlocking {
        val fake = Platform()
        val active = async(start = CoroutineStart.UNDISPATCHED) { fake.provider().acquire() }
        val request = fake.requests.single()
        request.completion.setResult(reading())
        active.cancelAndJoin()
        assertTrue(request.token.isCancellationRequested)
        assertTrue(runCatching { active.await() }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun outerCallerDeadlinePropagatesCancellation() = runBlocking {
        val fake = Platform()
        val provider = fake.provider()
        assertTrue(runCatching { withTimeout(150) { provider.acquire() } }.exceptionOrNull() is CancellationException)
        assertTrue(fake.requests.single().token.isCancellationRequested)
    }

    private class Platform(
        var permission: LocationPermissionState = LocationPermissionState.PRECISE,
        var enabled: Boolean = true,
        var available: Boolean = true,
    ) {
        data class Call(
            val request: CurrentLocationRequest,
            val token: CancellationToken,
            val completion: TaskCompletionSource<Location>,
        )

        val requests = mutableListOf<Call>()
        var immediate: ((TaskCompletionSource<Location>) -> Unit)? = null
        var thrown: Exception? = null

        fun provider(
            timeout: Long = FusedDeviceLocationProvider.TIMEOUT_MILLIS,
            permissionCheck: () -> LocationPermissionState = { permission },
        ): DeviceLocationProvider = FusedDeviceLocationProvider(
            permission = permissionCheck,
            locationEnabled = { enabled },
            playServicesAvailable = { available },
            requestLocation = { request, token ->
                thrown?.let { throw it }
                val source = TaskCompletionSource<Location>()
                requests += Call(request, token, source)
                immediate?.invoke(source)
                source.task
            },
            elapsedRealtimeNanos = { NOW },
            timeoutMillis = timeout,
        )
    }

    private fun reading(
        latitude: Double = 52.2297,
        longitude: Double = -21.0122,
        ageMillis: Long = 0,
        accuracy: Float? = 25f,
    ): Location = Location("synthetic").apply {
        this.latitude = latitude
        this.longitude = longitude
        elapsedRealtimeNanos = NOW - TimeUnit.MILLISECONDS.toNanos(ageMillis)
        accuracy?.let { this.accuracy = it }
    }

    private companion object {
        const val NOW = 100_000_000_000L
    }
}
