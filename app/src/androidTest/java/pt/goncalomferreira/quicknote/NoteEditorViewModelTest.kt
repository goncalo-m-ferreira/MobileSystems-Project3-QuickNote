package pt.goncalomferreira.quicknote

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.media.ExifInterface
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Okio
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.attachments.AttachmentProblemKind
import pt.goncalomferreira.quicknote.attachments.GalleryImageSource
import pt.goncalomferreira.quicknote.attachments.GalleryImportFailure
import pt.goncalomferreira.quicknote.attachments.GalleryImportFailureReason
import pt.goncalomferreira.quicknote.attachments.MAX_GALLERY_SOURCE_BYTES
import pt.goncalomferreira.quicknote.attachments.GalleryPickerMode
import pt.goncalomferreira.quicknote.attachments.NoteAttachmentViewModel
import pt.goncalomferreira.quicknote.attachments.downloadAttachmentThumbnail
import pt.goncalomferreira.quicknote.attachments.prepareCameraPhoto
import pt.goncalomferreira.quicknote.data.NoteDao
import pt.goncalomferreira.quicknote.location.AddressDetail
import pt.goncalomferreira.quicknote.location.AddressResolutionResult
import pt.goncalomferreira.quicknote.location.DeviceLocationProvider
import pt.goncalomferreira.quicknote.location.LocationAddressResolver
import pt.goncalomferreira.quicknote.location.LocationAcquisitionResult
import pt.goncalomferreira.quicknote.location.LocationPermissionState
import pt.goncalomferreira.quicknote.model.Note
import pt.goncalomferreira.quicknote.model.NoteLocation
import pt.goncalomferreira.quicknote.model.NoteLocationChange
import pt.goncalomferreira.quicknote.model.cachedLocation
import pt.goncalomferreira.quicknote.model.withLocation
import pt.goncalomferreira.quicknote.network.ApiNote
import pt.goncalomferreira.quicknote.network.ApiPhoto
import pt.goncalomferreira.quicknote.network.ApiService
import pt.goncalomferreira.quicknote.network.MessageResponse
import pt.goncalomferreira.quicknote.network.NoteRequest
import pt.goncalomferreira.quicknote.network.NoteResponse
import pt.goncalomferreira.quicknote.network.PhotoUploadResponse
import pt.goncalomferreira.quicknote.network.PhotosResponse
import retrofit2.Response
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private const val OWNER = "editor-test@example.invalid"
private const val REMOTE_ID = 42L
private const val LOCAL_ID = 13L
private val WARSAW = NoteLocation(52.2297, 21.0122, "Warsaw, Poland")

@RunWith(AndroidJUnit4::class)
class NoteEditorViewModelTest {
    private lateinit var cache: File
    private lateinit var source: File
    private lateinit var api: EditorApi
    private lateinit var dao: EditorDao
    private var signedIn = true
    private var addressResolver: LocationAddressResolver? = null
    private val fix = NoteLocation(52.23, 21.01)
    private var permission = LocationPermissionState.PRECISE
    private var locationCalls = 0
    private var acquireLocation: suspend () -> LocationAcquisitionResult = { error("Unexpected location request") }
    private val events = mutableListOf<String>()
    private val stores = mutableListOf<ViewModelStore>()

    @Before
    fun setup() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        cache = File(app.cacheDir, "editor-test-${UUID.randomUUID()}").apply { mkdir() }
        source = File(cache, "sample.jpg")
        writeJpeg(source, 64, 48)
        api = EditorApi(events)
        dao = EditorDao(events)
    }

    @After
    fun cleanup() = runBlocking {
        withContext(Dispatchers.Main) { stores.forEach { it.clear() } }
        cache.deleteRecursively()
        Unit
    }

    @Test
    fun createdNoteMappingSurvivesRecreationAndPartialSaveRetriesOnlyTheRemainingUpload() = runBlocking {
        val saved = SavedStateHandle()
        val editor = editor(saved)
        editor.attachments.addPendingAttachment(source, "image/jpeg")
        val second = editor.attachments.addPendingAttachment(source, "image/jpeg")
        val reachedUpload = CompletableDeferred<Unit>()
        val resumeUpload = CompletableDeferred<Unit>()
        api.uploadFailure = { number ->
            if (number == 1) {
                reachedUpload.complete(Unit)
                resumeUpload.await()
            }
            if (number == 2) 413 else null
        }
        val save = withContext(Dispatchers.Main) {
            checkNotNull(editor.save("Title", "Content", NoteLocationChange.Replaced(WARSAW)))
        }
        withTimeout(5_000) { reachedUpload.await() }
        assertEquals(Gson().toJsonTree(WARSAW), api.creationJson?.get("location"))
        assertEquals(WARSAW, dao.note?.cachedLocation())
        assertEquals(REMOTE_ID, dao.note?.remoteId)
        assertEquals(REMOTE_ID, saved.get<Long>("remoteId"))
        assertEquals(LOCAL_ID, saved.get<Long>("localId"))
        assertEquals(listOf("create", "insert", "list", "upload"), events)

        val recreated = withContext(Dispatchers.Main) {
            ViewModelProvider(stores.single(), editorFactory(saved, null))[NoteEditorViewModel::class.java]
        }
        assertSame(editor, recreated)
        assertTrue(recreated.state.value.busy)
        assertNull(withContext(Dispatchers.Main) { recreated.save("Title", "Content") })
        resumeUpload.complete(Unit)
        withTimeout(5_000) { save.join() }

        assertNull(recreated.state.value.exit)
        assertEquals(1, recreated.state.value.syncResult?.uploaded)
        assertEquals(AttachmentProblemKind.TOO_LARGE, recreated.state.value.attachmentProblem?.kind)
        assertEquals(second.localId, recreated.attachments.state.value.pendingUploads.single().localId)
        assertTrue(second.file.exists())
        assertEquals(api.refreshedAt, dao.note?.updatedAt)
        assertEquals(WARSAW, dao.note?.cachedLocation())
        assertTrue("get-note" in events)

        api.uploadFailure = null
        withContext(Dispatchers.Main) { checkNotNull(recreated.save("Title", "Content")) }.join()
        assertEquals(EditorExit.SAVED, recreated.state.value.exit)
        assertEquals(1, events.count { it == "create" })
        assertEquals(1, events.count { it == "update" })
        assertEquals(3, events.count { it == "upload" })
        assertEquals(NoteLocationChange.Unchanged, api.lastUpdate?.location)
        assertEquals(WARSAW, dao.note?.cachedLocation())
        assertFalse(second.file.exists())
    }

    @Test
    fun uncertainNoteCreationRemainsBlockedAfterRecreationAndDoesNotReplayTheBody() = runBlocking {
        val saved = SavedStateHandle()
        api.loseCreateResponse = true
        val initial = editor(saved)
        withContext(Dispatchers.Main) { checkNotNull(initial.save("Title", "Content")) }.join()
        assertTrue(initial.state.value.creationUncertain)
        assertFalse(checkNotNull(api.creationJson).has("location"))
        assertNull(dao.note)
        assertEquals(listOf("create"), events)

        val restored = editor(saved)
        assertTrue(restored.state.value.creationUncertain)
        withContext(Dispatchers.Main) { checkNotNull(restored.save("Title", "Content")) }.join()
        assertEquals(EditorNotice.CREATE_UNCERTAIN, restored.state.value.notice)
        assertEquals(listOf("create"), events)
    }

    @Test
    fun oneShotCreationWritesExplicitNullWhenRequested() = runBlocking {
        val editor = editor()
        withContext(Dispatchers.Main) {
            checkNotNull(editor.save("Title", "Content", NoteLocationChange.Removed))
        }.join()
        assertEquals(JsonNull.INSTANCE, api.creationJson?.get("location"))
        assertEquals(EditorExit.SAVED, editor.state.value.exit)
        assertNull(dao.note?.cachedLocation())
    }

    @Test
    fun editorReplacesRemovesAndPreservesLocationAcrossSaves() = runBlocking {
        dao.note = Note(LOCAL_ID, "Title", "Content", remoteId = REMOTE_ID, ownerEmail = OWNER)
            .withLocation(WARSAW)
        api.serverLocation = Gson().toJsonTree(WARSAW)
        val newLocation = NoteLocation(0.0, -180.0)
        val firstEditor = editor(initialLocalId = LOCAL_ID)
        withContext(Dispatchers.Main) {
            checkNotNull(firstEditor.save("Title", "Content", NoteLocationChange.Replaced(newLocation)))
        }.join()
        assertEquals(newLocation, dao.note?.cachedLocation())

        val secondEditor = editor(initialLocalId = LOCAL_ID)
        withContext(Dispatchers.Main) { checkNotNull(secondEditor.save("Title", "Content")) }.join()
        assertEquals(NoteLocationChange.Unchanged, api.lastUpdate?.location)
        assertFalse(checkNotNull(api.updateJson).has("location"))
        assertEquals(newLocation, dao.note?.cachedLocation())

        val thirdEditor = editor(initialLocalId = LOCAL_ID)
        withContext(Dispatchers.Main) {
            checkNotNull(thirdEditor.save("Title", "Content", NoteLocationChange.Removed))
        }.join()
        assertEquals(NoteLocationChange.Removed, api.lastUpdate?.location)
        assertNull(dao.note?.cachedLocation())
    }

    @Test
    fun rejectedSaveAndMalformedResponsePreserveTheCachedLocation() = runBlocking {
        val existing = Note(LOCAL_ID, "Title", "Content", remoteId = REMOTE_ID, ownerEmail = OWNER)
            .withLocation(WARSAW)
        dao.note = existing
        api.updateStatus = 400
        val editor = editor(initialLocalId = LOCAL_ID)
        withContext(Dispatchers.Main) {
            checkNotNull(editor.save("Title", "Content", NoteLocationChange.Removed))
        }.join()
        assertEquals(existing, dao.note)
        assertEquals(EditorNotice.INVALID_NOTE, editor.state.value.notice)

        api.updateStatus = null
        api.serverLocation = JsonParser.parseString("""{"latitude":0}""")
        withContext(Dispatchers.Main) { checkNotNull(editor.save("Title", "Content")) }.join()
        assertEquals(WARSAW, dao.note?.cachedLocation())
    }

    @Test
    fun knownCreationSurvivesRoomInsertFailureAndStillUsesTheSameRemoteId() = runBlocking {
        val saved = SavedStateHandle()
        dao.failInsert = true
        val editor = editor(saved)
        val pending = editor.attachments.addPendingAttachment(source, "image/jpeg")
        withContext(Dispatchers.Main) { checkNotNull(editor.save("Title", "Content")) }.join()
        assertEquals(REMOTE_ID, saved.get<Long>("remoteId"))
        assertNull(editor.state.value.exit)
        assertTrue(pending.file.exists())
        assertFalse(events.contains("upload"))

        dao.failInsert = false
        withContext(Dispatchers.Main) { checkNotNull(editor.save("Title", "Content")) }.join()
        assertEquals(EditorExit.SAVED, editor.state.value.exit)
        assertEquals(1, events.count { it == "create" })
        assertTrue(events.lastIndexOf("insert") < events.indexOf("upload"))
    }

    @Test
    fun rejectsAnotherAccountsCachedNoteWithoutLoadingItsAttachments() = runBlocking {
        dao.note = Note(id = LOCAL_ID, title = "Other", content = "Hidden", remoteId = REMOTE_ID, ownerEmail = "other@example.invalid")
        val editor = editor(initialLocalId = LOCAL_ID)
        assertEquals(EditorExit.MISSING, editor.state.value.exit)
        assertNull(editor.state.value.note)
        assertTrue(events.isEmpty())
    }

    @Test
    fun successfulRefreshClearsRecoveredLimitErrorWithoutDroppingPendingUpload() = runBlocking {
        val editor = editor()
        val pending = editor.attachments.addPendingAttachment(source, "image/jpeg")
        api.uploadFailure = {
            api.photos = (0 until 10).map { ApiPhoto("${9007199254740993L + it}", REMOTE_ID, null, it, api.updatedAt) }
            409
        }
        withContext(Dispatchers.Main) { checkNotNull(editor.save("Title", "Content")) }.join()
        assertEquals(AttachmentProblemKind.LIMIT_REACHED, editor.state.value.attachmentProblem?.kind)
        assertEquals(AttachmentProblemKind.LIMIT_REACHED, editor.attachments.state.value.pendingUploads.single().problem?.kind)

        api.photos = api.photos.dropLast(1)
        withContext(Dispatchers.Main) { checkNotNull(editor.refreshAttachments()) }.join()
        assertNull(editor.state.value.attachmentProblem)
        assertNull(editor.attachments.state.value.pendingUploads.single().problem)
        assertEquals(pending.localId, editor.attachments.state.value.pendingUploads.single().localId)
        assertTrue(pending.file.exists())
        assertEquals(1, events.count { it == "upload" })
    }

    @Test
    fun metadataFailureAndCapacityDisableCaptureWithoutTreatingTheNoteAsEmpty() = runBlocking {
        dao.note = Note(id = LOCAL_ID, title = "Title", content = "Content", remoteId = REMOTE_ID, ownerEmail = OWNER)
        api.listStatus = 404
        val editor = editor(initialLocalId = LOCAL_ID)
        assertEquals(AttachmentProblemKind.NOT_FOUND, editor.attachments.state.value.loadProblem?.kind)
        assertFalse(editor.attachments.state.value.metadataLoaded)
        assertFalse(editor.canAddAttachment())

        api.listStatus = null
        api.photos = (0 until 10).map { ApiPhoto("${9007199254740993L + it}", REMOTE_ID, null, it, api.updatedAt) }
        withContext(Dispatchers.Main) { checkNotNull(editor.refreshAttachments()) }.join()
        assertNull(editor.attachments.state.value.loadProblem)
        assertFalse(editor.canAddAttachment())
        withContext(Dispatchers.Main) { checkNotNull(editor.markForDeletion(api.photos.first().id)) }.join()
        assertTrue(editor.canAddAttachment())
        editor.attachments.addPendingAttachment(source, "image/jpeg")
        withContext(Dispatchers.Main) { checkNotNull(editor.undoDeletion(api.photos.first().id)) }.join()
        assertEquals(EditorNotice.ATTACHMENT_LIMIT, editor.state.value.notice)
        assertEquals(10, editor.attachments.state.value.effectiveCount)
    }

    @Test
    fun cameraUsesDistinctFilesAndCleansUpCancelledAndPreparedCaptures() = runBlocking {
        val saved = SavedStateHandle()
        val editor = editor(saved)
        val cancelled = withContext(Dispatchers.Main) { checkNotNull(editor.beginCapture()) }
        assertEquals(cancelled.name, saved.get<String>("capture"))
        withContext(Dispatchers.Main) { editor.completeCapture(false) }
        assertFalse(cancelled.exists())

        repeat(2) {
            val capture = withContext(Dispatchers.Main) { checkNotNull(editor.beginCapture()) }
            assertNotEquals(cancelled.name, capture.name)
            source.copyTo(capture, overwrite = true)
            withContext(Dispatchers.Main) { editor.completeCapture(true) }
            withTimeout(5_000) { editor.state.first { !it.busy } }
            assertNull(saved.get<String>("capture"))
            assertFalse(capture.exists())
        }
        assertEquals(2, editor.attachments.state.value.pendingUploads.size)
        assertTrue(editor.attachments.state.value.pendingUploads.all { it.file.isFile })
    }

    @Test
    fun streamedThumbnailUsesExactPhotoIdAndClosesItsBody() = runBlocking {
        var closed = false
        val bytes = source.readBytes()
        val payload = Okio.buffer(object : ForwardingSource(Buffer().write(bytes)) {
            override fun close() {
                closed = true
                super.close()
            }
        })
        api.thumbnail = object : ResponseBody() {
            override fun contentType(): MediaType? = MediaType.parse("image/jpeg")
            override fun contentLength(): Long = bytes.size.toLong()
            override fun source(): BufferedSource = payload
        }
        val id = "9223372036854775807"
        val thumbnail = checkNotNull(downloadAttachmentThumbnail(api, "Bearer synthetic", REMOTE_ID, id, cache, 32))
        try {
            assertEquals(32, thumbnail.width)
            assertEquals(24, thumbnail.height)
            assertTrue(closed)
            assertEquals(listOf("thumbnail:$id"), events)
            assertFalse(cache.listFiles()!!.any { it.name.startsWith("note-attachment-image-") })
        } finally {
            thumbnail.recycle()
        }
    }

    @Test
    fun cameraPreparationDownsamplesAndCorrectsExifRotation() {
        val original = File(cache, "large.jpg")
        val output = File(cache, "prepared.jpg")
        writeJpeg(original, 2048, 1024)
        ExifInterface(original.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        prepareCameraPhoto(original, output)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(output.path, bounds)
        assertEquals(512, bounds.outWidth)
        assertEquals(1024, bounds.outHeight)
        assertEquals("image/jpeg", bounds.outMimeType)
        assertTrue(output.length() in 1..5 * 1024 * 1024L)
    }

    @Test
    @Suppress("DEPRECATION")
    fun importsJpegPngAndWebpAndContinuesAfterInvalidAndUnreadableSelections() = runBlocking {
        val editor = editor()
        val png = File(cache, "transparent.png")
        val webp = File(cache, "sample.webp")
        val transparent = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        try {
            png.outputStream().use { assertTrue(transparent.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            webp.outputStream().use { assertTrue(transparent.compress(Bitmap.CompressFormat.WEBP, 80, it)) }
        } finally {
            transparent.recycle()
        }
        var failedStreamClosed = false
        val unreadable = gallerySource("unreadable") {
            object : InputStream() {
                override fun read(): Int = throw IOException("Synthetic read failure")
                override fun close() { failedStreamClosed = true }
            }
        }
        val jpeg = gallerySource("jpeg", source::inputStream)
        val attempted = listOf(
            jpeg,
            gallerySource("invalid") { byteArrayOf(1, 2, 3).inputStream() },
            gallerySource("png", png::inputStream),
            unreadable,
            gallerySource("empty") { byteArrayOf().inputStream() },
            gallerySource("webp", webp::inputStream),
            gallerySource("jpeg") { error("Duplicate source must not be opened") }
        )
        withContext(Dispatchers.Main) { checkNotNull(editor.importGalleryImages(attempted)) }.join()

        val result = checkNotNull(editor.state.value.galleryImportResult)
        assertEquals(3, result.imported)
        assertEquals(1, result.skippedDuplicates)
        assertEquals(0, result.skippedForCapacity)
        assertEquals(listOf(
            GalleryImportFailure(2, GalleryImportFailureReason.INVALID_IMAGE),
            GalleryImportFailure(4, GalleryImportFailureReason.READ_OR_PREPARATION_FAILED),
            GalleryImportFailure(5, GalleryImportFailureReason.INVALID_IMAGE)
        ), result.failures)
        assertTrue(failedStreamClosed)
        val pending = editor.attachments.state.value.pendingUploads
        assertTrue(pending.all { it.mimeType == "image/jpeg" && it.file.length() in 1..5 * 1024 * 1024L })
        assertTrue(png.delete())
        assertTrue(webp.delete())
        for (photo in pending.drop(1)) {
            val bitmap = checkNotNull(BitmapFactory.decodeFile(photo.file.path))
            try {
                assertEquals(Color.WHITE, bitmap.getPixel(10, 10))
            } finally {
                bitmap.recycle()
            }
        }
        assertTrue(events.isEmpty())
        assertNoGalleryScratch()
    }

    @Test
    fun resizesLargeSourceAppliesExifAndReportsOversizeWithoutLosingSuccess() = runBlocking {
        val editor = editor()
        val jpeg = File(cache, "large-source.jpg")
        writeJpeg(jpeg, 2048, 1024)
        ExifInterface(jpeg.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        RandomAccessFile(jpeg, "rw").use { it.setLength(6 * 1024 * 1024L) }
        var bytesRead = 0L
        var oversizeClosed = false
        val oversize = gallerySource("oversize") {
            object : InputStream() {
                override fun read(): Int = 0
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    bytesRead += length
                    return length
                }
                override fun close() { oversizeClosed = true }
            }
        }
        withContext(Dispatchers.Main) {
            checkNotNull(editor.importGalleryImages(listOf(oversize, gallerySource("large", jpeg::inputStream))))
        }.join()

        val result = checkNotNull(editor.state.value.galleryImportResult)
        assertEquals(1, result.imported)
        assertEquals(listOf(GalleryImportFailure(1, GalleryImportFailureReason.SOURCE_TOO_LARGE)), result.failures)
        assertTrue(bytesRead in MAX_GALLERY_SOURCE_BYTES + 1..MAX_GALLERY_SOURCE_BYTES + DEFAULT_BUFFER_SIZE)
        assertTrue(oversizeClosed)
        val staged = editor.attachments.state.value.pendingUploads.single().file
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(staged.path, bounds)
        assertEquals(512, bounds.outWidth)
        assertEquals(1024, bounds.outHeight)
        assertTrue(staged.length() in 1..5 * 1024 * 1024L)
        assertNoGalleryScratch()
    }

    @Test
    fun batchUsesEffectiveCapacityAndReportsUnopenedSelections() = runBlocking {
        dao.note = Note(id = LOCAL_ID, title = "Title", content = "Content", remoteId = REMOTE_ID, ownerEmail = OWNER)
        api.photos = (0 until 10).map { ApiPhoto("${9007199254740993L + it}", REMOTE_ID, null, it, api.updatedAt) }
        val editor = editor(initialLocalId = LOCAL_ID)
        withContext(Dispatchers.Main) { checkNotNull(editor.markForDeletion(api.photos.first().id)) }.join()
        val original = gallerySource("fit", source::inputStream)
        val overflow = gallerySource("overflow") { error("No capacity to open this source") }
        withContext(Dispatchers.Main) {
            checkNotNull(editor.importGalleryImages(listOf(original, overflow, original, overflow)))
        }.join()
        val result = checkNotNull(editor.state.value.galleryImportResult)
        assertEquals(1, result.imported)
        assertEquals(1, result.skippedForCapacity)
        assertEquals(2, result.skippedDuplicates)
        assertEquals(10, editor.attachments.state.value.effectiveCount)
        assertEquals(REMOTE_ID, editor.attachments.state.value.remoteNoteId)
        assertEquals(listOf("list"), events)
        assertNoGalleryScratch()
    }

    @Test
    fun cancellationClosesSourceAndBlocksOverlappingEditorActions() = runBlocking {
        val editor = editor()
        val entered = CompletableDeferred<Unit>()
        var closed = false
        val blocking = gallerySource("blocking") {
            object : InputStream() {
                override fun read(): Int {
                    entered.complete(Unit)
                    Thread.sleep(30_000)
                    return -1
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = read()
                override fun close() { closed = true }
            }
        }
        val job = withContext(Dispatchers.Main) { checkNotNull(editor.importGalleryImages(listOf(blocking))) }
        withTimeout(5_000) { entered.await() }
        withContext(Dispatchers.Main) {
            assertNull(editor.save("Title", "Content"))
            assertNull(editor.beginCapture())
            assertNull(editor.importGalleryImages(listOf(blocking)))
        }
        withTimeout(5_000) { job.cancelAndJoin() }
        assertTrue(closed)
        assertFalse(editor.state.value.busy)
        assertTrue(editor.attachments.state.value.pendingUploads.isEmpty())
        assertNoGalleryScratch()
    }

    @Test
    fun stagingFailureRemovesBothScratchFiles() = runBlocking {
        val editor = withContext(Dispatchers.Main) {
            val badStagingRoot = File(cache, "not-a-directory").apply { writeText("synthetic") }
            NoteEditorViewModel(
                SavedStateHandle(), dao, cache, OWNER, null, { "Bearer synthetic" },
                NoteAttachmentViewModel(api, badStagingRoot, OWNER), api
            )
        }
        withContext(Dispatchers.Main) {
            checkNotNull(editor.importGalleryImages(listOf(gallerySource("jpeg", source::inputStream))))
        }.join()
        val result = checkNotNull(editor.state.value.galleryImportResult)
        assertEquals(listOf(GalleryImportFailure(1, GalleryImportFailureReason.STAGING_FAILED)), result.failures)
        assertTrue(editor.attachments.state.value.pendingUploads.isEmpty())
        assertNoGalleryScratch()
    }

    @Test
    fun pickerWithOneSlotHandlesCancellationFailedLaunchAndASingleResult() = runBlocking {
        val saved = SavedStateHandle()
        val editor = editor(saved)
        repeat(9) { editor.attachments.addPendingAttachment(source, "image/jpeg") }
        val single = ActivityResultContracts.PickVisualMedia()
        val uri = Uri.parse("content://synthetic.gallery/single")
        withContext(Dispatchers.Main) {
            assertEquals(GalleryPickerMode.SINGLE, editor.beginGallerySelection())
            assertEquals("SINGLE", saved.get<String>("galleryPickerMode"))
            assertFalse(editor.canAddAttachment())
            assertNull(editor.beginGallerySelection())
            assertNull(editor.beginCapture())
            assertNull(editor.save("Title", "Content"))
            assertNull(editor.completeGallerySelection(GalleryPickerMode.MULTIPLE, emptyList()))
            assertEquals(GalleryPickerMode.SINGLE, editor.state.value.galleryPickerMode)
            val cancelled = single.parseResult(Activity.RESULT_CANCELED, null)
            assertNull(editor.completeGallerySelection(GalleryPickerMode.SINGLE, listOfNotNull(cancelled).map {
                GalleryImageSource(it, source::inputStream)
            }))
            assertNull(editor.state.value.galleryImportResult)
            assertEquals(9, editor.attachments.state.value.effectiveCount)

            assertEquals(GalleryPickerMode.SINGLE, editor.beginGallerySelection())
            editor.galleryLaunchFailed(GalleryPickerMode.SINGLE)
            assertEquals(EditorNotice.GALLERY_PICKER, editor.state.value.notice)
            assertTrue(editor.canAddAttachment())
            assertEquals(GalleryPickerMode.SINGLE, editor.beginGallerySelection())
        }
        val picked = checkNotNull(single.parseResult(Activity.RESULT_OK, Intent().setData(uri)))
        val sources = listOf(GalleryImageSource(picked, source::inputStream))
        withContext(Dispatchers.Main) { checkNotNull(editor.completeGallerySelection(GalleryPickerMode.SINGLE, sources)) }.join()
        assertEquals(10, editor.attachments.state.value.effectiveCount)
        assertFalse(editor.canAddAttachment())
        withContext(Dispatchers.Main) {
            assertNull(editor.completeGallerySelection(GalleryPickerMode.SINGLE, sources))
            assertEquals(1, editor.consumeGalleryImportResult()?.imported)
            assertNull(editor.consumeGalleryImportResult())
        }
        assertTrue(events.isEmpty())
    }

    @Test
    fun multiplePickerResultsCoexistWithCameraAndReportPartialImport() = runBlocking {
        val editor = editor()
        val capture = withContext(Dispatchers.Main) { checkNotNull(editor.beginCapture()) }
        assertNull(withContext(Dispatchers.Main) { editor.beginGallerySelection() })
        source.copyTo(capture, overwrite = true)
        withContext(Dispatchers.Main) { editor.completeCapture(true) }
        withTimeout(5_000) { editor.state.first { !it.busy } }
        val cameraPhoto = editor.attachments.state.value.pendingUploads.single()
        repeat(7) { editor.attachments.addPendingAttachment(source, "image/jpeg") }
        val uri = (1..4).map { Uri.parse("content://synthetic.gallery/$it") }
        val clip = ClipData.newRawUri("synthetic", uri.first())
        uri.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        val picked = ActivityResultContracts.PickMultipleVisualMedia(10)
            .parseResult(Activity.RESULT_OK, Intent().apply { clipData = clip })
        val selected = picked.map { item ->
            GalleryImageSource(item) {
                when (item) {
                    uri[1] -> byteArrayOf(1).inputStream()
                    uri[3] -> error("The excess source should remain unopened")
                    else -> source.inputStream()
                }
            }
        }
        withContext(Dispatchers.Main) {
            assertEquals(GalleryPickerMode.MULTIPLE, editor.beginGallerySelection())
            checkNotNull(editor.completeGallerySelection(GalleryPickerMode.MULTIPLE, selected))
        }.join()
        val result = checkNotNull(editor.state.value.galleryImportResult)
        assertEquals(2, result.imported)
        assertEquals(1, result.skippedForCapacity)
        assertEquals(listOf(GalleryImportFailure(2, GalleryImportFailureReason.INVALID_IMAGE)), result.failures)
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        val feedback = result.feedback(resources)
        assertTrue(feedback.contains(resources.getQuantityString(R.plurals.gallery_imported, 2, 2)))
        assertTrue(feedback.contains(resources.getString(R.string.gallery_keep_imported)))
        assertTrue(feedback.contains(resources.getString(R.string.gallery_invalid_image)))
        assertEquals(cameraPhoto, editor.attachments.state.value.pendingUploads.first())
        assertEquals(10, editor.attachments.state.value.effectiveCount)
        assertTrue(events.isEmpty())

        withContext(Dispatchers.Main) { checkNotNull(editor.removePending(cameraPhoto.localId)) }.join()
        assertNull(editor.state.value.galleryImportResult)
    }

    @Test
    fun pickerSelectionAndImportSurviveRecreationAndRejectAReplay() = runBlocking {
        val handle = SavedStateHandle()
        val editor = editor(handle)
        val entered = CompletableDeferred<Unit>()
        val proceed = CountDownLatch(1)
        val selected = listOf(gallerySource("slow-picker") {
            entered.complete(Unit)
            check(proceed.await(5, TimeUnit.SECONDS))
            source.inputStream()
        })

        val job = withContext(Dispatchers.Main) {
            assertEquals(GalleryPickerMode.MULTIPLE, editor.beginGallerySelection())
            val recreated = ViewModelProvider(stores.single(), editorFactory(handle, null))[NoteEditorViewModel::class.java]
            assertSame(editor, recreated)
            assertEquals(GalleryPickerMode.MULTIPLE, recreated.state.value.galleryPickerMode)
            checkNotNull(recreated.completeGallerySelection(GalleryPickerMode.MULTIPLE, selected))
        }
        try {
            withTimeout(5_000) { entered.await() }
            withContext(Dispatchers.Main) {
                val rotated = ViewModelProvider(stores.single(), editorFactory(handle, null))[NoteEditorViewModel::class.java]
                assertSame(editor, rotated)
                assertTrue(rotated.state.value.galleryImporting)
                assertNull(rotated.save("Title", "Content"))
                assertNull(rotated.beginCapture())
                assertNull(rotated.completeGallerySelection(GalleryPickerMode.MULTIPLE, selected))
            }
        } finally {
            proceed.countDown()
        }
        withTimeout(5_000) { job.join() }
        assertEquals(1, editor.attachments.state.value.effectiveCount)
        assertFalse(editor.state.value.galleryImporting)
        assertNull(handle.get<String>("galleryPickerMode"))
    }

    @Test
    fun accountChangeDuringPickerImportPreventsStaging() = runBlocking {
        val editor = editor()
        val entered = CompletableDeferred<Unit>()
        val proceed = CountDownLatch(1)
        val selected = listOf(gallerySource("old-account") {
            entered.complete(Unit)
            check(proceed.await(5, TimeUnit.SECONDS))
            source.inputStream()
        })
        val job = withContext(Dispatchers.Main) {
            assertEquals(GalleryPickerMode.MULTIPLE, editor.beginGallerySelection())
            checkNotNull(editor.completeGallerySelection(GalleryPickerMode.MULTIPLE, selected))
        }
        try {
            withTimeout(5_000) { entered.await() }
            withContext(Dispatchers.Main) { signedIn = false }
        } finally {
            proceed.countDown()
        }
        withTimeout(5_000) { job.join() }
        assertTrue(editor.attachments.state.value.pendingUploads.isEmpty())
        assertEquals(GalleryImportFailureReason.SESSION_UNAVAILABLE, editor.state.value.galleryImportResult?.failures?.single()?.reason)
        assertFalse(editor.canAddAttachment())
        assertNoGalleryScratch()
    }

    @Test
    fun viewingExactPendingKeyBlocksRepeatedOpensAndLeavesDraftAndAttachmentsAlone() = runBlocking {
        val editor = editor()
        val first = editor.attachments.addPendingAttachment(source, "image/jpeg")
        val second = editor.attachments.addPendingAttachment(source, "image/jpeg")
        val snapshot = editor.attachments.state.value
        withContext(Dispatchers.Main) {
            assertFalse(editor.beginPhotoViewing("local:missing"))
            assertTrue(editor.beginPhotoViewing("local:${second.localId}"))
            assertFalse(editor.beginPhotoViewing("local:${first.localId}"))
            assertNull(editor.save("Draft title", "Draft body"))
            assertNull(editor.removePending(first.localId))
            assertNull(editor.beginCapture())
            assertNull(editor.beginGallerySelection())
            editor.endPhotoViewing()
            assertTrue(editor.state.value.hasUnsavedText("Draft title", "Draft body"))
            assertTrue(editor.canAddAttachment())
        }
        assertEquals(snapshot, editor.attachments.state.value)
        assertTrue(events.isEmpty())
    }

    @Test
    fun newNoteStagesAnApproximateLocationInMemoryAndRemovingItIsClean() = runBlocking {
        val editor = locationEditor()
        assertNull(editor.state.value.effectiveLocation)
        assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        assertFalse(editor.hasUnsavedChanges("", ""))
        assertEquals(0, locationCalls)

        permission = LocationPermissionState.APPROXIMATE
        acquireLocation = { reading(permission = LocationPermissionState.APPROXIMATE) }
        acquire(editor)

        assertEquals(fix, editor.state.value.effectiveLocation)
        assertNull(editor.state.value.savedLocation)
        assertEquals(NoteLocationChange.Replaced(fix), editor.state.value.location.change)
        assertEquals(EditorLocationReading(LocationPermissionState.APPROXIMATE, 42f, 80),
            editor.state.value.location.reading)
        assertTrue(editor.hasUnsavedChanges("", ""))
        assertNull(dao.note)
        assertTrue(events.isEmpty())
        withContext(Dispatchers.Main) { editor.removeLocation() }
        assertFalse(editor.hasUnsavedChanges("", ""))
        assertNull(editor.state.value.effectiveLocation)
        assertNull(editor.state.value.location.reading)
    }

    @Test
    fun savedAddressIsRestoredByUndoAndFailedReplacementsPreserveBothDraftAndSavedLocation() = runBlocking {
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        assertEquals(WARSAW, editor.state.value.savedLocation)
        assertEquals(WARSAW.address, editor.state.value.effectiveLocation?.address)
        assertNull(editor.state.value.location.reading)
        assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        assertFalse(editor.hasUnsavedChanges("Title", "Content"))
        assertEquals(0, locationCalls)

        acquireLocation = { LocationAcquisitionResult.Timeout }
        acquire(editor)
        assertEquals(WARSAW, editor.state.value.effectiveLocation)
        assertEquals(EditorLocationFeedback.TIMEOUT, editor.state.value.location.feedback)
        assertFalse(editor.hasUnsavedChanges("Title", "Content"))
        withContext(Dispatchers.Main) { editor.removeLocation() }
        assertEquals(NoteLocationChange.Removed, editor.state.value.location.change)
        assertNull(editor.state.value.effectiveLocation)
        assertTrue(editor.hasUnsavedChanges("Title", "Content"))
        withContext(Dispatchers.Main) { editor.undoLocationChange() }
        assertEquals(WARSAW, editor.state.value.effectiveLocation)
        assertFalse(editor.hasUnsavedChanges("Title", "Content"))

        acquireLocation = { reading() }
        acquire(editor)
        assertNull(editor.state.value.effectiveLocation?.address)
        assertEquals(fix, editor.state.value.effectiveLocation)
        acquireLocation = { LocationAcquisitionResult.Unavailable }
        acquire(editor)
        assertEquals(NoteLocationChange.Replaced(fix), editor.state.value.location.change)
        assertEquals(EditorLocationFeedback.UNAVAILABLE, editor.state.value.location.feedback)
        withContext(Dispatchers.Main) { editor.undoLocationChange() }
        assertEquals(WARSAW, editor.state.value.effectiveLocation)
        assertFalse(editor.hasUnsavedChanges("Title", "Content"))
        assertEquals(listOf("list"), events)
    }

    @Test
    fun restoringTheCompleteOriginalLocationIsClean() = runBlocking {
        seedLocatedNote(WARSAW.copy(address = null))
        val editor = locationEditor(LOCAL_ID)
        withContext(Dispatchers.Main) { editor.removeLocation() }
        acquireLocation = { reading(location = WARSAW.copy(address = null)) }
        acquire(editor)
        assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        assertNull(editor.state.value.location.reading)
        assertFalse(editor.hasUnsavedChanges("Title", "Content"))
    }

    @Test
    fun permissionRequestsUseBothGrantsAndCallbacksWaitUntilTheEditorResumes() = runBlocking {
        permission = LocationPermissionState.NONE
        val editor = locationEditor()
        assertEquals(listOf(android.Manifest.permission.ACCESS_COARSE_LOCATION,
            android.Manifest.permission.ACCESS_FINE_LOCATION), LocationPermissionState.foregroundPermissions().toList())
        withContext(Dispatchers.Main) {
            assertFalse(editor.requestLocation(showRationale = true))
            assertEquals(EditorLocationOperation.RATIONALE, editor.state.value.location.operation)
            assertTrue(editor.continueLocationPermission())
            assertFalse(editor.requestLocation())
            editor.onEditorPaused()
            editor.onEditorStopped(changingConfigurations = true)
            permission = LocationPermissionState.APPROXIMATE
            acquireLocation = { reading(permission = LocationPermissionState.APPROXIMATE) }
            editor.onLocationPermissionResult()
            assertEquals(EditorLocationOperation.PERMISSION_RESULT, editor.state.value.location.operation)
            assertEquals(0, locationCalls)
            editor.onEditorResumed()
            editor.onLocationPermissionResult()
        }
        awaitLocationIdle(editor)
        assertEquals(1, locationCalls)
        assertEquals(fix, editor.state.value.effectiveLocation)
    }

    @Test
    fun denialCancellationAndOrphanedCallbacksDoNotStartAcquisition() = runBlocking {
        permission = LocationPermissionState.NONE
        val saved = SavedStateHandle()
        val editor = locationEditor(saved = saved)
        withContext(Dispatchers.Main) {
            assertTrue(editor.requestLocation())
            editor.onLocationPermissionResult()
            assertEquals(EditorLocationFeedback.PERMISSION_DENIED, editor.state.value.location.feedback)
            assertTrue(editor.canInteract())
            assertTrue(editor.requestLocation())
            editor.cancelLocation()
            assertFalse(editor.canRequestLocation())
            permission = LocationPermissionState.PRECISE
            editor.onLocationPermissionResult()
            assertTrue(editor.canRequestLocation())
            assertEquals(EditorLocationFeedback.CANCELLED, editor.state.value.location.feedback)
            permission = LocationPermissionState.NONE
            assertTrue(editor.requestLocation())
        }
        val restored = locationEditor(saved = saved)
        assertNotEquals(editor.locationPermissionKey, restored.locationPermissionKey)
        withContext(Dispatchers.Main) {
            permission = LocationPermissionState.PRECISE
            restored.onLocationPermissionResult()
            assertTrue(restored.canRequestLocation())
            assertNull(restored.state.value.location.operation)
        }
        assertEquals(0, locationCalls)
    }

    @Test
    fun acquisitionFailuresPreservePendingRemovalAndAlwaysReleaseTheLock() = runBlocking {
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        withContext(Dispatchers.Main) { editor.removeLocation() }
        val failures = listOf(
            LocationAcquisitionResult.PermissionRequired to EditorLocationFeedback.PERMISSION_CHANGED,
            LocationAcquisitionResult.LocationDisabled to EditorLocationFeedback.DISABLED,
            LocationAcquisitionResult.PlayServicesUnavailable to EditorLocationFeedback.PLAY_SERVICES,
            LocationAcquisitionResult.Unavailable to EditorLocationFeedback.UNAVAILABLE,
            LocationAcquisitionResult.Timeout to EditorLocationFeedback.TIMEOUT,
            LocationAcquisitionResult.InvalidOrStale to EditorLocationFeedback.INVALID,
            LocationAcquisitionResult.ProviderFailure to EditorLocationFeedback.FAILED
        )
        for ((result, feedback) in failures) {
            acquireLocation = { result }
            acquire(editor)
            assertEquals(feedback, editor.state.value.location.feedback)
            assertEquals(NoteLocationChange.Removed, editor.state.value.location.change)
            assertNull(editor.state.value.effectiveLocation)
            assertTrue(editor.canInteract())
        }
        acquireLocation = { throw IllegalStateException("Synthetic failure") }
        acquire(editor)
        assertEquals(EditorLocationFeedback.FAILED, editor.state.value.location.feedback)
        assertEquals(NoteLocationChange.Removed, editor.state.value.location.change)
        assertTrue(editor.canInteract())
        assertEquals(listOf("list"), events)
    }

    @Test
    fun revocationBeforeDispatchAndDowngradeBeforeDeliveryKeepTheExistingLocation() = runBlocking {
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        withContext(Dispatchers.Main) {
            assertFalse(editor.requestLocation())
            permission = LocationPermissionState.NONE
        }
        awaitLocationIdle(editor)
        assertEquals(0, locationCalls)
        assertEquals(EditorLocationFeedback.PERMISSION_CHANGED, editor.state.value.location.feedback)

        permission = LocationPermissionState.PRECISE
        val pending = CompletableDeferred<LocationAcquisitionResult>()
        acquireLocation = { pending.await() }
        withContext(Dispatchers.Main) { editor.requestLocation() }
        withContext(Dispatchers.Main) { permission = LocationPermissionState.APPROXIMATE }
        pending.complete(reading())
        awaitLocationIdle(editor)
        assertEquals(1, locationCalls)
        assertEquals(WARSAW, editor.state.value.effectiveLocation)
        assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        assertEquals(EditorLocationFeedback.PERMISSION_CHANGED, editor.state.value.location.feedback)
    }

    @Test
    fun cancellationBeforeDispatchAndLateResultsCannotReplaceANewerDraft() = runBlocking {
        val editor = locationEditor()
        val callbacks = Channel<Continuation<LocationAcquisitionResult>>(Channel.UNLIMITED)
        // Deliberately ignore cancellation so obsolete success and failure can still return.
        acquireLocation = { suspendCoroutine { check(callbacks.trySend(it).isSuccess) } }
        withContext(Dispatchers.Main) {
            editor.requestLocation()
            editor.cancelLocation()
        }
        assertEquals(0, locationCalls)
        assertNull(editor.state.value.location.operation)

        withContext(Dispatchers.Main) {
            editor.requestLocation()
            editor.requestLocation()
        }
        val lateSuccess = withTimeout(5_000) { callbacks.receive() }
        withContext(Dispatchers.Main) {
            editor.cancelLocation()
            editor.requestLocation()
        }
        val lateFailure = withTimeout(5_000) { callbacks.receive() }
        withContext(Dispatchers.Main) {
            editor.cancelLocation()
            editor.requestLocation()
        }
        val current = withTimeout(5_000) { callbacks.receive() }
        current.resume(reading())
        awaitLocationIdle(editor)
        lateSuccess.resume(reading(location = NoteLocation(0.0, 0.0)))
        lateFailure.resume(LocationAcquisitionResult.ProviderFailure)
        withContext(Dispatchers.Main) {
            assertEquals(3, locationCalls)
            assertEquals(NoteLocationChange.Replaced(fix), editor.state.value.location.change)
            assertNull(editor.state.value.location.feedback)
            assertNull(editor.state.value.location.operation)
        }
    }

    @Test
    fun backgroundAndViewModelClearCancelTheProviderAndKeepThePreviousIntent() = runBlocking {
        val editor = locationEditor()
        acquireLocation = { reading() }
        acquire(editor)
        val entered = Channel<Unit>(Channel.UNLIMITED)
        val cancelled = Channel<Unit>(Channel.UNLIMITED)
        acquireLocation = {
            entered.send(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.trySend(Unit)
            }
        }
        withContext(Dispatchers.Main) { editor.requestLocation() }
        withTimeout(5_000) { entered.receive() }
        withContext(Dispatchers.Main) {
            editor.onEditorPaused()
            editor.onEditorStopped(changingConfigurations = false)
            editor.onEditorResumed()
        }
        withTimeout(5_000) { cancelled.receive() }
        assertEquals(2, locationCalls)
        assertEquals(NoteLocationChange.Replaced(fix), editor.state.value.location.change)
        assertEquals(EditorLocationFeedback.CANCELLED, editor.state.value.location.feedback)
        withContext(Dispatchers.Main) { editor.requestLocation() }
        withTimeout(5_000) { entered.receive() }
        withContext(Dispatchers.Main) { stores.single().clear() }
        withTimeout(5_000) { cancelled.receive() }
        assertNull(editor.state.value.location.operation)
    }

    @Test
    fun sessionInvalidationDisownsPermissionAndCancelsAcquisitionEvenAfterSameAccountReturns() = runBlocking {
        permission = LocationPermissionState.NONE
        val prompt = locationEditor()
        withContext(Dispatchers.Main) {
            assertTrue(prompt.requestLocation())
            signedIn = false
            assertFalse(prompt.checkSession())
            signedIn = true
            permission = LocationPermissionState.PRECISE
            prompt.onLocationPermissionResult()
            assertFalse(prompt.canInteract())
        }
        assertEquals(0, locationCalls)

        val active = locationEditor()
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        acquireLocation = {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        withContext(Dispatchers.Main) { active.requestLocation() }
        withTimeout(5_000) { entered.await() }
        withContext(Dispatchers.Main) {
            signedIn = false
            assertFalse(active.checkSession())
            signedIn = true
            assertNull(active.save("Title", "Content"))
        }
        withTimeout(5_000) { cancelled.await() }
        assertTrue(active.state.value.sessionInvalidated)
        assertNull(active.state.value.effectiveLocation)
        assertNull(active.state.value.location.operation)
    }

    @Test
    fun permissionAndAcquisitionLockConflictingEditorOperationsUntilCancelled() = runBlocking {
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        val photo = editor.attachments.addPendingAttachment(source, "image/jpeg")
        fun assertLocked() {
            assertFalse(editor.canInteract())
            assertNull(editor.save("Title", "Content"))
            assertNull(editor.deleteNote())
            assertNull(editor.beginCapture())
            assertNull(editor.beginGallerySelection())
            assertNull(editor.importGalleryImages(emptyList<GalleryImageSource>()))
            assertNull(editor.removePending(photo.localId))
            assertNull(editor.markForDeletion("remote"))
            assertNull(editor.undoDeletion("remote"))
            assertNull(editor.refreshAttachments())
            assertNull(editor.approveUploadRetry(photo.localId))
            assertFalse(editor.beginPhotoViewing("local:${photo.localId}"))
            editor.removeLocation()
            assertEquals(WARSAW, editor.state.value.effectiveLocation)
        }
        permission = LocationPermissionState.NONE
        withContext(Dispatchers.Main) {
            assertTrue(editor.requestLocation())
            assertLocked()
            editor.cancelLocation()
            editor.onLocationPermissionResult()
            permission = LocationPermissionState.PRECISE
            editor.requestLocation()
            assertLocked()
            editor.cancelLocation()
            assertTrue(editor.canInteract())
            assertTrue(editor.beginPhotoViewing("local:${photo.localId}"))
            assertFalse(editor.canEditLocation())
            editor.endPhotoViewing()
            editor.removeLocation()
        }
        assertTrue(editor.hasUnsavedChanges("Changed title", "Content"))
        assertTrue(editor.hasUnsavedChanges("Title", "Content"))
        assertEquals(listOf("list"), events)
        assertEquals(0, locationCalls)
    }

    @Test
    fun stagedAddIsSentOnCreateAndAttachmentRetryOmitsTheConfirmedLocation() = runBlocking {
        val saved = SavedStateHandle()
        val editor = locationEditor(saved = saved)
        acquireLocation = { reading() }
        acquire(editor)
        editor.attachments.addPendingAttachment(source, "image/jpeg")
        api.uploadFailure = { 413 }
        assertNull(dao.note)
        assertTrue(events.isEmpty())

        saveDraft(editor)
        val json = checkNotNull(api.creationJson).getAsJsonObject("location")
        assertEquals(fix.latitude, json["latitude"].asDouble, 0.0)
        assertEquals(fix.longitude, json["longitude"].asDouble, 0.0)
        assertEquals(setOf("latitude", "longitude"), json.keySet())
        assertEquals(fix, dao.note?.cachedLocation())
        assertEquals(REMOTE_ID, saved.get<Long>("remoteId"))
        assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        assertNull(editor.state.value.location.reading)
        assertEquals(1, editor.attachments.state.value.pendingUploads.size)

        api.uploadFailure = null
        saveDraft(editor)
        assertEquals(EditorExit.SAVED, editor.state.value.exit)
        assertFalse(checkNotNull(api.updateJson).has("location"))
        assertEquals(1, events.count { it == "create" })
    }

    @Test
    fun stagedReplacementSurvivesRejectedSaveAndAttachmentRefreshFailure() = runBlocking {
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        acquireLocation = { reading() }
        acquire(editor)
        api.updateStatus = 400
        saveDraft(editor)
        assertEquals(NoteLocationChange.Replaced(fix), editor.state.value.location.change)
        assertEquals(WARSAW, dao.note?.cachedLocation())
        assertFalse(checkNotNull(api.updateJson).getAsJsonObject("location").has("address"))

        editor.attachments.addPendingAttachment(source, "image/jpeg")
        api.updateStatus = null
        api.refreshStatus = 503
        saveDraft(editor)
        assertEquals(EditorNotice.CACHE_REFRESH, editor.state.value.notice)
        assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        assertEquals(fix, editor.state.value.savedLocation)
        assertEquals(fix, dao.note?.cachedLocation())
        saveDraft(editor)
        assertFalse(checkNotNull(api.updateJson).has("location"))
    }

    @Test
    fun confirmedReplacementSurvivesMissingOrMalformedAttachmentRefreshLocation() = runBlocking {
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        acquireLocation = { reading() }
        acquire(editor)
        editor.attachments.addPendingAttachment(source, "image/jpeg")
        editor.attachments.addPendingAttachment(source, "image/jpeg")
        api.uploadFailure = { if (it == 2) 413 else null }
        api.refreshLocation = { null }

        saveDraft(editor)
        assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        assertEquals(fix, editor.state.value.savedLocation)
        assertEquals(fix, dao.note?.cachedLocation())
        assertEquals(1, editor.attachments.state.value.pendingUploads.size)

        api.uploadFailure = null
        api.refreshLocation = { JsonParser.parseString("""{"latitude":0}""") }
        saveDraft(editor)
        assertFalse(checkNotNull(api.updateJson).has("location"))
        assertEquals(fix, dao.note?.cachedLocation())
        assertEquals(EditorExit.SAVED, editor.state.value.exit)
    }

    @Test
    fun confirmedRemovalSurvivesDeleteFailureAndMalformedRefresh() = runBlocking {
        seedLocatedNote()
        val photo = ApiPhoto("remote-photo", REMOTE_ID, "image/jpeg", 0, api.updatedAt)
        api.photos = listOf(photo)
        val editor = locationEditor(LOCAL_ID)
        withContext(Dispatchers.Main) {
            editor.removeLocation()
            checkNotNull(editor.markForDeletion(photo.id)).join()
        }
        api.deletionStatus = 503
        saveDraft(editor)
        assertEquals(JsonNull.INSTANCE, checkNotNull(api.updateJson)["location"])
        assertNull(dao.note?.cachedLocation())
        assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        assertEquals(setOf(photo.id), editor.attachments.state.value.pendingDeletions)

        api.deletionStatus = null
        api.refreshLocation = { JsonParser.parseString("""{"latitude":0}""") }
        saveDraft(editor)
        assertFalse(checkNotNull(api.updateJson).has("location"))
        assertNull(dao.note?.cachedLocation())
        assertEquals(EditorExit.SAVED, editor.state.value.exit)
    }

    @Test
    fun missingOrMalformedMutationResponseDoesNotConfirmTheCachedLocation() = runBlocking {
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        acquireLocation = { reading() }
        acquire(editor)
        api.updateLocation = { null }
        saveDraft(editor)
        assertEquals(WARSAW, dao.note?.cachedLocation())
        assertEquals(WARSAW, editor.state.value.savedLocation)
        assertEquals(fix, editor.state.value.effectiveLocation)
        assertTrue(editor.state.value.location.unconfirmedSave)
        assertNull(editor.state.value.exit)

        api.updateLocation = { JsonParser.parseString("""{"latitude":0}""") }
        saveDraft(editor)
        assertEquals(NoteLocationChange.Replaced(fix), editor.state.value.location.change)
        assertTrue(editor.state.value.location.unconfirmedSave)
        assertEquals(WARSAW, dao.note?.cachedLocation())
        api.updateLocation = { it }
        saveDraft(editor)
        assertEquals(fix, dao.note?.cachedLocation())
        assertFalse(editor.state.value.location.unconfirmedSave)
        assertEquals(EditorExit.SAVED, editor.state.value.exit)
    }

    @Test
    fun stagedLocationDoesNotUnlockAnAmbiguousCreationOrReplayItsPost() = runBlocking {
        val editor = locationEditor()
        acquireLocation = { reading() }
        acquire(editor)
        api.loseCreateResponse = true
        saveDraft(editor)
        assertTrue(editor.state.value.creationUncertain)
        assertEquals(NoteLocationChange.Replaced(fix), editor.state.value.location.change)
        withContext(Dispatchers.Main) {
            assertFalse(editor.canEditLocation())
            assertFalse(editor.requestLocation())
            editor.removeLocation()
            editor.undoLocationChange()
        }
        saveDraft(editor)
        assertEquals(NoteLocationChange.Replaced(fix), editor.state.value.location.change)
        assertEquals(1, locationCalls)
        assertEquals(listOf("create"), events)
        assertNull(dao.note)
    }

    @Test
    fun coordinatesStageBeforeLookupAndConfirmedAddressSurvivesAttachmentRetry() = runBlocking {
        val lookup = ControlledAddressLookup()
        addressResolver = lookup
        val editor = locationEditor()
        acquireLocation = { reading() }
        acquire(editor)
        val pending = lookup.next()
        assertEquals(fix, pending.location)
        assertEquals(AddressDetail.STREET, pending.detail)
        assertEquals(fix, editor.state.value.effectiveLocation)
        assertEquals(EditorAddressLookup.FINDING, editor.state.value.location.addressLookup)
        assertTrue(editor.canInteract())
        assertNull(dao.note)
        assertTrue(events.isEmpty())

        val address = "Rua de São João, Łódź"
        pending.reply.resume(AddressResolutionResult.Resolved(address))
        awaitAddressIdle(editor)
        val enriched = fix.copy(address = address)
        assertEquals(enriched, editor.state.value.effectiveLocation)
        assertEquals(NoteLocationChange.Replaced(enriched), editor.state.value.location.change)
        assertEquals(42f, editor.state.value.location.reading?.accuracyMetres)
        assertTrue(events.isEmpty())

        editor.attachments.addPendingAttachment(source, "image/jpeg")
        api.uploadFailure = { 413 }
        saveDraft(editor)
        assertEquals(Gson().toJsonTree(enriched), api.creationJson?.get("location"))
        assertEquals(enriched, editor.state.value.savedLocation)
        assertEquals(enriched, dao.note?.cachedLocation())
        assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        assertEquals(1, editor.attachments.state.value.pendingUploads.size)

        api.uploadFailure = null
        saveDraft(editor)
        assertFalse(checkNotNull(api.updateJson).has("location"))
        assertEquals(enriched, dao.note?.cachedLocation())
        assertEquals(1, events.count { it == "create" })
    }

    @Test
    fun failedLookupAndExplicitRetryUseTheSameCoordinatesAndSaveWithoutAnAddress() = runBlocking {
        val lookup = ControlledAddressLookup()
        addressResolver = lookup
        val editor = locationEditor()
        permission = LocationPermissionState.APPROXIMATE
        acquireLocation = { reading(permission = LocationPermissionState.APPROXIMATE) }
        acquire(editor)
        val failed = lookup.next()
        assertEquals(AddressDetail.AREA, failed.detail)
        failed.reply.resume(AddressResolutionResult.Timeout)
        awaitAddressIdle(editor)
        assertEquals(EditorAddressLookup.UNAVAILABLE, editor.state.value.location.addressLookup)
        assertEquals(fix, editor.state.value.effectiveLocation)

        withContext(Dispatchers.Main) { editor.findAddress() }
        val retry = lookup.next()
        assertEquals(fix, retry.location)
        assertEquals(AddressDetail.AREA, retry.detail)
        retry.reply.resume(AddressResolutionResult.ProviderFailure)
        awaitAddressIdle(editor)
        assertEquals(1, locationCalls)
        saveDraft(editor)
        val json = checkNotNull(api.creationJson).getAsJsonObject("location")
        assertEquals(Gson().toJsonTree(fix), json)
        assertEquals(fix, dao.note?.cachedLocation())
    }

    @Test
    fun savedCoordinateOnlyNoteIsEnrichedExplicitlyWithoutPermissionAndUndoIsClean() = runBlocking {
        val lookup = ControlledAddressLookup()
        addressResolver = lookup
        val bare = WARSAW.copy(address = null)
        seedLocatedNote(bare)
        permission = LocationPermissionState.NONE
        val editor = locationEditor(LOCAL_ID)
        assertFalse(lookup.hasPendingRequest())
        assertFalse(editor.hasUnsavedChanges("Title", "Content"))
        assertEquals(bare, withContext(Dispatchers.Main) { editor.locationForMap() })
        withContext(Dispatchers.Main) { editor.findAddress() }
        val request = lookup.next()
        assertEquals(bare, request.location)
        assertEquals(AddressDetail.AREA, request.detail)
        request.reply.resume(AddressResolutionResult.Resolved("Warszawa, Polska"))
        awaitAddressIdle(editor)
        val enriched = bare.copy(address = "Warszawa, Polska")
        assertTrue(editor.hasUnsavedChanges("Title", "Content"))
        assertEquals(enriched, editor.state.value.effectiveLocation)
        assertEquals(bare, dao.note?.cachedLocation())
        assertEquals(listOf("list"), events)
        withContext(Dispatchers.Main) { editor.undoLocationChange() }
        assertEquals(bare, editor.state.value.effectiveLocation)
        assertFalse(editor.hasUnsavedChanges("Title", "Content"))

        withContext(Dispatchers.Main) { editor.findAddress() }
        lookup.next().reply.resume(AddressResolutionResult.Resolved("Warszawa, Polska"))
        awaitAddressIdle(editor)
        api.updateStatus = 400
        saveDraft(editor)
        assertEquals(enriched, editor.state.value.effectiveLocation)
        assertEquals(bare, dao.note?.cachedLocation())
        assertTrue(editor.hasUnsavedChanges("Title", "Content"))
        api.updateStatus = null
        saveDraft(editor)
        assertEquals(Gson().toJsonTree(enriched), api.updateJson?.get("location"))
        assertEquals(enriched, dao.note?.cachedLocation())
        assertEquals(0, locationCalls)
    }

    @Test
    fun failedExplicitLookupKeepsAddressAndNewAcquisitionCannotCarryItForward() = runBlocking {
        val lookup = ControlledAddressLookup()
        addressResolver = lookup
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        withContext(Dispatchers.Main) { editor.findAddress() }
        lookup.next().reply.resume(AddressResolutionResult.NoUsableAddress)
        awaitAddressIdle(editor)
        assertEquals(WARSAW, editor.state.value.effectiveLocation)
        assertFalse(editor.hasUnsavedChanges("Title", "Content"))

        acquireLocation = { reading().copy(accuracyMetres = 450f) }
        acquire(editor)
        val replacement = lookup.next()
        assertEquals(AddressDetail.AREA, replacement.detail)
        assertEquals(fix, editor.state.value.effectiveLocation)
        replacement.reply.resume(AddressResolutionResult.Resolved("invalid\u0000address"))
        awaitAddressIdle(editor)
        assertEquals(EditorAddressLookup.UNAVAILABLE, editor.state.value.location.addressLookup)
        assertNull(editor.state.value.effectiveLocation?.address)
        withContext(Dispatchers.Main) { editor.undoLocationChange() }
        assertEquals(WARSAW, editor.state.value.effectiveLocation)
        assertEquals(listOf("list"), events)
    }

    @Test
    fun identicalReacquisitionRemovalAndUndoRejectObsoleteAddressResults() = runBlocking {
        val lookup = ControlledAddressLookup()
        addressResolver = lookup
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        acquireLocation = { reading() }
        acquire(editor)
        val first = lookup.next()
        acquire(editor)
        val second = lookup.next()
        assertEquals(first.location, second.location)
        first.reply.resume(AddressResolutionResult.Resolved("Obsolete"))
        withContext(Dispatchers.Main) {
            assertEquals(fix, editor.state.value.effectiveLocation)
            assertEquals(EditorAddressLookup.FINDING, editor.state.value.location.addressLookup)
            editor.removeLocation()
            assertNull(editor.locationForMap())
        }
        second.reply.resume(AddressResolutionResult.Resolved("Removed"))
        withContext(Dispatchers.Main) {
            assertEquals(NoteLocationChange.Removed, editor.state.value.location.change)
            editor.undoLocationChange()
        }
        acquire(editor)
        val third = lookup.next()
        withContext(Dispatchers.Main) { editor.undoLocationChange() }
        third.reply.resume(AddressResolutionResult.Resolved("Reverted"))
        withContext(Dispatchers.Main) {
            assertEquals(WARSAW, editor.state.value.effectiveLocation)
            assertNull(editor.state.value.location.addressLookup)
            assertFalse(editor.hasUnsavedChanges("Title", "Content"))
        }
        assertEquals(listOf("list"), events)
    }

    @Test
    fun saveWhileAddressIsPendingDoesNotWaitOrSendAnotherUpdate() = runBlocking {
        val lookup = ControlledAddressLookup()
        addressResolver = lookup
        seedLocatedNote()
        val editor = locationEditor(LOCAL_ID)
        acquireLocation = { reading() }
        acquire(editor)
        val pending = lookup.next()
        assertEquals(fix, withContext(Dispatchers.Main) { editor.locationForMap() })
        saveDraft(editor)
        assertEquals(EditorExit.SAVED, editor.state.value.exit)
        assertEquals(Gson().toJsonTree(fix), api.updateJson?.get("location"))
        assertEquals(fix, dao.note?.cachedLocation())
        pending.reply.resume(AddressResolutionResult.Resolved("Too late"))
        withContext(Dispatchers.Main) {
            assertEquals(fix, editor.state.value.savedLocation)
            assertEquals(NoteLocationChange.Unchanged, editor.state.value.location.change)
        }
        assertEquals(1, events.count { it == "update" })
    }

    @Test
    fun backgroundSessionChangeAndClearDiscardLateLookupResultsWithoutRestarting() = runBlocking {
        val lookup = ControlledAddressLookup()
        addressResolver = lookup
        val editor = locationEditor()
        acquireLocation = { reading() }
        acquire(editor)
        val background = lookup.next()
        withContext(Dispatchers.Main) {
            editor.onEditorPaused()
            editor.onEditorStopped(changingConfigurations = false)
            editor.onEditorResumed()
        }
        background.reply.resume(AddressResolutionResult.Resolved("Background"))
        withContext(Dispatchers.Main) {
            assertEquals(fix, editor.state.value.effectiveLocation)
            assertFalse(lookup.hasPendingRequest())
            editor.findAddress()
        }
        val switched = lookup.next()
        withContext(Dispatchers.Main) {
            signedIn = false
            assertFalse(editor.checkSession())
            signedIn = true
            assertNull(editor.locationForMap())
        }
        switched.reply.resume(AddressResolutionResult.Resolved("Previous session"))
        val nextEditor = locationEditor()
        acquire(nextEditor)
        val cleared = lookup.next()
        withContext(Dispatchers.Main) { stores.last().clear() }
        cleared.reply.resume(AddressResolutionResult.Resolved("Cleared"))
        withContext(Dispatchers.Main) {
            assertNull(editor.state.value.effectiveLocation)
            assertTrue(editor.state.value.sessionInvalidated)
            assertEquals(fix, nextEditor.state.value.effectiveLocation)
            assertNull(nextEditor.state.value.location.addressLookup)
        }
        assertTrue(events.isEmpty())
    }

    @Test
    fun ambiguousCreationWithAnEnrichedLocationStillBlocksAnotherPost() = runBlocking {
        addressResolver = LocationAddressResolver { _, _ -> AddressResolutionResult.Resolved("Synthetic locality") }
        val editor = locationEditor()
        acquireLocation = { reading() }
        acquire(editor)
        withTimeout(5_000) {
            editor.state.first { it.effectiveLocation == fix.copy(address = "Synthetic locality") }
        }
        api.loseCreateResponse = true
        saveDraft(editor)
        assertTrue(editor.state.value.creationUncertain)
        assertEquals("Synthetic locality", api.creationJson?.getAsJsonObject("location")?.get("address")?.asString)
        saveDraft(editor)
        assertEquals(listOf("create"), events)
    }

    private class ControlledAddressLookup : LocationAddressResolver {
        data class Request(
            val location: NoteLocation,
            val detail: AddressDetail,
            val reply: Continuation<AddressResolutionResult>
        )

        private val requests = Channel<Request>(Channel.UNLIMITED)

        override suspend fun resolve(location: NoteLocation, detail: AddressDetail): AddressResolutionResult =
            // Deliberately allow an obsolete result to arrive after cancellation.
            suspendCoroutine { check(requests.trySend(Request(location, detail, it)).isSuccess) }

        suspend fun next(): Request = withTimeout(5_000) { requests.receive() }

        fun hasPendingRequest(): Boolean = requests.tryReceive().isSuccess
    }

    private suspend fun awaitAddressIdle(editor: NoteEditorViewModel) {
        withTimeout(5_000) { editor.state.first { it.location.addressLookup != EditorAddressLookup.FINDING } }
    }

    private fun seedLocatedNote(location: NoteLocation = WARSAW) {
        dao.note = Note(LOCAL_ID, "Title", "Content", remoteId = REMOTE_ID, ownerEmail = OWNER).withLocation(location)
        api.serverLocation = Gson().toJsonTree(location)
    }

    private suspend fun locationEditor(
        initialLocalId: Long? = null,
        saved: SavedStateHandle = SavedStateHandle()
    ): NoteEditorViewModel = editor(saved, initialLocalId).also {
        withContext(Dispatchers.Main) { it.onEditorResumed() }
    }

    private fun reading(
        location: NoteLocation = fix,
        permission: LocationPermissionState = LocationPermissionState.PRECISE
    ) = LocationAcquisitionResult.Success(location, 42f, 80, permission)

    private suspend fun acquire(editor: NoteEditorViewModel) {
        withContext(Dispatchers.Main) { assertFalse(editor.requestLocation()) }
        awaitLocationIdle(editor)
    }

    private suspend fun awaitLocationIdle(editor: NoteEditorViewModel) {
        withTimeout(5_000) { editor.state.first { it.location.operation == null } }
    }

    private suspend fun saveDraft(editor: NoteEditorViewModel) {
        withTimeout(5_000) {
            withContext(Dispatchers.Main) { checkNotNull(editor.save("Title", "Content")) }.join()
        }
    }

    private fun gallerySource(name: String, open: () -> InputStream?) =
        GalleryImageSource(Uri.parse("content://synthetic.gallery/$name"), open)

    private fun assertNoGalleryScratch() {
        assertFalse(cache.listFiles()!!.any { it.name.startsWith("gallery-") })
    }

    private suspend fun editor(saved: SavedStateHandle = SavedStateHandle(), initialLocalId: Long? = null): NoteEditorViewModel {
        val editor = withContext(Dispatchers.Main) {
            val store = ViewModelStore().also { stores += it }
            ViewModelProvider(store, editorFactory(saved, initialLocalId))[NoteEditorViewModel::class.java]
        }
        withTimeout(5_000) { editor.state.first { !it.busy } }
        return editor
    }

    private fun editorFactory(saved: SavedStateHandle, initialLocalId: Long?) = object : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T = checkNotNull(modelClass.cast(
            NoteEditorViewModel(
                saved, dao, cache, OWNER, initialLocalId, { if (signedIn) "Bearer synthetic" else null },
                NoteAttachmentViewModel(api, cache, OWNER), api,
                EditorLocationAccess(object : DeviceLocationProvider {
                    override suspend fun acquire(): LocationAcquisitionResult {
                        locationCalls++
                        return acquireLocation()
                    }
                }, { permission }),
                addressResolver = addressResolver
            )
        ))
    }

    private fun writeJpeg(file: File, width: Int, height: Int) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it)) }
        } finally {
            bitmap.recycle()
        }
    }
}

private inline fun <reified T> unexpectedCalls(): T = Proxy.newProxyInstance(
    T::class.java.classLoader,
    arrayOf(T::class.java)
) { _, method, _ -> error("Unexpected call: ${method.name}") } as T

private class EditorDao(private val events: MutableList<String>) : NoteDao by unexpectedCalls<NoteDao>() {
    var note: Note? = null
    var failInsert = false
    override suspend fun getById(id: Long): Note? = note?.takeIf { it.id == id }
    override suspend fun getByRemoteId(ownerEmail: String, remoteId: Long): Note? =
        note?.takeIf { it.ownerEmail == ownerEmail && it.remoteId == remoteId }

    override suspend fun storeRemoteNote(note: Note, preserveLocation: Boolean): Note =
        super<NoteDao>.storeRemoteNote(note, preserveLocation)

    override suspend fun insert(note: Note): Long {
        events += "insert"
        if (failInsert) throw IOException("Synthetic Room insert failure")
        this.note = note.copy(id = LOCAL_ID)
        return LOCAL_ID
    }

    override suspend fun update(note: Note) {
        this.note = note
        events += "store"
    }
}

private class EditorApi(private val events: MutableList<String>) : ApiService by unexpectedCalls<ApiService>() {
    var loseCreateResponse = false
    var updateStatus: Int? = null
    var serverLocation: JsonElement? = null
    var creationJson: JsonObject? = null
    var lastUpdate: NoteRequest? = null
    var updateJson: JsonObject? = null
    var updateLocation: (JsonElement?) -> JsonElement? = { it }
    var refreshLocation: (JsonElement?) -> JsonElement? = { it }
    var refreshStatus: Int? = null
    var deletionStatus: Int? = null
    var uploadFailure: (suspend (Int) -> Int?)? = null
    var listStatus: Int? = null
    var photos: List<ApiPhoto> = emptyList()
    var thumbnail: ResponseBody? = null
    var updatedAt = "2026-12-10T00:00:00.000Z"
    val refreshedAt = pt.goncalomferreira.quicknote.network.ApiNoteMapper.parseIsoDate("2026-12-11T00:00:00.000Z")

    override suspend fun createNoteOnce(token: String, request: RequestBody): Response<NoteResponse> {
        events += "create"
        assertTrue(request.isOneShot())
        val sent = Buffer()
        request.writeTo(sent)
        val json = JsonParser.parseString(sent.readUtf8()).asJsonObject
        creationJson = json
        assertEquals("Title", json["title"].asString)
        serverLocation = json["location"]
        assertTrue(runCatching { request.writeTo(Buffer()) }.exceptionOrNull() is IOException)
        if (loseCreateResponse) throw SocketTimeoutException("Synthetic lost create response")
        return Response.success(201, note())
    }

    override suspend fun updateNote(token: String, id: Long, request: NoteRequest): Response<NoteResponse> {
        assertEquals(REMOTE_ID, id)
        events += "update"
        lastUpdate = request
        updateJson = JsonParser.parseString(Gson().toJson(request)).asJsonObject
        updateStatus?.let { return errorResponse(it) }
        when (val change = request.location) {
            NoteLocationChange.Unchanged -> Unit
            NoteLocationChange.Removed -> serverLocation = JsonNull.INSTANCE
            is NoteLocationChange.Replaced -> serverLocation = Gson().toJsonTree(change.location)
        }
        return Response.success(note(updateLocation(serverLocation)))
    }

    override suspend fun getNote(token: String, id: Long): Response<NoteResponse> {
        assertEquals(REMOTE_ID, id)
        events += "get-note"
        updatedAt = "2026-12-11T00:00:00.000Z"
        return refreshStatus?.let { errorResponse(it) } ?: Response.success(note(refreshLocation(serverLocation)))
    }

    override suspend fun getNotePhotos(token: String, id: Long): Response<PhotosResponse> {
        assertEquals(REMOTE_ID, id)
        events += "list"
        return listStatus?.let { errorResponse(it) } ?: Response.success(PhotosResponse(photos))
    }

    override suspend fun uploadNoteAttachment(
        token: String,
        id: Long,
        photo: MultipartBody.Part
    ): Response<PhotoUploadResponse> {
        assertEquals(REMOTE_ID, id)
        events += "upload"
        uploadFailure?.invoke(events.count { it == "upload" })?.let { return errorResponse(it) }
        val savedPhoto = ApiPhoto("${9007199254740993L + photos.size}", REMOTE_ID, "image/jpeg", photos.size, updatedAt)
        photos = photos + savedPhoto
        return Response.success(201, PhotoUploadResponse("Uploaded", savedPhoto))
    }

    override suspend fun getNoteAttachment(token: String, id: Long, photoId: String): Response<ResponseBody> {
        assertEquals(REMOTE_ID, id)
        events += "thumbnail:$photoId"
        return Response.success(checkNotNull(thumbnail))
    }

    override suspend fun deleteNoteAttachment(token: String, id: Long, photoId: String): Response<MessageResponse> {
        assertEquals(REMOTE_ID, id)
        events += "delete-photo"
        deletionStatus?.let { return errorResponse(it) }
        photos = photos.filterNot { it.id == photoId }
        return Response.success(MessageResponse("Deleted"))
    }

    private fun note(location: JsonElement? = serverLocation) = NoteResponse(note = ApiNote(
        id = REMOTE_ID, title = "Title", content = "Content", createdAt = "2026-12-10T00:00:00.000Z",
        updatedAt = updatedAt, location = location
    ))

    private fun <T> errorResponse(status: Int): Response<T> =
        Response.error(status, ResponseBody.create(null, """{"error":"Synthetic error"}"""))
}
