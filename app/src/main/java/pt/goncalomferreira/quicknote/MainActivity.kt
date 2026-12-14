package pt.goncalomferreira.quicknote

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.PopupMenu
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import pt.goncalomferreira.quicknote.auth.SessionManager
import pt.goncalomferreira.quicknote.data.AppDatabase
import pt.goncalomferreira.quicknote.data.NoteDao
import pt.goncalomferreira.quicknote.model.NoteLocationChange
import pt.goncalomferreira.quicknote.network.ApiClient
import pt.goncalomferreira.quicknote.network.ApiNoteMapper
import java.io.IOException

class MainActivity : AppCompatActivity() {

    private lateinit var sessionManager: SessionManager
    private lateinit var noteDao: NoteDao
    private lateinit var dashboard: NotesDashboard
    private lateinit var buttonProfile: MaterialButton

    private var isRefreshingNotes = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        sessionManager = SessionManager(this)

        // Proteção da MainActivity: verifica se existe token guardado.
        if (sessionManager.getToken() == null) {
            redirectToLogin()
            return
        }

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.BLACK) { false }
        )
        setContentView(R.layout.activity_main)

        buttonProfile = findViewById(R.id.buttonProfile)
        buttonProfile.setOnClickListener { showProfileMenu() }

        dashboard = NotesDashboard(findViewById(R.id.main)) { note ->
            val intent = Intent(this, NoteEditActivity::class.java).apply {
                putExtra("NOTE_ID", note.id)
            }
            startActivity(intent)
        }

        updateProfileButton()

        // Obtém o DAO através da instância única da base de dados Room.
        noteDao = AppDatabase
            .getDatabase(applicationContext)
            .noteDao()

        val buttonNovaNota = findViewById<View>(R.id.buttonNovaNota)

        // Abre o ecrã de criação de uma nova nota.
        buttonNovaNota.setOnClickListener {
            val intent = Intent(this, NoteEditActivity::class.java)
            startActivity(intent)
        }

        val buttonSobre = findViewById<View>(R.id.buttonSobre)

        // Abre o ecrã com as informações sobre a aplicação.
        buttonSobre.setOnClickListener {
            val intent = Intent(this, AboutActivity::class.java)
            startActivity(intent)
        }
    }

    private fun updateProfileButton() {
        dashboard.showProfileName(sessionManager.getUserDisplayName())
    }

    private fun showProfileMenu() {
        val theme = ContextThemeWrapper(this, R.style.ThemeOverlay_QuickNote_Editorial_Popup)
        val popup = PopupMenu(theme, buttonProfile, android.view.Gravity.END)
        popup.menuInflater.inflate(R.menu.menu_profile, popup.menu)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menuAccount -> {
                    startActivity(Intent(this, AccountActivity::class.java))
                    true
                }
                R.id.menuLogout -> {
                    logout()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun logout() {
        buttonProfile.isEnabled = false
        val authHeader = sessionManager.getAuthorizationHeader()

        lifecycleScope.launch {
            if (authHeader != null) {
                try {
                    ApiClient.apiService.logout(authHeader)
                } catch (_: Exception) {
                    // Ignora falhas de rede no logout remoto (JWT é stateless)
                }
            }

            redirectToLogin()
        }
    }

    private fun refreshUserProfile(authHeader: String) {
        lifecycleScope.launch {
            try {
                val userResponse = ApiClient.apiService.getCurrentUser(authHeader)
                if (userResponse.isSuccessful) {
                    val user = userResponse.body()?.user
                    if (user != null) {
                        val email = user.email
                        val displayName = user.displayName

                        if (!email.isNullOrBlank()) {
                            sessionManager.saveUserEmail(email)
                        }
                        if (!displayName.isNullOrBlank()) {
                            sessionManager.saveUserDisplayName(displayName)
                        }
                        updateProfileButton()
                    }
                } else if (userResponse.code() == 401 || userResponse.code() == 403) {
                    redirectToLogin()
                }
            } catch (_: Exception) {
                // Ignora erros de rede para não prejudicar o funcionamento offline
            }
        }
    }

    override fun onResume() {
        super.onResume()

        val authHeader = sessionManager.getAuthorizationHeader()
        if (authHeader == null) {
            redirectToLogin()
            return
        }

        updateProfileButton()
        refreshUserProfile(authHeader)
        loadAndSyncNotes(authHeader)
    }

    private fun loadAndSyncNotes(authHeader: String) {
        lifecycleScope.launch {
            var ownerEmail = sessionManager.getUserEmail()

            // Se o email do utilizador não estiver guardado na sessão, tenta obter via GET /users/me
            if (ownerEmail.isNullOrBlank()) {
                try {
                    val userResponse = ApiClient.apiService.getCurrentUser(authHeader)
                    if (userResponse.isSuccessful) {
                        val fetchedEmail = userResponse.body()?.user?.email
                        if (!fetchedEmail.isNullOrBlank()) {
                            sessionManager.saveUserEmail(fetchedEmail)
                            ownerEmail = fetchedEmail
                        } else {
                            dashboard.showLoadFailure()
                            return@launch
                        }
                    } else if (userResponse.code() == 401 || userResponse.code() == 403) {
                        redirectToLogin()
                        return@launch
                    } else {
                        reportNotesLoadFailure(R.string.error_fetch_notes)
                        return@launch
                    }
                } catch (_: Exception) {
                    reportNotesLoadFailure(R.string.error_connection_showing_cache)
                    return@launch
                }
            }

            // 1. Carregar imediatamente o cache local do ownerEmail
            updateUIWithLocalCache(ownerEmail)

            // 2. Sincronizar com a API
            if (!isRefreshingNotes) {
                syncNotesFromApi(authHeader, ownerEmail)
            }
        }
    }

    private suspend fun updateUIWithLocalCache(
        ownerEmail: String,
        collectionConfirmed: Boolean = false
    ) {
        dashboard.showNotes(noteDao.getByOwnerEmail(ownerEmail), collectionConfirmed)
    }

    private suspend fun syncNotesFromApi(authHeader: String, ownerEmail: String) {
        isRefreshingNotes = true
        try {
            val response = ApiClient.apiService.getNotes(authHeader)

            if (sessionManager.getUserEmail() != ownerEmail ||
                sessionManager.getAuthorizationHeader() != authHeader
            ) return

            if (response.isSuccessful) {
                val apiNotes = checkNotNull(response.body()?.notes)
                val preserveLocationFor = apiNotes.mapNotNull { note ->
                    note.id.takeIf { ApiNoteMapper.locationChange(note) == NoteLocationChange.Unchanged }
                }.toSet()
                val convertedNotes = apiNotes.mapNotNull { ApiNoteMapper.toEntity(it, ownerEmail) }

                noteDao.replaceCacheForOwner(ownerEmail, convertedNotes, preserveLocationFor)
                if (sessionManager.getUserEmail() == ownerEmail &&
                    sessionManager.getAuthorizationHeader() == authHeader
                ) updateUIWithLocalCache(ownerEmail, collectionConfirmed = true)
            } else {
                when (response.code()) {
                    401, 403 -> redirectToLogin()
                    else -> {
                        reportNotesLoadFailure(R.string.error_fetch_notes)
                    }
                }
            }
        } catch (_: IOException) {
            if (sessionManager.getUserEmail() == ownerEmail &&
                sessionManager.getAuthorizationHeader() == authHeader
            ) reportNotesLoadFailure(R.string.error_connection_showing_cache)
        } catch (_: Exception) {
            if (sessionManager.getUserEmail() == ownerEmail &&
                sessionManager.getAuthorizationHeader() == authHeader
            ) reportNotesLoadFailure(R.string.error_fetch_notes)
        } finally {
            isRefreshingNotes = false
        }
    }

    private fun reportNotesLoadFailure(message: Int) {
        if (dashboard.showLoadFailure()) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun redirectToLogin() {
        sessionManager.clearSession()
        val intent = Intent(this, LoginActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(intent)
        finish()
    }
}
