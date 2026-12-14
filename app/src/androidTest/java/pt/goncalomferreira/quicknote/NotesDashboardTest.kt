package pt.goncalomferreira.quicknote

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.adapter.NoteAdapter
import pt.goncalomferreira.quicknote.model.Note
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.FutureTask
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NotesDashboardTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun rowBindsTitlePreviewAndUpdatedDateAndClicksAsAWhole() = onMain {
        val fixture = fixture()
        val original = sampleNotes()
        var opened: Note? = null
        val adapter = NoteAdapter { opened = it }
        adapter.submitList(original)
        val holder = adapter.createViewHolder(fixture.list, 0)
        adapter.bindViewHolder(holder, 0)

        assertEquals(original[0].title, holder.title.text.toString())
        assertEquals(original[0].content, holder.content.text.toString())
        val expected = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
            .format(Date(original[0].updatedAt))
        assertEquals(expected, holder.date.text.toString())
        assertTrue(ViewCompat.isScreenReaderFocusable(holder.itemView))
        assertTrue(holder.itemView.performClick())
        assertSame(original[0], opened)

        adapter.onBindViewHolder(holder, 3)
        assertFalse(holder.content.isVisible)
        assertTrue(holder.itemView.performClick())
        assertSame(original[3], opened)
        adapter.onBindViewHolder(holder, 1)
        assertTrue(holder.content.isVisible)
        assertEquals(2, holder.content.maxLines)
    }

    @Test
    fun populatedPortraitHasReachableLabelledActionsAndAHeading() = onMain {
        val fixture = fixture()
        fixture.dashboard.showNotes(sampleNotes())
        fixture.layout(390, 800)
        assertControls(fixture.root)
        assertTrue(ViewCompat.isAccessibilityHeading(fixture.view(R.id.textViewTitulo)))
        val profile = fixture.root.findViewById<MaterialButton>(R.id.buttonProfile)
        assertEquals(fixture.root.context.getString(R.string.open_account_desc), profile.contentDescription)
        val menu = PopupMenu(fixture.root.context, profile).apply { inflate(R.menu.menu_profile) }.menu
        assertEquals(fixture.root.context.getString(R.string.account_title), menu.findItem(R.id.menuAccount).title)
        assertEquals(fixture.root.context.getString(R.string.logout_button), menu.findItem(R.id.menuLogout).title)
        assertTrue(fixture.list.isVisible)
        assertFalse(fixture.empty.isVisible)
        assertEquals(sampleNotes().size, fixture.list.adapter?.itemCount)
        capture("01-dashboard-populated.png", fixture.root)
    }

    @Test
    fun profileNameUpdatesOnTheSameAccessibleAccountAction() = onMain {
        val fixture = fixture()
        val profile = fixture.root.findViewById<MaterialButton>(R.id.buttonProfile)
        var opened = 0
        profile.setOnClickListener { opened++ }

        fixture.dashboard.showProfileName("Gonçalo")
        fixture.layout(390, 800)
        assertEquals("Gonçalo", profile.text.toString())
        assertEquals(profile.context.getString(R.string.open_named_account_desc, "Gonçalo"), profile.contentDescription)
        assertTrue(profile.performClick())
        assertEquals(1, opened)

        fixture.dashboard.showProfileName("Pedro")
        fixture.layout(390, 800)
        assertEquals("Pedro", profile.text.toString())
        assertEquals(profile.context.getString(R.string.open_named_account_desc, "Pedro"), profile.contentDescription)

        fixture.dashboard.showProfileName("  ")
        fixture.layout(390, 800)
        assertTrue(profile.text.isEmpty())
        assertEquals(profile.context.getString(R.string.open_account_desc), profile.contentDescription)
    }

    @Test
    fun longProfileNameFitsBesideSearchInCompactLandscapeAtLargeFontSize() = onMain {
        val fixture = fixture(fontScale = 2f, landscape = true)
        val profile = fixture.root.findViewById<MaterialButton>(R.id.buttonProfile)
        val fullName = "Alexandria Montgomery"
        fixture.dashboard.showProfileName(fullName)
        fixture.layout(640, 320)

        assertFalse(fixture.view(R.id.dashboardWordmark).isVisible)
        assertTrue(fixture.view(R.id.dashboardSearch).right < profile.left)
        assertTrue(profile.width >= fixture.dp(48))
        assertTrue(profile.height >= fixture.dp(48))
        assertTrue(profile.layout.getEllipsisCount(0) > 0)
        assertEquals(
            profile.context.getString(R.string.open_named_account_desc, fullName),
            profile.contentDescription
        )
    }

    @Test
    fun emptyCollectionRequiresConfirmationAndKeepsThePrimaryAction() = onMain {
        val fixture = fixture()
        fixture.search.setText("test")
        fixture.layout(390, 800)
        assertTrue(fixture.empty.isVisible)
        assertEquals(fixture.root.context.getString(R.string.dashboard_loading_notes), fixture.empty.text)
        assertFalse(fixture.list.isVisible)
        fixture.dashboard.showNotes(emptyList())
        assertTrue(fixture.empty.isVisible)
        assertEquals(fixture.root.context.getString(R.string.dashboard_loading_notes), fixture.empty.text)

        fixture.search.text.clear()
        fixture.dashboard.showNotes(emptyList(), collectionConfirmed = true)
        fixture.layout(390, 800)
        assertTrue(fixture.empty.isVisible)
        assertEquals(fixture.root.context.getString(R.string.empty_notes_message), fixture.empty.text)
        assertControls(fixture.root)
        capture("02-dashboard-empty.png", fixture.root)
        fixture.dashboard.showNotes(emptyList())
        assertTrue(fixture.empty.isVisible)
        assertEquals(fixture.root.context.getString(R.string.dashboard_loading_notes), fixture.empty.text)
    }

    @Test
    fun searchRetainsItsLabelAndFiltersTitleAndContentInOrder() = onMain {
        val fixture = fixture()
        fixture.dashboard.showNotes(sampleNotes())
        val input = fixture.root.findViewById<TextInputLayout>(R.id.dashboardSearch)
        assertEquals(fixture.root.context.getString(R.string.search_hint), input.hint)
        assertEquals(fixture.dp(4).toFloat(), input.boxCornerRadiusTopStart, 0.1f)
        assertTrue(input.startIconDrawable != null)
        assertEquals(EditorInfo.IME_ACTION_SEARCH, fixture.search.imeOptions and EditorInfo.IME_MASK_ACTION)

        // Render the settled floating label in the detached bitmap fixture.
        input.isHintAnimationEnabled = false
        fixture.search.setText(" PÃO ")
        fixture.search.requestFocus()
        fixture.layout(390, 800)
        assertEquals(1, fixture.list.adapter?.itemCount)
        assertEquals("Caderno de Łódź", fixture.list.getChildAt(0)
            .findViewById<TextView>(R.id.textViewNoteTitle).text.toString())
        fixture.search.setText("pão")
        fixture.layout(390, 800)
        capture("03-dashboard-search.png", fixture.root)

        fixture.search.setText(" ŁÓDŹ ")
        assertEquals(1, fixture.list.adapter?.itemCount)
        fixture.search.setText("missing")
        assertFalse(fixture.list.isVisible)
        assertTrue(fixture.empty.isVisible)
        assertEquals(fixture.root.context.getString(R.string.no_notes_found), fixture.empty.text)
        fixture.search.text.clear()
        fixture.layout(390, 800)
        val row = fixture.list.getChildAt(1)
        assertEquals(sampleNotes()[1].title, row.findViewById<TextView>(R.id.textViewNoteTitle).text)
    }

    @Test
    fun landscapeKeepsTheHeaderAndActionsOutsideTheScrollingList() = onMain {
        val fixture = fixture(landscape = true)
        fixture.dashboard.showNotes(sampleNotes())
        fixture.layout(720, 405)
        assertControls(fixture.root)
        assertTrue(fixture.view(R.id.textViewTitulo).isVisible)
        assertTrue(fixture.list.height > fixture.dp(150))
        assertTrue(fixture.list.bottom <= fixture.view(R.id.dashboardActionRule).top)
        assertFalse(fixture.view(R.id.dashboardWordmark).isVisible)
        assertTrue(fixture.view(R.id.dashboardBrandRule).isVisible)
        assertTrue(fixture.view(R.id.dashboardSearch).right < fixture.view(R.id.buttonProfile).left)
        capture("04-dashboard-landscape.png", fixture.root)
    }

    @Test
    fun narrowPortraitAtDoubleFontScaleWrapsTheTitleWithoutOverlappingTheDate() = onMain {
        val fixture = fixture(fontScale = 2f)
        fixture.dashboard.showNotes(sampleNotes())
        fixture.layout(320, 720)
        assertControls(fixture.root)
        val row = fixture.list.getChildAt(1)
        val title = row.findViewById<TextView>(R.id.textViewNoteTitle)
        val date = row.findViewById<TextView>(R.id.textViewNoteDate)
        val preview = row.findViewById<TextView>(R.id.textViewNoteContent)
        assertEquals(2, title.lineCount)
        assertEquals(0, date.layout.getEllipsisCount(0))
        assertTrue(date.top >= title.bottom)
        assertEquals(row.width, title.width)
        assertTrue(preview.top > date.bottom)
        assertTrue(preview.lineCount <= 2)
        assertTrue(row.height >= fixture.dp(48))
        val wordmark = fixture.root.findViewById<TextView>(R.id.dashboardWordmark)
        assertTrue(wordmark.lineCount == 1)
        assertTrue(wordmark.layout.getLineWidth(0) <= wordmark.width)
        assertTrue(wordmark.top >= 0)
        assertTrue(wordmark.bottom <= fixture.view(R.id.dashboardBrandRule).top)
        capture("05-dashboard-large-font.png", fixture.root)
    }

    @Test
    fun shortLandscapeViewportReflowsTheHeaderAndKeepsActionsReachable() = onMain {
        val fixture = fixture(fontScale = 2f, landscape = true)
        fixture.dashboard.showNotes(sampleNotes())
        fixture.layout(720, 405)
        assertTrue(fixture.view(R.id.textViewTitulo).isVisible)

        // Measure the usable height separately from inset dispatch in a real window.
        fixture.layout(720, 181)
        assertFalse("The short viewport uses the compact header", fixture.view(R.id.textViewTitulo).isVisible)
        assertControls(fixture.root)
        assertTrue(fixture.view(R.id.dashboardSearch).right < fixture.view(R.id.buttonProfile).left)
        assertTrue(fixture.view(R.id.layoutBottomBar).bottom <= fixture.root.height)
        assertTrue(fixture.list.isVisible)
        assertTrue(fixture.list.height > 0)

        fixture.layout(720, 405)
        assertTrue(fixture.view(R.id.textViewTitulo).isVisible)
        assertTrue(fixture.list.isVisible)
    }

    @Test
    fun actualPortraitKeyboardAllowsTappingNewNote() = withKeyboard(landscape = false)

    @Test
    fun actualLandscapeKeyboardAllowsTappingNewNote() = withKeyboard(landscape = true)

    private fun withKeyboard(landscape: Boolean) {
        ActivityScenario.launch(AboutActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.requestedOrientation = if (landscape) {
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
            }
            val orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE
                else Configuration.ORIENTATION_PORTRAIT
            awaitActivity(scenario) {
                it.resources.configuration.orientation == orientation && it.hasWindowFocus()
            }
            var clicks = 0
            scenario.onActivity { activity ->
                activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                activity.setContentView(R.layout.activity_main)
                NotesDashboard(activity.findViewById(R.id.main)) {}.showNotes(sampleNotes())
                activity.findViewById<View>(R.id.buttonNovaNota).setOnClickListener { clicks++ }
            }
            onView(withId(R.id.editTextSearch)).perform(click())
            scenario.onActivity { activity ->
                val search = activity.findViewById<EditText>(R.id.editTextSearch)
                WindowCompat.getInsetsController(activity.window, search).show(WindowInsetsCompat.Type.ime())
            }

            awaitActivity(scenario) { activity ->
                val root = activity.findViewById<View>(R.id.main)
                val imeType = WindowInsetsCompat.Type.ime()
                val insets = ViewCompat.getRootWindowInsets(root)
                val action = root.findViewById<View>(R.id.buttonNovaNota)
                val bounds = Rect()
                val window = Rect()
                activity.window.decorView.getGlobalVisibleRect(window)
                insets != null && insets.isVisible(imeType) && action.getGlobalVisibleRect(bounds) &&
                    bounds.height() == action.height && bounds.bottom <= window.bottom - insets.getInsets(imeType).bottom
            }
            onView(withId(R.id.buttonNovaNota)).perform(click())
            scenario.onActivity { assertEquals(1, clicks) }
        }
    }

    private fun awaitActivity(scenario: ActivityScenario<AboutActivity>, ready: (AboutActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            var matched = false
            scenario.onActivity { matched = ready(it) }
            if (matched) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("The dashboard harness did not reach the requested window state")
    }

    private fun assertControls(root: View) {
        val minimum = (48 * root.resources.displayMetrics.density).roundToInt()
        val actions = listOf(R.id.buttonProfile, R.id.buttonSobre, R.id.buttonNovaNota)
        for (id in actions + R.id.editTextSearch) {
            val control = root.findViewById<TextView>(id)
            assertTrue(control.isVisible)
            assertTrue(control.isFocusable)
            assertTrue(control.width >= minimum)
            assertTrue(control.height >= minimum)
            if (id in actions) {
                assertTrue(control.isClickable)
                assertTrue(control.text.isNotBlank() || !control.contentDescription.isNullOrBlank())
                assertTrue((control as MaterialButton).icon != null)
            }
        }
        val about = root.findViewById<View>(R.id.buttonSobre)
        val newNote = root.findViewById<TextView>(R.id.buttonNovaNota)
        assertTrue(about.right < newNote.left)
        assertTrue(newNote.right <= root.findViewById<View>(R.id.layoutBottomBar).width)
        assertTrue((0 until newNote.lineCount).all { newNote.layout.getEllipsisCount(it) == 0 })
    }

    private fun fixture(fontScale: Float = 1f, landscape: Boolean = false): Fixture {
        val app = instrumentation.targetContext
        val configuration = Configuration(app.resources.configuration).apply {
            this.fontScale = fontScale
            orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE
                else Configuration.ORIENTATION_PORTRAIT
            setLocale(Locale.UK)
        }
        val context = ContextThemeWrapper(app.createConfigurationContext(configuration), R.style.Theme_QuickNote)
        val root = LayoutInflater.from(context).inflate(R.layout.activity_main, null)
        root.layoutDirection = View.LAYOUT_DIRECTION_LTR
        return Fixture(root)
    }

    private class Fixture(val root: View) {
        val dashboard = NotesDashboard(root) {}
        val search: EditText = root.findViewById(R.id.editTextSearch)
        val list: RecyclerView = root.findViewById(R.id.recyclerViewNotas)
        val empty: TextView = root.findViewById(R.id.textViewSemNotas)
        val density = root.resources.displayMetrics.density

        fun view(id: Int): View = root.findViewById(id)
        fun dp(value: Int): Int = (value * density).roundToInt()

        fun layout(width: Int, height: Int) {
            val w = View.MeasureSpec.makeMeasureSpec(dp(width), View.MeasureSpec.EXACTLY)
            val h = View.MeasureSpec.makeMeasureSpec(dp(height), View.MeasureSpec.EXACTLY)
            // A compact header can request a second pass after the first real measurement.
            repeat(2) {
                root.forceLayout()
                view(R.id.dashboardColumn).forceLayout()
                root.measure(w, h)
                root.layout(0, 0, dp(width), dp(height))
            }
        }
    }

    @Test
    fun clearSearchRestoresAllResultsAndLeavesFocusInTheField() = onMain {
        val fixture = fixture()
        fixture.dashboard.showNotes(sampleNotes())
        fixture.layout(390, 800)
        val field = fixture.root.findViewById<TextInputLayout>(R.id.dashboardSearch)
        assertFalse(field.isEndIconVisible)
        fixture.search.setText("pão")
        fixture.layout(390, 800)
        assertTrue(field.isEndIconVisible)
        val clear = field.findViewById<View>(com.google.android.material.R.id.text_input_end_icon)
        assertEquals(fixture.root.context.getString(R.string.dashboard_clear_search), clear.contentDescription)
        assertTrue(clear.width >= fixture.dp(48))
        assertTrue(clear.height >= fixture.dp(48))
        assertTrue(clear.performClick())
        assertTrue(fixture.search.isFocused)
        assertTrue(fixture.search.text.isEmpty())
        assertFalse(field.isEndIconVisible)
        assertEquals(sampleNotes().size, fixture.list.adapter?.itemCount)
    }

    @Test
    fun failedRefreshReplacesLoadingOrEmptyButKeepsCachedResults() = onMain {
        val fixture = fixture()
        fixture.layout(390, 800)
        assertEquals(fixture.root.context.getString(R.string.dashboard_loading_notes), fixture.empty.text)
        capture("06-dashboard-loading.png", fixture.root)
        fixture.dashboard.showNotes(emptyList(), collectionConfirmed = true)
        fixture.dashboard.showLoadFailure()
        fixture.layout(390, 800)
        assertTrue(fixture.empty.isVisible)
        assertEquals(fixture.root.context.getString(R.string.dashboard_load_failed), fixture.empty.text)
        capture("07-dashboard-failed-refresh.png", fixture.root)

        fixture.dashboard.showNotes(sampleNotes())
        fixture.dashboard.showLoadFailure()
        assertTrue(fixture.list.isVisible)
        assertEquals(sampleNotes().size, fixture.list.adapter?.itemCount)
        assertFalse(fixture.empty.isVisible)
        fixture.search.setText("no match")
        assertEquals(fixture.root.context.getString(R.string.no_notes_found), fixture.empty.text)
        fixture.search.text.clear()
        assertTrue(fixture.list.isVisible)
    }

    private fun capture(name: String, root: View) {
        if (InstrumentationRegistry.getArguments().getString("captureDashboard") != "true") return
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(bitmap))
            File(instrumentation.targetContext.cacheDir, name).outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun onMain(block: () -> Unit) {
        val task = FutureTask(block, Unit)
        instrumentation.runOnMainSync(task)
        task.get()
    }
}

private fun sampleNotes() = listOf(
    Note(1, "Caderno de Łódź", "Café, pão e maçãs para a viagem. O comboio sai às oito.",
        updatedAt = 1789552800000L),
    Note(2, "Project notes for the final presentation and accessibility review",
        "Check the slides, rehearse the introduction and bring the printed feedback. " +
            "Leave time to review the last section before sharing it with the group.",
        updatedAt = 1789466400000L),
    Note(3, "Zażółć gęślą jaźń", "Spotkanie w Białymstoku. Przynieś notatki z zajęć.",
        updatedAt = 1789380000000L),
    Note(4, "Livraria em São João", "", updatedAt = 1789293600000L),
    Note(5, "Reading list", "Finish the chapter on typography and annotate the examples.",
        updatedAt = 1789207200000L)
)
