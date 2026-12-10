package pt.goncalomferreira.quicknote

import android.graphics.Rect
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.model.Note

@RunWith(AndroidJUnit4::class)
class NoteEditorLayoutTest {
    @Test
    fun cameraAndGalleryTextAndIconsFollowEnabledState() = onMain {
        val root = inflater().inflate(R.layout.activity_note_edit, null)
        val buttons = listOf(R.id.buttonCamera, R.id.buttonGallery).map { root.findViewById<MaterialButton>(it) }
        val green = ContextCompat.getColor(root.context, R.color.quicknote_green_action)
        val subdued = ContextCompat.getColor(root.context, R.color.quicknote_text_secondary)

        for (button in buttons) {
            for ((enabled, expected) in listOf(true to green, false to subdued, true to green)) {
                button.isEnabled = enabled
                assertEquals(expected, button.currentTextColor)
                val tint = checkNotNull(button.iconTint)
                assertEquals(expected, tint.getColorForState(button.drawableState, tint.defaultColor))
            }
        }
    }

    @Test
    fun saveAndAttachmentControlsFitPortraitLandscapeAndKeyboardViewports() = onMain {
        verifyViewport(320, 740, 0)
        verifyViewport(390, 740, 0)
        verifyViewport(720, 340, 0)
        verifyViewport(720, 340, 170)
    }

    @Test
    fun editorFieldsRequestNonFullscreenImeAndKeepTheirLineModes() = onMain {
        val root = inflater().inflate(R.layout.activity_note_edit, null)
        val fields = listOf(R.id.editTextTitulo to false, R.id.editTextConteudo to true)

        for ((id, multiline) in fields) {
            val field = root.findViewById<EditText>(id)
            val editorInfo = EditorInfo()
            checkNotNull(field.onCreateInputConnection(editorInfo))
            assertTrue(editorInfo.imeOptions and EditorInfo.IME_FLAG_NO_FULLSCREEN != 0)
            assertEquals(EditorInfo.IME_ACTION_UNSPECIFIED, field.imeOptions and EditorInfo.IME_MASK_ACTION)
            assertEquals(multiline, editorInfo.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
        }
    }

    @Test
    fun unsavedTextIsComparedWithTheLatestSavedNote() {
        val newNote = NoteEditorState()
        assertFalse(newNote.hasUnsavedText(" ", ""))
        assertTrue(newNote.hasUnsavedText("Draft", ""))
        val saved = NoteEditorState(note = Note(title = "Saved", content = "Content"))
        assertFalse(saved.hasUnsavedText("Saved ", " Content"))
        assertTrue(saved.hasUnsavedText("Saved", "Changed content"))
        assertTrue(saved.hasUnsavedText("", "Content"))
    }

    private fun verifyViewport(widthDp: Int, heightDp: Int, keyboardDp: Int) {
        val inflater = inflater()
        val root = inflater.inflate(R.layout.activity_note_edit, null)
        fun dp(value: Int) = (value * root.resources.displayMetrics.density + 0.5f).toInt()
        val keyboard = dp(keyboardDp)
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, dp(24), 0, dp(24)))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, keyboard))
            .build()
        applyNoteEditorInsets(root, insets)

        val strip = root.findViewById<LinearLayout>(R.id.attachmentStrip)
        val horizontal = root.findViewById<HorizontalScrollView>(R.id.attachmentScroll)
        horizontal.visibility = View.VISIBLE
        repeat(10) {
            val tile = inflater.inflate(R.layout.item_note_attachment, strip, false)
            tile.findViewById<MaterialButton>(R.id.attachmentItemAction)
                .setText(if (it == 9) R.string.attachment_undo else R.string.attachment_remove)
            if (it == 9) tile.findViewById<View>(R.id.attachmentItemRetry).visibility = View.VISIBLE
            strip.addView(tile)
        }

        root.measure(
            View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(heightDp), View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, dp(widthDp), dp(heightDp))
        val verticalPadding = ((if (keyboardDp > 0) 8 else 16) * root.resources.displayMetrics.density).toInt()
        assertEquals(maxOf(keyboard, dp(24)) + verticalPadding, root.paddingBottom)

        val camera = root.findViewById<View>(R.id.buttonCamera)
        val gallery = root.findViewById<View>(R.id.buttonGallery)
        assertTrue(camera.width >= dp(48) && gallery.width >= dp(48))
        assertTrue(camera.right <= gallery.left)

        val save = root.findViewById<View>(R.id.buttonGuardar)
        val saveBounds = Rect(0, 0, save.width, save.height)
        (root as android.view.ViewGroup).offsetDescendantRectToMyCoords(save, saveBounds)
        assertTrue(save.height >= dp(48))
        assertTrue(saveBounds.bottom <= root.height - root.paddingBottom)

        val vertical = root.findViewById<NestedScrollView>(R.id.layoutConteudoContainer)
        assertTrue(vertical.height > 0)
        horizontal.scrollTo(strip.width, 0)
        assertTrue(horizontal.scrollX > 0)
        vertical.scrollTo(0, vertical.getChildAt(0).height)
        val retry = strip.getChildAt(9).findViewById<View>(R.id.attachmentItemRetry)
        val retryPosition = IntArray(2).also(retry::getLocationInWindow)
        val viewportPosition = IntArray(2).also(vertical::getLocationInWindow)
        val top = retryPosition[1] - viewportPosition[1]
        assertTrue("Retry starts at $top for ${widthDp}x$heightDp with IME $keyboardDp", top >= 0)
        assertTrue("Retry ends at ${top + retry.height} in a viewport of ${vertical.height}",
            top + retry.height <= vertical.height)
    }

    private fun inflater(): LayoutInflater {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return LayoutInflater.from(ContextThemeWrapper(context, R.style.Theme_QuickNote))
    }

    private fun onMain(block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var result: Result<Unit>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        checkNotNull(result).getOrThrow()
    }
}
