package pt.goncalomferreira.quicknote.location

internal interface DeviceLocationProvider {
    suspend fun acquire(): LocationAcquisitionResult
}
