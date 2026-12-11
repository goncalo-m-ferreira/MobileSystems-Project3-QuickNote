package pt.goncalomferreira.quicknote.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationToken
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import pt.goncalomferreira.quicknote.model.NoteLocation
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class FusedDeviceLocationProvider(
    private val permission: () -> LocationPermissionState,
    private val locationEnabled: () -> Boolean,
    private val playServicesAvailable: () -> Boolean,
    private val requestLocation: (CurrentLocationRequest, CancellationToken) -> Task<Location>,
    private val elapsedRealtimeNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val timeoutMillis: Long = TIMEOUT_MILLIS,
) : DeviceLocationProvider {

    override suspend fun acquire(): LocationAcquisitionResult {
        return try {
            currentCoroutineContext().ensureActive()
            val granted = permission()
            if (granted == LocationPermissionState.NONE) return LocationAcquisitionResult.PermissionRequired
            if (!locationEnabled()) return LocationAcquisitionResult.LocationDisabled
            if (!playServicesAvailable()) return LocationAcquisitionResult.PlayServicesUnavailable
            if (permission() != granted) return LocationAcquisitionResult.PermissionRequired

            val result = withTimeoutOrNull(timeoutMillis) { acquireWithPermission(granted) }
                ?: LocationAcquisitionResult.Timeout
            val stillEnabled = locationEnabled()
            val currentPermission = permission()
            currentCoroutineContext().ensureActive()
            when {
                currentPermission != granted -> LocationAcquisitionResult.PermissionRequired
                !stillEnabled -> LocationAcquisitionResult.LocationDisabled
                else -> result
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: SecurityException) {
            currentCoroutineContext().ensureActive()
            LocationAcquisitionResult.PermissionRequired
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            LocationAcquisitionResult.ProviderFailure
        }
    }

    private suspend fun acquireWithPermission(granted: LocationPermissionState): LocationAcquisitionResult {
        return try {
            val request = CurrentLocationRequest.Builder()
                .setPriority(
                    if (granted == LocationPermissionState.PRECISE) Priority.PRIORITY_HIGH_ACCURACY
                    else Priority.PRIORITY_BALANCED_POWER_ACCURACY
                )
                .setGranularity(Granularity.GRANULARITY_PERMISSION_LEVEL)
                .setMaxUpdateAgeMillis(MAX_AGE_MILLIS)
                .setDurationMillis(REQUEST_DURATION_MILLIS)
                .build()
            val reading = awaitLocation(request) ?: return LocationAcquisitionResult.Unavailable
            validateReading(reading, granted)
        } catch (error: CancellationException) {
            throw error
        } catch (_: SecurityException) {
            LocationAcquisitionResult.PermissionRequired
        } catch (_: Exception) {
            LocationAcquisitionResult.ProviderFailure
        }
    }

    private suspend fun awaitLocation(request: CurrentLocationRequest): Location? =
        suspendCancellableCoroutine { continuation ->
            val source = CancellationTokenSource()
            val pending = AtomicBoolean(true)
            continuation.invokeOnCancellation {
                pending.set(false)
                source.cancel()
            }
            if (!pending.get()) return@suspendCancellableCoroutine

            try {
                requestLocation(request, source.token).addOnCompleteListener(directExecutor) { task ->
                    if (!pending.compareAndSet(true, false)) return@addOnCompleteListener
                    when {
                        task.isCanceled -> continuation.resume(null)
                        task.isSuccessful -> continuation.resume(task.result)
                        else -> continuation.resumeWithException(
                            task.exception ?: IllegalStateException("Location request failed.")
                        )
                    }
                }
            } catch (error: Exception) {
                if (pending.compareAndSet(true, false)) {
                    source.cancel()
                    continuation.resumeWithException(error)
                }
            }
        }

    private fun validateReading(reading: Location, granted: LocationPermissionState): LocationAcquisitionResult {
        val timestamp = reading.elapsedRealtimeNanos
        val now = elapsedRealtimeNanos()
        if (timestamp <= 0L || timestamp > now) return LocationAcquisitionResult.InvalidOrStale
        val age = now - timestamp
        if (age > TimeUnit.MILLISECONDS.toNanos(MAX_AGE_MILLIS)) return LocationAcquisitionResult.InvalidOrStale

        val accuracy = if (reading.hasAccuracy()) reading.accuracy else null
        if (accuracy != null && (!accuracy.isFinite() || accuracy < 0f)) {
            return LocationAcquisitionResult.InvalidOrStale
        }
        val noteLocation = NoteLocation.validated(reading.latitude, reading.longitude, address = null)
            ?: return LocationAcquisitionResult.InvalidOrStale
        return LocationAcquisitionResult.Success(noteLocation, accuracy, TimeUnit.NANOSECONDS.toMillis(age), granted)
    }

    companion object {
        internal const val MAX_AGE_MILLIS = 30_000L
        internal const val REQUEST_DURATION_MILLIS = 15_000L
        internal const val TIMEOUT_MILLIS = 20_000L
        private val directExecutor = Executor { it.run() }

        // acquire checks the live permission before dispatch and again before returning the result.
        @SuppressLint("MissingPermission")
        fun create(context: Context): DeviceLocationProvider {
            val app = context.applicationContext
            return FusedDeviceLocationProvider(
                permission = { LocationPermissionState.current(app) },
                locationEnabled = {
                    ContextCompat.getSystemService(app, LocationManager::class.java)?.let {
                        LocationManagerCompat.isLocationEnabled(it)
                    } == true
                },
                playServicesAvailable = {
                    GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(app) == ConnectionResult.SUCCESS
                },
                requestLocation = { request, token ->
                    LocationServices.getFusedLocationProviderClient(app).getCurrentLocation(request, token)
                },
            )
        }
    }
}
