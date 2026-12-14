package pt.goncalomferreira.quicknote

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.attachments.NoteAttachmentViewModel
import pt.goncalomferreira.quicknote.attachments.PhotoViewerDialogFragment
import pt.goncalomferreira.quicknote.auth.SessionManager
import pt.goncalomferreira.quicknote.location.AddressDetail
import pt.goncalomferreira.quicknote.location.AddressResolutionResult
import pt.goncalomferreira.quicknote.location.DeviceLocationProvider
import pt.goncalomferreira.quicknote.location.LocationAddressResolver
import pt.goncalomferreira.quicknote.location.LocationAcquisitionResult
import pt.goncalomferreira.quicknote.location.LocationPermissionState
import pt.goncalomferreira.quicknote.model.Note
import pt.goncalomferreira.quicknote.model.NoteLocation
import pt.goncalomferreira.quicknote.model.NoteLocationChange
import java.io.File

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
    fun refreshTextFollowsAttachmentActionColours() = onMain {
        val root = inflater().inflate(R.layout.activity_note_edit, null)
        val refresh = root.findViewById<MaterialButton>(R.id.attachmentRefresh)
        for ((enabled, colour) in listOf(
            true to R.color.quicknote_green_action,
            false to R.color.quicknote_text_secondary,
            true to R.color.quicknote_green_action
        )) {
            refresh.isEnabled = enabled
            assertEquals(ContextCompat.getColor(root.context, colour), refresh.currentTextColor)
        }
    }

    @Test
    fun viewerRecreationRetainsDraftAndDismissalRestoresEditorActions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val prefs = app.getSharedPreferences("quicknote_session", Context.MODE_PRIVATE)
        check(!prefs.contains("jwt_token") && !prefs.contains("user_email"))
        val session = SessionManager(app)
        val image = File.createTempFile("viewer-recreation-", ".png", app.cacheDir)
        try {
            val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
            try {
                image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            session.saveUserEmail("viewer-recreation@example.invalid")
            session.saveToken("synthetic-local-only")
            ActivityScenario.launch(NoteEditActivity::class.java).use { scenario ->
                lateinit var attachments: NoteAttachmentViewModel
                scenario.onActivity { activity ->
                    attachments = ViewModelProvider(activity)[NoteAttachmentViewModel::class.java]
                    activity.findViewById<EditText>(R.id.editTextTitulo).setText("Synthetic viewer draft")
                    activity.findViewById<EditText>(R.id.editTextConteudo).setText("Pending content")
                }
                val second = runBlocking {
                    attachments.addPendingAttachment(image, "image/png")
                    attachments.addPendingAttachment(image, "image/png")
                }
                val snapshot = attachments.state.value
                // StateFlow renders the attachment rows when the editor collector is active.
                val deadline = SystemClock.uptimeMillis() + 10_000
                var thumbnailCount = 0
                while (thumbnailCount < 2 && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { activity ->
                        thumbnailCount = activity.findViewById<LinearLayout>(R.id.attachmentStrip).childCount
                    }
                    if (thumbnailCount < 2) SystemClock.sleep(50)
                }
                assertEquals("Staged thumbnails in editor state ${scenario.state}", 2, thumbnailCount)
                scenario.onActivity { activity ->
                    val manager = activity.supportFragmentManager
                    val strip = activity.findViewById<LinearLayout>(R.id.attachmentStrip)
                    val tile = strip.getChildAt(1)
                    assertEquals(activity.getString(R.string.attachment_state_pending),
                        tile.findViewById<TextView>(R.id.attachmentItemState).text.toString())
                    val thumb = tile.findViewById<View>(R.id.attachmentThumbnail)
                    assertTrue(thumb.performClick())
                    thumb.performClick()
                    assertEquals(1, manager.fragments.count { it.tag == PhotoViewerDialogFragment.TAG })
                    assertEquals("local:${second.localId}", activity.photoViewerForDialog?.state?.value?.currentKey)
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    val fragment = activity.supportFragmentManager
                        .findFragmentByTag(PhotoViewerDialogFragment.TAG) as PhotoViewerDialogFragment
                    val window = checkNotNull(fragment.requireDialog().window)
                    assertFalse(WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars)
                    assertEquals("local:${second.localId}", activity.photoViewerForDialog?.state?.value?.currentKey)
                    assertFalse(activity.findViewById<View>(R.id.buttonCamera).isEnabled)
                    fragment.requireView().findViewById<View>(R.id.photoViewerClose).performClick()
                    assertTrue(activity.findViewById<View>(R.id.buttonCamera).isEnabled)
                    assertTrue(activity.findViewById<View>(R.id.buttonGallery).isEnabled)
                    assertTrue(WindowCompat.getInsetsController(
                        activity.window, activity.window.decorView
                    ).isAppearanceLightStatusBars)
                    assertEquals("Synthetic viewer draft",
                        activity.findViewById<EditText>(R.id.editTextTitulo).text.toString())
                    assertEquals("Pending content",
                        activity.findViewById<EditText>(R.id.editTextConteudo).text.toString())
                    assertEquals(snapshot, attachments.state.value)
                }
            }
        } finally {
            session.clearSession()
            image.delete()
        }
    }

    @Test
    fun locationAcquisitionAndDraftSurviveActualRecreationWithoutDuplicateRequests() = withLocationEditor { scenario, fake ->
        lateinit var editor: NoteEditorViewModel
        scenario.onActivity { activity ->
            editor = ViewModelProvider(activity)[NoteEditorViewModel::class.java]
            val heading = activity.findViewById<TextView>(R.id.locationHeading)
            assertEquals(activity.getString(R.string.location_heading), heading.text)
            assertTrue(ViewCompat.isAccessibilityHeading(heading))
            val action = activity.findViewById<Button>(R.id.locationRequest)
            assertEquals(activity.getString(R.string.location_add), action.text)
            assertEquals(0, fake.requests)
            activity.findViewById<EditText>(R.id.editTextTitulo).setText("Synthetic location draft")
            action.performClick()
        }
        runBlocking { withTimeout(5_000) { fake.starts.receive() } }
        scenario.recreate()
        scenario.onActivity { activity ->
            assertSame(editor, ViewModelProvider(activity)[NoteEditorViewModel::class.java])
            assertEquals(1, fake.requests)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.locationCancel).visibility)
            assertEquals(activity.getString(R.string.location_acquiring),
                activity.findViewById<TextView>(R.id.locationStatus).text)
            assertFalse(activity.findViewById<View>(R.id.buttonGuardar).isEnabled)
            assertFalse(activity.findViewById<View>(R.id.buttonGallery).isEnabled)
            assertEquals("Synthetic location draft", activity.findViewById<EditText>(R.id.editTextTitulo).text.toString())
        }
        fake.result.complete(LocationAcquisitionResult.Success(
            NoteLocation(52.123456, 21.987654), 300f, 20, LocationPermissionState.APPROXIMATE
        ))
        runBlocking { withTimeout(5_000) { editor.state.first { it.location.operation == null } } }
        scenario.recreate()
        scenario.onActivity { activity ->
            assertEquals(1, fake.requests)
            assertEquals(activity.getString(R.string.location_replace),
                activity.findViewById<Button>(R.id.locationRequest).text)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.locationRemove).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.locationUndo).visibility)
            assertEquals(activity.getString(R.string.location_pending_save),
                activity.findViewById<TextView>(R.id.locationStatus).text)
            assertTrue(activity.findViewById<TextView>(R.id.locationAccuracy).text.contains(
                activity.getString(R.string.location_approximate)
            ))
            assertEquals(activity.getString(R.string.location_coordinates_approximate, 52.123456, 21.987654),
                activity.findViewById<TextView>(R.id.locationDetails).text)
            assertTrue(activity.findViewById<View>(R.id.buttonGuardar).isEnabled)
            activity.findViewById<View>(R.id.locationRemove).performClick()
            assertFalse(editor.hasUnsavedChanges("", ""))
        }
    }

    @Test
    fun backgroundCancelsLocationAndLeavingDuringARequestIsSafe() = withLocationEditor { scenario, fake ->
        scenario.onActivity { it.findViewById<View>(R.id.locationRequest).performClick() }
        runBlocking { withTimeout(5_000) { fake.starts.receive() } }
        scenario.moveToState(Lifecycle.State.CREATED)
        runBlocking { withTimeout(5_000) { fake.cancelled.receive() } }
        scenario.moveToState(Lifecycle.State.RESUMED)
        scenario.onActivity { activity ->
            assertEquals(1, fake.requests)
            assertTrue(activity.findViewById<View>(R.id.buttonGuardar).isEnabled)
            assertEquals(activity.getString(R.string.location_cancelled),
                activity.findViewById<TextView>(R.id.locationFeedback).text)
            activity.findViewById<View>(R.id.locationRequest).performClick()
        }
        runBlocking { withTimeout(5_000) { fake.starts.receive() } }
        val destroyed = observeEditorDestruction(scenario)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        runBlocking {
            withTimeout(5_000) {
                fake.cancelled.receive()
                destroyed.await()
            }
        }
    }

    @Test
    fun locationOnlyExitPromptsAndCancellingDiscardPreservesTheDraft() = withLocationEditor { scenario, fake ->
        fake.result.complete(LocationAcquisitionResult.Success(
            NoteLocation(0.0, 0.0), null, 0, LocationPermissionState.APPROXIMATE
        ))
        lateinit var editor: NoteEditorViewModel
        scenario.onActivity { activity ->
            editor = ViewModelProvider(activity)[NoteEditorViewModel::class.java]
            activity.findViewById<View>(R.id.locationRequest).performClick()
        }
        runBlocking { withTimeout(5_000) { editor.state.first { it.effectiveLocation != null } } }
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        onView(withText(R.string.attachment_discard_confirmation)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
        assertTrue(editor.hasUnsavedChanges("", ""))
        assertEquals(NoteLocation(0.0, 0.0), editor.state.value.effectiveLocation)
        assertNull(editor.state.value.note)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        val destroyed = observeEditorDestruction(scenario)
        onView(withText(R.string.attachment_discard)).inRoot(isDialog()).perform(click())
        runBlocking { withTimeout(5_000) { destroyed.await() } }
    }

    @Test
    fun sameAccountSessionReplacementClosesTheEditorAndCancelsLocation() = withLocationEditor { scenario, fake ->
        scenario.onActivity { it.findViewById<View>(R.id.locationRequest).performClick() }
        runBlocking { withTimeout(5_000) { fake.starts.receive() } }
        val destroyed = observeEditorDestruction(scenario)
        scenario.onActivity { activity ->
            SessionManager(activity.applicationContext).saveToken("synthetic-local-only")
        }
        runBlocking {
            withTimeout(5_000) {
                fake.cancelled.receive()
                destroyed.await()
            }
        }
    }

    @Test
    fun permissionLauncherKeepsOneRequestAcrossRecreationAndRechecksTheLiveGrant() {
        var requestCode = -1
        var requests = 0
        var permissions = emptyArray<String>()
        val delegate = object : ActivityCompat.PermissionCompatDelegate {
            override fun requestPermissions(activity: Activity, requested: Array<String>, code: Int): Boolean {
                requests++
                requestCode = code
                permissions = requested
                return true
            }

            override fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?) = false
        }
        val platformContract = ActivityResultContracts.RequestMultiplePermissions()
        val testContract = object : ActivityResultContract<Array<String>, Map<String, Boolean>>() {
            // Keep the registry and permission delegate active when the installer pre-grants permissions.
            override fun createIntent(context: Context, input: Array<String>): Intent =
                platformContract.createIntent(context, input)

            override fun parseResult(resultCode: Int, intent: Intent?): Map<String, Boolean> =
                platformContract.parseResult(resultCode, intent)
        }
        try {
            onMain {
                ActivityCompat.setPermissionCompatDelegate(delegate)
                NoteEditActivity.locationPermissionContractForTest = testContract
            }
            withLocationEditor(permission = LocationPermissionState.NONE) { scenario, fake ->
                lateinit var editor: NoteEditorViewModel
                scenario.onActivity { activity ->
                    editor = ViewModelProvider(activity)[NoteEditorViewModel::class.java]
                    assertEquals(0, requests)
                    activity.findViewById<View>(R.id.locationRequest).performClick()
                    assertEquals(1, requests)
                    assertArrayEquals(LocationPermissionState.foregroundPermissions(), permissions)
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    assertEquals(1, requests)
                    assertEquals(0, fake.requests)
                    assertSame(editor, ViewModelProvider(activity)[NoteEditorViewModel::class.java])
                    assertEquals(EditorLocationOperation.PERMISSION, editor.state.value.location.operation)
                    activity.onRequestPermissionsResult(requestCode, permissions, IntArray(permissions.size) { PackageManager.PERMISSION_DENIED })
                    assertEquals(EditorLocationFeedback.PERMISSION_DENIED, editor.state.value.location.feedback)
                    assertEquals(0, fake.requests)
                }
                scenario.onActivity { activity ->
                    assertEquals(activity.getString(R.string.location_permission_denied),
                        activity.findViewById<TextView>(R.id.locationFeedback).text)
                    assertTrue(activity.findViewById<View>(R.id.buttonGuardar).isEnabled)
                    activity.findViewById<View>(R.id.locationRequest).performClick()
                    assertEquals(2, requests)
                    fake.permission = LocationPermissionState.APPROXIMATE
                    // The callback map is stale. The editor must use the current permission.
                    activity.onRequestPermissionsResult(requestCode, permissions, IntArray(permissions.size) { PackageManager.PERMISSION_DENIED })
                }
                runBlocking { withTimeout(5_000) { fake.starts.receive() } }
                assertEquals(1, fake.requests)
            }
        } finally {
            onMain {
                NoteEditActivity.locationPermissionContractForTest = null
                ActivityCompat.setPermissionCompatDelegate(null)
            }
        }
    }

    private fun observeEditorDestruction(scenario: ActivityScenario<NoteEditActivity>): CompletableDeferred<Unit> {
        val destroyed = CompletableDeferred<Unit>()
        scenario.onActivity { activity ->
            activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    destroyed.complete(Unit)
                }
            })
        }
        return destroyed
    }

    @Test
    fun addressLookupAndStagedAddressSurviveRecreationWithoutDuplicateWork() {
        val lookup = EditorTestAddressResolver()
        withLocationEditor(resolver = lookup) { scenario, fake ->
            lateinit var editor: NoteEditorViewModel
            val point = NoteLocation(52.123456, 21.987654)
            scenario.onActivity { activity ->
                editor = ViewModelProvider(activity)[NoteEditorViewModel::class.java]
                assertEquals(View.GONE, activity.findViewById<View>(R.id.locationOpenMaps).visibility)
                assertEquals(0, lookup.calls)
                activity.findViewById<View>(R.id.locationRequest).performClick()
            }
            fake.result.complete(LocationAcquisitionResult.Success(point, 300f, 20, LocationPermissionState.APPROXIMATE))
            val pending = lookup.next()
            scenario.recreate()
            scenario.onActivity { activity ->
                assertSame(editor, ViewModelProvider(activity)[NoteEditorViewModel::class.java])
                assertEquals(1, fake.requests)
                assertEquals(1, lookup.calls)
                assertEquals(AddressDetail.AREA, pending.detail)
                assertEquals(point, pending.location)
                assertEquals(activity.getString(R.string.address_finding),
                    activity.findViewById<TextView>(R.id.locationAddressStatus).text)
                assertEquals(activity.getString(R.string.address_cancel),
                    activity.findViewById<Button>(R.id.locationFindAddress).text)
                assertTrue(activity.findViewById<View>(R.id.buttonGuardar).isEnabled)
                assertTrue(activity.findViewById<View>(R.id.locationOpenMaps).isEnabled)
            }

            val address = "São João, Łódź, Polska"
            pending.result.complete(AddressResolutionResult.Resolved(address))
            runBlocking { withTimeout(5_000) { editor.state.first { it.effectiveLocation?.address == address } } }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(1, lookup.calls)
                assertEquals(address, activity.findViewById<TextView>(R.id.locationAddress).text)
                activity.findViewById<View>(R.id.locationRemove).performClick()
                assertFalse(editor.hasUnsavedChanges("", ""))
            }
            scenario.onActivity { activity ->
                assertEquals(View.GONE, activity.findViewById<View>(R.id.locationOpenMaps).visibility)
            }
        }
    }

    @Test
    fun retryAndMapLaunchAreExplicitAndReturnKeepsTheDraft() {
        val lookup = EditorTestAddressResolver()
        val intents = mutableListOf<Intent>()
        withLocationEditor(resolver = lookup, mapLaunch = { intents += it }) { scenario, fake ->
            val point = NoteLocation(-38.712345678, -9.123456789)
            lateinit var editor: NoteEditorViewModel
            scenario.onActivity { activity ->
                editor = ViewModelProvider(activity)[NoteEditorViewModel::class.java]
                activity.findViewById<EditText>(R.id.editTextTitulo).setText("Synthetic map draft")
                activity.findViewById<View>(R.id.locationRequest).performClick()
            }
            fake.result.complete(LocationAcquisitionResult.Success(point, null, 0, LocationPermissionState.APPROXIMATE))
            lookup.next().result.complete(AddressResolutionResult.NoUsableAddress)
            runBlocking {
                withTimeout(5_000) { editor.state.first { it.location.addressLookup == EditorAddressLookup.UNAVAILABLE } }
            }
            scenario.onActivity { activity ->
                assertEquals(activity.getString(R.string.address_unavailable),
                    activity.findViewById<TextView>(R.id.locationAddressStatus).text)
                val find = activity.findViewById<Button>(R.id.locationFindAddress)
                assertEquals(activity.getString(R.string.address_retry), find.text)
                assertTrue(intents.isEmpty())
                find.performClick()
            }
            val retry = lookup.next()
            assertEquals(point, retry.location)
            scenario.onActivity { activity -> activity.findViewById<View>(R.id.locationOpenMaps).performClick() }
            runBlocking { withTimeout(5_000) { lookup.cancelled.receive() } }
            assertEquals("geo:0,0?q=-38.712345678,-9.123456789", intents.single().dataString)
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(1, intents.size)
                assertEquals(2, lookup.calls)
                assertEquals(1, fake.requests)
                assertEquals(point, editor.state.value.effectiveLocation)
                assertEquals("Synthetic map draft", activity.findViewById<EditText>(R.id.editTextTitulo).text.toString())
                assertEquals(NoteLocationChange.Replaced(point), editor.state.value.location.change)
                assertNull(editor.state.value.note)
            }
        }
    }

    @Test
    fun sameAccountSessionReplacementCancelsAddressLookupAndPreventsMapLaunch() {
        val lookup = EditorTestAddressResolver()
        val intents = mutableListOf<Intent>()
        withLocationEditor(resolver = lookup, mapLaunch = { intents += it }) { scenario, fake ->
            scenario.onActivity { activity -> activity.findViewById<View>(R.id.locationRequest).performClick() }
            fake.result.complete(LocationAcquisitionResult.Success(
                NoteLocation(0.0, 0.0), null, 0, LocationPermissionState.APPROXIMATE
            ))
            lookup.next()
            val destroyed = observeEditorDestruction(scenario)
            scenario.onActivity { activity ->
                SessionManager(activity.applicationContext).saveToken("synthetic-local-only")
                activity.findViewById<View>(R.id.locationOpenMaps).performClick()
            }
            runBlocking {
                withTimeout(5_000) {
                    lookup.cancelled.receive()
                    destroyed.await()
                }
            }
            assertTrue(intents.isEmpty())
        }
    }

    private class EditorTestAddressResolver : LocationAddressResolver {
        data class Request(
            val location: NoteLocation,
            val detail: AddressDetail,
            val result: CompletableDeferred<AddressResolutionResult> = CompletableDeferred()
        )

        private val started = Channel<Request>(Channel.UNLIMITED)
        val cancelled = Channel<Unit>(Channel.UNLIMITED)
        var calls = 0
            private set

        override suspend fun resolve(location: NoteLocation, detail: AddressDetail): AddressResolutionResult {
            calls++
            val request = Request(location, detail)
            started.send(request)
            try {
                return request.result.await()
            } catch (error: CancellationException) {
                cancelled.trySend(Unit)
                throw error
            }
        }

        fun next(): Request = runBlocking { withTimeout(5_000) { started.receive() } }
    }

    private fun withLocationEditor(
        permission: LocationPermissionState = LocationPermissionState.APPROXIMATE,
        resolver: LocationAddressResolver? = null,
        mapLaunch: ((Intent) -> Unit)? = null,
        block: (ActivityScenario<NoteEditActivity>, EditorTestLocationProvider) -> Unit
    ) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val session = SessionManager(app)
        check(session.getToken() == null && session.getUserEmail() == null)
        val fake = EditorTestLocationProvider(permission)
        try {
            NoteEditActivity.locationAccessForTest = EditorLocationAccess(fake) { fake.permission }
            NoteEditActivity.addressResolverForTest = resolver
            NoteEditActivity.mapLaunchForTest = mapLaunch
            session.saveUserEmail("location-editor@example.invalid")
            session.saveToken("synthetic-local-only")
            ActivityScenario.launch(NoteEditActivity::class.java).use { block(it, fake) }
        } finally {
            NoteEditActivity.locationAccessForTest = null
            NoteEditActivity.addressResolverForTest = null
            NoteEditActivity.mapLaunchForTest = null
            session.clearSession()
        }
    }

    private class EditorTestLocationProvider(var permission: LocationPermissionState) : DeviceLocationProvider {
        var requests = 0
            private set
        val starts = Channel<Unit>(Channel.UNLIMITED)
        val cancelled = Channel<Unit>(Channel.UNLIMITED)
        val result = CompletableDeferred<LocationAcquisitionResult>()

        override suspend fun acquire(): LocationAcquisitionResult {
            requests++
            starts.send(Unit)
            try {
                return result.await()
            } catch (error: CancellationException) {
                cancelled.trySend(Unit)
                throw error
            }
        }
    }

    @Test
    fun saveAndAttachmentControlsFitPortraitLandscapeAndKeyboardViewports() = onMain {
        verifyViewport(320, 740, 0)
        verifyViewport(390, 740, 0)
        verifyViewport(320, 740, 300)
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

    private fun verifyViewport(widthDp: Int, heightDp: Int, keyboardDp: Int, fontScale: Float = 1f) {
        val inflater = inflater(fontScale)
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
            if (fontScale > 1f && it == 0) {
                tile.findViewById<TextView>(R.id.attachmentItemState).apply {
                    visibility = View.VISIBLE
                    setText(R.string.attachment_state_pending)
                }
            }
            strip.addView(tile)
        }

        val address = root.findViewById<TextView>(R.id.locationAddress).apply {
            visibility = View.VISIBLE
            text = "São João, Łódź, Polska, ".repeat(14)
        }
        val openMaps = root.findViewById<TextView>(R.id.locationOpenMaps).apply { visibility = View.VISIBLE }
        val retryAddress = root.findViewById<TextView>(R.id.locationFindAddress).apply {
            visibility = View.VISIBLE
            setText(R.string.address_retry)
        }
        val delete = root.findViewById<View>(R.id.buttonEliminar).apply { visibility = View.VISIBLE }

        root.measure(
            View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(heightDp), View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, dp(widthDp), dp(heightDp))
        val verticalPadding = dp(if (keyboardDp > 0) 4 else 16)
        assertEquals(maxOf(keyboard, dp(24)) + verticalPadding, root.paddingBottom)

        val camera = root.findViewById<View>(R.id.buttonCamera)
        val gallery = root.findViewById<View>(R.id.buttonGallery)
        assertTrue(camera.width >= dp(48) && gallery.width >= dp(48))
        assertTrue(camera.right <= gallery.left)
        assertEquals(camera.width, gallery.width)
        val back = root.findViewById<View>(R.id.buttonBack)
        for (action in listOf(back, delete)) {
            assertTrue(action.width >= dp(48) && action.height >= dp(48))
            assertTrue(!action.contentDescription.isNullOrBlank())
            val colours = checkNotNull((action as MaterialButton).strokeColor)
            val focus = intArrayOf(android.R.attr.state_enabled, android.R.attr.state_focused)
            assertEquals(ContextCompat.getColor(root.context, R.color.quicknote_green_action),
                colours.getColorForState(focus, colours.defaultColor))
        }
        assertTrue(back.right <= delete.left)
        for (action in listOf(camera as TextView, gallery as TextView, retryAddress, openMaps)) {
            assertTrue(action.layout.lineCount > 0)
            for (line in 0 until action.layout.lineCount) {
                assertEquals(0, action.layout.getEllipsisCount(line))
            }
        }

        val save = root.findViewById<View>(R.id.buttonGuardar)
        val saveBounds = Rect(0, 0, save.width, save.height)
        (root as android.view.ViewGroup).offsetDescendantRectToMyCoords(save, saveBounds)
        assertTrue(save.height >= dp(48))
        assertTrue(saveBounds.bottom <= root.height - root.paddingBottom)

        val microphone = root.findViewById<View>(R.id.buttonDitado)
        val language = root.findViewById<TextView>(R.id.buttonDictationLanguage).also {
            it.text = root.context.getString(R.string.dictation_language_short, "EN")
        }
        root.measure(
            View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(heightDp), View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, dp(widthDp), dp(heightDp))
        assertTrue(microphone.right <= language.left && language.right <= save.left)
        for (action in listOf(microphone, language, save)) {
            val bounds = Rect(0, 0, action.width, action.height)
            (root as android.view.ViewGroup).offsetDescendantRectToMyCoords(action, bounds)
            assertTrue(action.width >= dp(48) && action.height >= dp(48))
            assertTrue(bounds.left >= root.paddingLeft && bounds.right <= root.width - root.paddingRight)
            assertTrue(bounds.top >= root.paddingTop && bounds.bottom <= root.height - root.paddingBottom)
        }
        assertEquals(0, language.layout.getEllipsisCount(0))

        val vertical = root.findViewById<NestedScrollView>(R.id.layoutConteudoContainer)
        assertTrue(vertical.height > 0)
        val location = root.findViewById<View>(R.id.locationRequest)
        val locationBounds = Rect(0, 0, location.width, location.height)
        vertical.offsetDescendantRectToMyCoords(location, locationBounds)
        vertical.scrollTo(0, locationBounds.top)
        assertTrue(location.width >= dp(48) && location.height >= dp(48))
        val locationPosition = IntArray(2).also(location::getLocationInWindow)
        val scrollPosition = IntArray(2).also(vertical::getLocationInWindow)
        assertTrue(locationPosition[1] >= scrollPosition[1])
        assertTrue(locationPosition[1] + location.height <= scrollPosition[1] + vertical.height)
        assertTrue(address.lineCount > 1)
        assertTrue(openMaps.width >= dp(48) && openMaps.height >= dp(48))
        val mapBounds = Rect(0, 0, openMaps.width, openMaps.height)
        vertical.offsetDescendantRectToMyCoords(openMaps, mapBounds)
        vertical.scrollTo(0, mapBounds.top)
        val mapPosition = IntArray(2).also(openMaps::getLocationInWindow)
        assertTrue(mapPosition[1] >= scrollPosition[1])
        assertTrue(mapPosition[1] + openMaps.height <= scrollPosition[1] + vertical.height)
        if (fontScale > 1f) {
            val stateLabel = strip.getChildAt(0).findViewById<TextView>(R.id.attachmentItemState)
            assertEquals(stateLabel.length(), stateLabel.layout.getLineEnd(stateLabel.lineCount - 1))
            assertTrue(stateLabel.height >= stateLabel.layout.height)
        }
        horizontal.scrollTo(strip.width, 0)
        assertTrue(horizontal.scrollX > 0)
        val retry = strip.getChildAt(9).findViewById<TextView>(R.id.attachmentItemRetry)
        val retryBounds = Rect(0, 0, retry.width, retry.height)
        vertical.offsetDescendantRectToMyCoords(retry, retryBounds)
        vertical.scrollTo(0, retryBounds.top)
        assertTrue(retry.width >= dp(48) && retry.height >= dp(48))
        assertEquals(root.context.getString(R.string.attachment_retry), retry.text)
        assertEquals(0, retry.layout.getEllipsisCount(retry.layout.lineCount - 1))
        val retryPosition = IntArray(2).also(retry::getLocationInWindow)
        val viewportPosition = IntArray(2).also(vertical::getLocationInWindow)
        val top = retryPosition[1] - viewportPosition[1]
        assertTrue("Retry starts at $top for ${widthDp}x$heightDp with IME $keyboardDp", top >= 0)
        assertTrue("Retry is ${retry.height}px tall at $top in a ${vertical.height}px viewport",
            top + retry.height <= vertical.height)
    }


    @Test
    fun editorExposesWritingHintsHeadingsAndKeyboardFocus() = withLocationEditor { scenario, _ ->
        scenario.onActivity { activity ->
            assertFalse(activity.findViewById<EditText>(R.id.editTextTitulo).hasFocus())
            assertFalse(activity.findViewById<EditText>(R.id.editTextConteudo).hasFocus())
            for ((id, hint) in listOf(
                R.id.editTextTitulo to R.string.note_title_hint,
                R.id.editTextConteudo to R.string.note_content_hint
            )) {
                val field = activity.findViewById<EditText>(id)
                val node = AccessibilityNodeInfoCompat.wrap(field.createAccessibilityNodeInfo())
                assertEquals(activity.getString(hint), node.hintText?.toString())
                assertTrue(node.isEditable)
                assertTrue(field.requestFocus())
                assertTrue(field.background.current is android.graphics.drawable.LayerDrawable)
                field.setText("Editable draft")
                val filled = AccessibilityNodeInfoCompat.wrap(field.createAccessibilityNodeInfo())
                assertEquals(activity.getString(hint), filled.hintText?.toString())
                assertEquals("Editable draft", filled.text.toString())
            }
            for (id in listOf(R.id.textViewEditorTitulo, R.id.locationHeading, R.id.attachmentsHeading)) {
                assertTrue(ViewCompat.isAccessibilityHeading(activity.findViewById(id)))
            }
        }
    }

    @Test
    fun longTitleWrapsWithoutChangingItsInputTypeOrLosingSelection() = withLocationEditor { scenario, _ ->
        val title = "A long title for a field notebook from Lisbon to Łódź. ".repeat(5).trim()
        scenario.onActivity { activity ->
            activity.findViewById<EditText>(R.id.editTextTitulo).apply {
                setText(title)
                requestFocus()
                setSelection(5, 12)
            }
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        scenario.onActivity { activity ->
            val field = activity.findViewById<EditText>(R.id.editTextTitulo)
            assertTrue(field.lineCount > 1)
            assertEquals(0, field.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        }
        scenario.recreate()
        scenario.onActivity { activity ->
            val field = activity.findViewById<EditText>(R.id.editTextTitulo)
            assertEquals(title, field.text.toString())
            assertEquals(5, field.selectionStart)
            assertEquals(12, field.selectionEnd)
        }
    }

    @Test
    fun supportingSectionsReflowAtTwoHundredPercentFontScale() = onMain {
        verifyViewport(320, 740, 0, fontScale = 2f)
        verifyViewport(320, 740, 300, fontScale = 2f)
        verifyViewport(720, 340, 170, fontScale = 2f)
    }

    @Test
    fun realKeyboardLeavesSaveClickableInPortraitAndLandscape() = withLocationEditor { scenario, _ ->
        for ((request, orientation) in listOf(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to Configuration.ORIENTATION_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to Configuration.ORIENTATION_LANDSCAPE
        )) {
            scenario.onActivity { it.requestedOrientation = request }
            awaitEditorWindow(scenario) {
                it.resources.configuration.orientation == orientation &&
                    it.findViewById<View>(R.id.main).isLaidOut
            }
            scenario.onActivity { activity ->
                val field = activity.findViewById<EditText>(R.id.editTextConteudo)
                assertTrue(field.requestFocus())
                WindowCompat.getInsetsController(activity.window, field).show(WindowInsetsCompat.Type.ime())
            }
            awaitEditorWindow(scenario) { activity ->
                ViewCompat.getRootWindowInsets(activity.findViewById(R.id.main))
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            onView(withId(R.id.buttonGuardar)).check(matches(isCompletelyDisplayed())).perform(click())
            scenario.onActivity { activity ->
                assertEquals(activity.getString(R.string.note_title_required),
                    activity.findViewById<EditText>(R.id.editTextTitulo).error?.toString())
                activity.findViewById<EditText>(R.id.editTextTitulo).error = null
                WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    .hide(WindowInsetsCompat.Type.ime())
            }
        }
    }

    private fun awaitEditorWindow(
        scenario: ActivityScenario<NoteEditActivity>,
        condition: (NoteEditActivity) -> Boolean
    ) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            scenario.onActivity { ready = condition(it) }
            if (ready) return
            SystemClock.sleep(50)
        }
        error("Editor window did not reach the requested configuration")
    }

    private fun inflater(fontScale: Float = 1f): LayoutInflater {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(context.resources.configuration).apply { this.fontScale = fontScale }
        val scaledContext = context.createConfigurationContext(configuration)
        return LayoutInflater.from(ContextThemeWrapper(scaledContext, R.style.Theme_QuickNote))
    }

    private fun onMain(block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var result: Result<Unit>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        checkNotNull(result).getOrThrow()
    }
}
