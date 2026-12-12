package pt.goncalomferreira.quicknote.location

import android.content.Intent
import android.net.Uri
import pt.goncalomferreira.quicknote.model.NoteLocation
import java.math.BigDecimal

internal fun openLocationInMaps(location: NoteLocation, launch: (Intent) -> Unit): Boolean {
    val coordinates = listOf(location.latitude, location.longitude)
        .joinToString(",") { BigDecimal.valueOf(it).toPlainString() }
    val geo = Uri.parse("geo:0,0?q=$coordinates")
    if (launchMap(geo, launch)) return true
    val fallback = Uri.Builder()
        .scheme("https")
        .authority("www.google.com")
        .path("/maps/search/")
        .appendQueryParameter("api", "1")
        .appendQueryParameter("query", coordinates)
        .build()
    return launchMap(fallback, launch)
}

private fun launchMap(uri: Uri, launch: (Intent) -> Unit): Boolean = try {
    launch(Intent(Intent.ACTION_VIEW, uri))
    true
} catch (_: RuntimeException) {
    // Includes unavailable handlers, security restrictions and platform launch errors.
    false
}
