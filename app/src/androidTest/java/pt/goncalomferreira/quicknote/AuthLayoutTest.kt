package pt.goncalomferreira.quicknote

import android.content.res.Configuration
import android.graphics.Rect
import android.text.method.PasswordTransformationMethod
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class AuthLayoutTest {

    @Test
    fun loginLabelsAndActionsAreReachableInShortLandscape() = checkLayout(
        R.layout.activity_login,
        listOf(R.id.editTextLoginEmailLabel to R.id.editTextLoginEmail,
            R.id.editTextLoginPasswordLabel to R.id.editTextLoginPassword),
        listOf(R.id.buttonLogin, R.id.buttonGoToRegister, R.id.buttonLoginAbout)
    )

    @Test
    fun registrationLabelsAndActionsAreReachableInShortLandscape() = checkLayout(
        R.layout.activity_register,
        listOf(R.id.editTextRegisterEmailLabel to R.id.editTextRegisterEmail,
            R.id.editTextRegisterPasswordLabel to R.id.editTextRegisterPassword,
            R.id.editTextRegisterConfirmPasswordLabel to R.id.editTextRegisterConfirmPassword),
        listOf(R.id.buttonRegister, R.id.buttonBackToLogin)
    )

    private fun checkLayout(
        layoutId: Int,
        fields: List<Pair<Int, Int>>,
        actions: List<Int>
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var result: Result<Unit>? = null
        instrumentation.runOnMainSync {
            result = runCatching {
                val context = instrumentation.targetContext
                val configuration = Configuration(context.resources.configuration).apply {
                    fontScale = 2f
                    orientation = Configuration.ORIENTATION_LANDSCAPE
                }
                val scaledContext = context.createConfigurationContext(configuration)
                val inflater = LayoutInflater.from(ContextThemeWrapper(scaledContext, R.style.Theme_QuickNote))
                val root = inflater.inflate(layoutId, null) as ScrollView
                val density = root.resources.displayMetrics.density
                val minTarget = root.resources.getDimensionPixelSize(R.dimen.editorial_touch_target)
                val width = (480 * density).roundToInt()
                val height = (220 * density).roundToInt()
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                )
                root.layout(0, 0, width, height)
                assertTrue(root.canScrollVertically(1))

                for ((index, field) in fields.withIndex()) {
                    val (labelId, inputId) = field
                    val label = root.findViewById<TextView>(labelId)
                    val input = root.findViewById<EditText>(inputId)
                    assertEquals(input.id, label.labelFor)
                    assertTrue(label.text.isNotBlank())
                    if (index > 0) {
                        assertTrue(input.transformationMethod is PasswordTransformationMethod)
                    }
                    assertReachable(root, input, minTarget)
                }
                for (id in actions) {
                    assertReachable(root, root.findViewById(id), minTarget)
                }
            }
        }
        checkNotNull(result).getOrThrow()
    }

    private fun assertReachable(root: ScrollView, target: View, minTarget: Int) {
        assertTrue(target.width >= minTarget && target.height >= minTarget)
        assertTrue(target.isFocusable)
        val bounds = Rect(0, 0, target.width, target.height)
        target.requestRectangleOnScreen(Rect(bounds), true)
        root.offsetDescendantRectToMyCoords(target, bounds)
        assertTrue(bounds.top >= root.scrollY)
        assertTrue(bounds.bottom <= root.scrollY + root.height)
    }
}
