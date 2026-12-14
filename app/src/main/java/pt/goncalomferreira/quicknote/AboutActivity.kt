package pt.goncalomferreira.quicknote

import android.graphics.Color
import android.os.Bundle
import android.view.View
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class AboutActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.BLACK) { false }
        )
        setContentView(R.layout.activity_about)
        ViewCompat.setAccessibilityHeading(findViewById(R.id.textViewAboutTitle), true)
        ViewCompat.setAccessibilityHeading(findViewById(R.id.textViewProjectHeading), true)
        ViewCompat.setAccessibilityHeading(findViewById(R.id.textViewAuthorsHeading), true)
        ViewCompat.setAccessibilityHeading(findViewById(R.id.textViewTechnologiesHeading), true)
        ViewCompat.setAccessibilityHeading(findViewById(R.id.textViewReferencesHeading), true)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { view, insets ->
            val safeInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(safeInsets.left, safeInsets.top, safeInsets.right, safeInsets.bottom)
            insets
        }

        // Botão voltar no cabeçalho
        val buttonBack = findViewById<View>(R.id.buttonBack)
        buttonBack?.setOnClickListener {
            finish()
        }
    }
}