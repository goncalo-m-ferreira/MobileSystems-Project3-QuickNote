package pt.goncalomferreira.quicknote.auth

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

class SessionManager(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun saveToken(token: String) {
        val cleanToken = if (token.startsWith("Bearer ", ignoreCase = true)) {
            token.substring(7).trim()
        } else {
            token.trim()
        }
        prefs.edit()
            .putString(KEY_JWT_TOKEN, cleanToken)
            .putString(KEY_SESSION_REVISION, UUID.randomUUID().toString())
            .apply()
    }

    fun getToken(): String? {
        val token = prefs.getString(KEY_JWT_TOKEN, null)
        return if (!token.isNullOrBlank()) token else null
    }

    fun getAuthorizationHeader(): String? {
        val token = getToken()
        return if (!token.isNullOrBlank()) "Bearer $token" else null
    }

    fun saveUserEmail(email: String) {
        val cleanEmail = email.trim()
        if (prefs.getString(KEY_USER_EMAIL, null) == cleanEmail) return
        prefs.edit()
            .putString(KEY_USER_EMAIL, cleanEmail)
            .putString(KEY_SESSION_REVISION, UUID.randomUUID().toString())
            .apply()
    }

    fun getUserEmail(): String? {
        val email = prefs.getString(KEY_USER_EMAIL, null)
        return if (!email.isNullOrBlank()) email else null
    }

    fun saveUserDisplayName(displayName: String) {
        prefs.edit().putString(KEY_USER_DISPLAY_NAME, displayName.trim()).apply()
    }

    fun getUserDisplayName(): String? {
        val displayName = prefs.getString(KEY_USER_DISPLAY_NAME, null)
        return if (!displayName.isNullOrBlank()) displayName else null
    }

    internal fun sessionRevision(): String? = prefs.getString(KEY_SESSION_REVISION, null)

    internal fun observeSessionAccess(onChanged: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_JWT_TOKEN || key == KEY_USER_EMAIL || key == KEY_SESSION_REVISION) {
                onChanged()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun clearSession() {
        prefs.edit()
            .remove(KEY_JWT_TOKEN)
            .remove(KEY_USER_EMAIL)
            .remove(KEY_USER_DISPLAY_NAME)
            .putString(KEY_SESSION_REVISION, UUID.randomUUID().toString())
            .apply()
    }

    companion object {
        private const val PREF_NAME = "quicknote_session"
        private const val KEY_JWT_TOKEN = "jwt_token"
        private const val KEY_SESSION_REVISION = "session_revision"
        private const val KEY_USER_EMAIL = "user_email"
        private const val KEY_USER_DISPLAY_NAME = "user_display_name"
    }
}
