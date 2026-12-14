package pt.goncalomferreira.quicknote

import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.FutureTask
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class AccountAboutLayoutTest {
    @Test
    fun accountLayoutKeepsLabelEmailAndSaveUsableWithLargeText() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val checkLayout = FutureTask<Unit> {
            val context = instrumentation.targetContext
            val configuration = Configuration(context.resources.configuration).apply {
                fontScale = 2f
            }
            val themedContext = ContextThemeWrapper(
                context.createConfigurationContext(configuration),
                R.style.Theme_QuickNote
            )
            val root = LayoutInflater.from(themedContext)
                .inflate(R.layout.activity_account, null) as ScrollView
            val email = root.findViewById<TextView>(R.id.textViewEmail).apply {
                text = "long.display.name.for.a.quicknote.account@example.com"
            }
            val name = root.findViewById<EditText>(R.id.editTextDisplayName)
            val save = root.findViewById<View>(R.id.buttonSave)
            val back = root.findViewById<View>(R.id.buttonBack)

            val density = themedContext.resources.displayMetrics.density
            val width = (320 * density).roundToInt()
            val height = (240 * density).roundToInt()
            root.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, width, height)

            assertEquals(name.id, root.findViewById<View>(R.id.textViewDisplayNameLabel).labelFor)
            assertFalse(email is EditText)
            assertTrue(email.lineCount > 1)
            assertTrue(root.canScrollVertically(1))
            for (control in listOf(back, name, save)) {
                assertTrue(control.width >= (48 * density).roundToInt())
                assertTrue(control.height >= (48 * density).roundToInt())
            }
        }
        instrumentation.runOnMainSync(checkLayout)
        checkLayout.get()
    }

    @Test
    fun aboutExposesSectionHeadingsAndRetainsBothPortraits() {
        ActivityScenario.launch(AboutActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val headings = listOf(
                    R.id.textViewAboutTitle,
                    R.id.textViewProjectHeading,
                    R.id.textViewAuthorsHeading,
                    R.id.textViewTechnologiesHeading,
                    R.id.textViewReferencesHeading
                )
                for (id in headings) {
                    assertTrue(ViewCompat.isAccessibilityHeading(activity.findViewById(id)))
                }
                assertNotNull(activity.findViewById<ImageView>(R.id.imageViewGoncalo).drawable)
                assertNotNull(activity.findViewById<ImageView>(R.id.imageViewPedro).drawable)
                assertEquals(
                    activity.getString(R.string.about_references),
                    activity.findViewById<TextView>(R.id.textViewReferences).text.toString()
                )
            }
        }
    }
}
