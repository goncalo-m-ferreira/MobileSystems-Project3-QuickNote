package pt.goncalomferreira.quicknote.location

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import pt.goncalomferreira.quicknote.model.NoteLocation
import java.io.IOException
import java.util.Locale
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException

internal class AndroidLocationAddressResolver(
    private val isPresent: () -> Boolean,
    private val useAsyncApi: Boolean,
    private val requestAsync: (NoteLocation, (Result<List<Address>?>) -> Unit) -> Unit,
    private val requestBlocking: (NoteLocation) -> List<Address>?,
    private val deadlineMillis: Long = 9_000,
) : LocationAddressResolver {

    override suspend fun resolve(location: NoteLocation, detail: AddressDetail): AddressResolutionResult = try {
        withTimeoutOrNull(deadlineMillis) {
            if (!isPresent()) return@withTimeoutOrNull AddressResolutionResult.GeocoderUnavailable
            val addresses = if (useAsyncApi) awaitAsync(location) else awaitBlocking(location)
            addresses.orEmpty().firstNotNullOfOrNull { address ->
                selectAddress(location, address, detail)
            }?.let { AddressResolutionResult.Resolved(it) } ?: AddressResolutionResult.NoUsableAddress
        } ?: AddressResolutionResult.Timeout
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        AddressResolutionResult.ProviderFailure
    }

    private suspend fun awaitAsync(location: NoteLocation): List<Address>? =
        suspendCancellableCoroutine { continuation ->
            val delivered = AtomicBoolean()
            continuation.invokeOnCancellation { delivered.set(true) }
            if (!continuation.isActive) return@suspendCancellableCoroutine
            try {
                requestAsync(location) { result ->
                    if (delivered.compareAndSet(false, true)) continuation.resumeWith(result)
                }
            } catch (error: Exception) {
                if (delivered.compareAndSet(false, true)) continuation.resumeWithException(error)
            }
        }

    private suspend fun awaitBlocking(location: NoteLocation): List<Address>? =
        suspendCancellableCoroutine { continuation ->
            // The caller can stop waiting even if the system's blocking call ignores interruption.
            // One shared worker and no queue bound the cost of a stalled platform service.
            if (!continuation.isActive) return@suspendCancellableCoroutine
            val work = legacyWorker.submit {
                if (continuation.isActive) {
                    val result = try {
                        Result.success(requestBlocking(location))
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                    continuation.resumeWith(result)
                }
            }
            continuation.invokeOnCancellation { work.cancel(true) }
        }

    private fun selectAddress(location: NoteLocation, address: Address, detail: AddressDetail): String? {
        fun valid(value: String?): String? = value?.trim()?.takeIf {
            NoteLocation.isValid(location.latitude, location.longitude, it)
        }

        val locality = valid(address.locality) ?: valid(address.subAdminArea)
        val area = listOfNotNull(locality, valid(address.adminArea), valid(address.countryName))
            .distinctBy { it.lowercase(Locale.ROOT) }
        val areaDescription = valid(area.joinToString(", ")) ?: area.firstOrNull()
        if (detail == AddressDetail.AREA) return areaDescription

        if (address.maxAddressLineIndex >= 0) valid(address.getAddressLine(0))?.let { return it }
        val street = valid(address.thoroughfare)?.let { name ->
            listOfNotNull(name, valid(address.subThoroughfare))
                .distinctBy { it.lowercase(Locale.ROOT) }.joinToString(" ")
        }
        val parts = (listOfNotNull(valid(street)) + area + listOfNotNull(valid(address.postalCode)))
            .distinctBy { it.lowercase(Locale.ROOT) }
        return valid(parts.joinToString(", ")) ?: areaDescription
    }

    companion object {
        private const val MAX_RESULTS = 1

        private val legacyWorker = ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, SynchronousQueue()
        ) { work -> Thread(work, "quicknote-geocoder").apply { isDaemon = true } }

        fun create(context: Context): LocationAddressResolver {
            val app = context.applicationContext
            fun geocoder() = Geocoder(app, Locale.getDefault())
            return AndroidLocationAddressResolver(
                isPresent = Geocoder::isPresent,
                useAsyncApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                requestAsync = { location, callback ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        requestModern(geocoder(), location, callback)
                    }
                },
                requestBlocking = { requestLegacy(geocoder(), it) }
            )
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        private fun requestModern(
            geocoder: Geocoder,
            location: NoteLocation,
            callback: (Result<List<Address>?>) -> Unit
        ) {
            geocoder.getFromLocation(location.latitude, location.longitude, MAX_RESULTS,
                object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        callback(Result.success(addresses))
                    }

                    override fun onError(errorMessage: String?) {
                        callback(Result.failure(IOException()))
                    }
                })
        }

        @Suppress("DEPRECATION")
        private fun requestLegacy(geocoder: Geocoder, location: NoteLocation): List<Address>? =
            geocoder.getFromLocation(location.latitude, location.longitude, MAX_RESULTS)
    }
}
