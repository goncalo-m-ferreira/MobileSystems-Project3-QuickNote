package pt.goncalomferreira.quicknote.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

internal enum class LocationPermissionState {
    NONE, APPROXIMATE, PRECISE;

    companion object {
        fun foregroundPermissions(): Array<String> = arrayOf(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )

        fun current(context: Context): LocationPermissionState = fromGrants(
            coarseGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
            fineGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
        )

        internal fun fromGrants(coarseGranted: Boolean, fineGranted: Boolean): LocationPermissionState = when {
            fineGranted -> PRECISE
            coarseGranted -> APPROXIMATE
            else -> NONE
        }
    }
}
