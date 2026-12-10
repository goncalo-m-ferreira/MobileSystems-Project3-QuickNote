package pt.goncalomferreira.quicknote.attachments

import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType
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
import pt.goncalomferreira.quicknote.network.ApiPhoto
import pt.goncalomferreira.quicknote.network.ApiService
import pt.goncalomferreira.quicknote.network.PhotosResponse
import retrofit2.Response
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private const val OWNER = "viewer@example.invalid"
private const val TOKEN = "Bearer synthetic"
private const val NOTE_ID = 42L
private const val BIG_ID = "9223372036854775807"

@RunWith(AndroidJUnit4::class)
class PhotoViewerViewModelTest {
    private lateinit var cache: File
    private lateinit var png: File
    private lateinit var api: ViewerApi
    private lateinit var loader: PhotoViewerImageLoader
    private val stores = mutableListOf<ViewModelStore>()
    private var account: PhotoViewerAccount? = PhotoViewerAccount(OWNER, TOKEN)

    @Before
    fun setUp() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        cache = File(app.cacheDir, "photo-viewer-test-${UUID.randomUUID()}").apply { mkdir() }
        png = imageFile("synthetic.png", 96, 64, Bitmap.CompressFormat.PNG)
        api = ViewerApi()
        loader = PhotoViewerImageLoader(api, cache)
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.Main) { stores.forEach { it.clear() } }
        cache.deleteRecursively()
        Unit
    }

    @Test
    fun collectionFollowsEditorOrderAndKeepsUncertainLocalPhotos() {
        val uncertain = PendingAttachment(
            BIG_ID, png, "image/png", AttachmentProblem(AttachmentProblemKind.UNCERTAIN_UPLOAD)
        )
        val state = AttachmentState(
            remoteNoteId = NOTE_ID,
            remotePhotos = listOf(photo(BIG_ID, 0), photo("2", 1), photo("3", 3), photo("4", 4, NOTE_ID + 1)),
            pendingUploads = listOf(uncertain, PendingAttachment("next", png, "image/png")),
            pendingDeletions = setOf("2")
        )
        assertEquals(
            listOf("remote:$BIG_ID", "remote:3", "local:$BIG_ID", "local:next"),
            state.viewerSources().map { it.key }
        )
    }

    @Test
    fun opensPendingAndRemotePhotosAndStopsAtBoundariesWithoutEditingAttachments() = runBlocking {
        api.photos = listOf(photo(BIG_ID, 0), photo("2", 1))
        val attachments = editor()
        attachments.markForDeletion("2")
        val pending = attachments.addPendingAttachment(png, "image/png")
        val before = attachments.state.value
        val viewer = viewer(attachments)
        val localKey = "local:${pending.localId}"
        val remoteKey = "remote:$BIG_ID"
        val remoteClosed = AtomicBoolean()
        api.download = { Response.success(trackedBody(png.readBytes(), remoteClosed)) }

        withContext(Dispatchers.Main) { viewer.open(localKey) }
        awaitReady(viewer)
        withContext(Dispatchers.Main) {
            assertEquals(2, viewer.state.value.total)
            assertEquals(1, viewer.state.value.index)
            assertEquals(96, viewer.bitmapFor(localKey)?.width)
            assertEquals(64, viewer.bitmapFor(localKey)?.height)
            assertFalse(viewer.state.value.hasNext)
            viewer.next()
            assertEquals(localKey, viewer.state.value.currentKey)
            assertTrue(api.downloads.isEmpty())
            viewer.previous()
        }
        awaitReady(viewer)
        withContext(Dispatchers.Main) {
            assertEquals(remoteKey, viewer.state.value.currentKey)
            assertFalse(viewer.state.value.hasPrevious)
            viewer.previous()
            assertEquals(remoteKey, viewer.state.value.currentKey)
            assertNull(viewer.bitmapFor(localKey))
            assertNotNull(viewer.bitmapFor(remoteKey))
            viewer.close()
            assertEquals(PhotoViewerStatus.Closed, viewer.state.value.status)
            assertNull(viewer.bitmapFor(remoteKey))
        }
        assertEquals(listOf(NOTE_ID to BIG_ID), api.downloads)
        assertTrue(remoteClosed.get())
        assertEquals(before, attachments.state.value)
        assertTrue(pending.file.exists())
        assertArrayEquals(png.readBytes(), pending.file.readBytes())
        assertNoScratch()
    }

    @Test
    fun remoteRetryClosesErrorAndSuccessBodiesAndDisplaysAnExifCorrectedLargeImage() = runBlocking {
        val file = imageFile("large.jpg", 2400, 1200, Bitmap.CompressFormat.JPEG)
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        api.photos = listOf(photo(BIG_ID, 0))
        val failedBodyClosed = AtomicBoolean()
        val imageBodyClosed = AtomicBoolean()
        api.download = {
            if (api.downloads.size == 1) Response.error(503, trackedBody(byteArrayOf(1), failedBodyClosed))
            else Response.success(trackedBody(file.readBytes(), imageBodyClosed))
        }
        val viewer = viewer(editor())
        val key = "remote:$BIG_ID"
        withContext(Dispatchers.Main) { viewer.open(key) }
        assertEquals(PhotoViewerError.DOWNLOAD_FAILED, awaitFailure(viewer))
        assertTrue(failedBodyClosed.get())
        withContext(Dispatchers.Main) { viewer.retry() }
        awaitReady(viewer)
        withContext(Dispatchers.Main) {
            val bitmap = checkNotNull(viewer.bitmapFor(key))
            assertEquals(1024, bitmap.width)
            assertEquals(2048, bitmap.height)
        }
        assertTrue(imageBodyClosed.get())
        assertEquals(listOf(NOTE_ID to BIG_ID, NOTE_ID to BIG_ID), api.downloads)
        assertNoScratch()
    }

    @Test
    fun missingAndInvalidPendingFilesAreReportedWithoutRepairingOrDeletingThem() = runBlocking {
        val missing = File(cache, "absent.jpg")
        val invalid = File(cache, "invalid.jpg").apply { writeText("synthetic invalid image") }
        val expectedBytes = invalid.readBytes()
        assertEquals(
            PhotoViewerImageResult.Failed(PhotoViewerError.MISSING_PHOTO),
            loader.load(PhotoViewerSource.Pending("missing", missing), null, TOKEN)
        )
        assertEquals(
            PhotoViewerImageResult.Failed(PhotoViewerError.INVALID_IMAGE),
            loader.load(PhotoViewerSource.Pending("invalid", invalid), null, TOKEN)
        )
        assertFalse(missing.exists())
        assertArrayEquals(expectedBytes, invalid.readBytes())
        val closed = AtomicBoolean()
        api.download = { Response.success(trackedBody(expectedBytes, closed)) }
        assertEquals(
            PhotoViewerImageResult.Failed(PhotoViewerError.INVALID_IMAGE),
            loader.load(PhotoViewerSource.Remote(BIG_ID), NOTE_ID, TOKEN)
        )
        assertTrue(closed.get())
        assertNoScratch()
    }

    @Test
    fun rapidNavigationCancelsAnObsoleteStreamAndOnlyPublishesTheLatestPhoto() = runBlocking {
        api.photos = listOf(photo("1", 0), photo("2", 1), photo("3", 2))
        val entered = CompletableDeferred<Unit>()
        val obsoleteClosed = AtomicBoolean()
        val currentClosed = AtomicBoolean()
        val bytes = png.readBytes()
        api.download = { id ->
            if (id == "1") {
                Response.success(trackedBody(bytes, obsoleteClosed) {
                    entered.complete(Unit)
                    Thread.sleep(30_000)
                })
            } else {
                Response.success(trackedBody(bytes, currentClosed))
            }
        }
        val viewer = viewer(editor())
        withContext(Dispatchers.Main) { viewer.open("remote:1") }
        withTimeout(5_000) { entered.await() }
        assertTrue(cache.listFiles()!!.any { it.name.startsWith("note-attachment-image-") })
        withContext(Dispatchers.Main) {
            viewer.next()
            viewer.next()
        }
        awaitReady(viewer)
        withContext(Dispatchers.Main) {
            assertEquals("remote:3", viewer.state.value.currentKey)
            assertNull(viewer.bitmapFor("remote:1"))
            assertNull(viewer.bitmapFor("remote:2"))
            assertNotNull(viewer.bitmapFor("remote:3"))
        }
        assertTrue(obsoleteClosed.get())
        assertTrue(currentClosed.get())
        assertEquals(listOf(NOTE_ID to "1", NOTE_ID to "3"), api.downloads)
        assertNoScratch()
    }

    @Test
    fun selectedIdentifierRestoresOnlyForTheOriginalSession() = runBlocking {
        val attachments = editor(null)
        val first = attachments.addPendingAttachment(png, "image/png")
        val second = attachments.addPendingAttachment(png, "image/png")
        val saved = SavedStateHandle()
        val original = viewer(attachments, saved)
        withContext(Dispatchers.Main) {
            original.open("local:${first.localId}")
            original.select("local:${second.localId}")
        }
        awaitReady(original)
        val selected = "local:${second.localId}"
        assertEquals(selected, saved.get<String>("viewerPhotoKey"))

        val restored = viewer(attachments, saved)
        awaitReady(restored)
        assertEquals(selected, restored.state.value.currentKey)
        val unrelated = viewer(editor(null), SavedStateHandle(mapOf(
            "viewerPhotoKey" to selected,
            "viewerSessionId" to attachments.sessionId
        )))
        assertEquals(PhotoViewerError.SESSION_UNAVAILABLE, awaitFailure(unrelated))
        assertNull(unrelated.state.value.currentKey)
        assertTrue(api.downloads.isEmpty())
    }

    @Test
    fun invalidatesCachedImagesOnAccountOrNoteChanges() = runBlocking {
        api.photos = listOf(photo(BIG_ID, 0))
        api.download = { Response.success(trackedBody(png.readBytes(), AtomicBoolean())) }
        val viewer = viewer(editor())
        val key = "remote:$BIG_ID"
        withContext(Dispatchers.Main) { viewer.open(key) }
        awaitReady(viewer)
        withContext(Dispatchers.Main) {
            account = PhotoViewerAccount("other@example.invalid", TOKEN)
            assertNull(viewer.bitmapFor(key))
            viewer.open(key)
        }
        assertEquals(PhotoViewerError.SESSION_UNAVAILABLE, awaitFailure(viewer))
        assertEquals(listOf(NOTE_ID to BIG_ID), api.downloads)

        withContext(Dispatchers.Main) { account = PhotoViewerAccount(OWNER, TOKEN) }
        val newNote = editor(null)
        val pending = newNote.addPendingAttachment(png, "image/png")
        val localViewer = viewer(newNote)
        val localKey = "local:${pending.localId}"
        withContext(Dispatchers.Main) { localViewer.open(localKey) }
        awaitReady(localViewer)
        newNote.bindRemoteNote(NOTE_ID + 1)
        withContext(Dispatchers.Main) { assertNull(localViewer.bitmapFor(localKey)) }
        assertEquals(PhotoViewerError.SESSION_UNAVAILABLE, awaitFailure(localViewer))
        assertTrue(pending.file.exists())
    }

    private suspend fun editor(noteId: Long? = NOTE_ID): NoteAttachmentViewModel {
        val editor = withContext(Dispatchers.Main) {
            obtain { NoteAttachmentViewModel(api, cache, OWNER, noteId) }
        }
        if (noteId != null) assertNull(editor.loadRemoteAttachments(OWNER, TOKEN))
        return editor
    }

    private suspend fun viewer(
        attachments: NoteAttachmentViewModel,
        saved: SavedStateHandle = SavedStateHandle()
    ): PhotoViewerViewModel = withContext(Dispatchers.Main) {
        obtain { PhotoViewerViewModel(saved, attachments, { account }, loader::load) }
    }

    private inline fun <reified T : ViewModel> obtain(crossinline factory: () -> T): T {
        val store = ViewModelStore().also { stores += it }
        return ViewModelProvider(store, object : ViewModelProvider.Factory {
            override fun <M : ViewModel> create(modelClass: Class<M>): M =
                checkNotNull(modelClass.cast(factory()))
        })[T::class.java]
    }

    private suspend fun awaitReady(viewer: PhotoViewerViewModel) = withTimeout(5_000) {
        viewer.state.first { it.status == PhotoViewerStatus.Ready }
    }

    private suspend fun awaitFailure(viewer: PhotoViewerViewModel): PhotoViewerError = withTimeout(5_000) {
        (viewer.state.first { it.status is PhotoViewerStatus.Failed }.status as PhotoViewerStatus.Failed).error
    }

    private fun assertNoScratch() {
        assertFalse(cache.listFiles()!!.any { it.name.startsWith("note-attachment-image-") })
    }

    private fun imageFile(name: String, width: Int, height: Int, format: Bitmap.CompressFormat): File {
        val file = File(cache, name)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.BLUE)
            file.outputStream().use { assertTrue(bitmap.compress(format, 80, it)) }
        } finally {
            bitmap.recycle()
        }
        return file
    }
}

private fun photo(id: String, order: Int, noteId: Long = NOTE_ID) =
    ApiPhoto(id, noteId, null, order, "2026-12-10T00:00:00.000Z")

private fun trackedBody(bytes: ByteArray, closed: AtomicBoolean, beforeRead: () -> Unit = {}): ResponseBody {
    val source = Okio.buffer(object : ForwardingSource(Buffer().write(bytes)) {
        override fun read(sink: Buffer, byteCount: Long): Long {
            beforeRead()
            return super.read(sink, byteCount)
        }

        override fun close() {
            closed.set(true)
            super.close()
        }
    })
    return object : ResponseBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = bytes.size.toLong()
        override fun source(): BufferedSource = source
    }
}

private val rejectUnexpected = Proxy.newProxyInstance(
    ApiService::class.java.classLoader,
    arrayOf(ApiService::class.java)
) { _, method, _ -> error("Unexpected API call: ${method.name}") } as ApiService

private class ViewerApi : ApiService by rejectUnexpected {
    var photos: List<ApiPhoto> = emptyList()
    val downloads = mutableListOf<Pair<Long, String>>()
    var download: (String) -> Response<ResponseBody> = { error("Unexpected download") }

    override suspend fun getNotePhotos(token: String, id: Long): Response<PhotosResponse> {
        assertEquals(TOKEN, token)
        assertEquals(NOTE_ID, id)
        return Response.success(PhotosResponse(photos))
    }

    override suspend fun getNoteAttachment(token: String, id: Long, photoId: String): Response<ResponseBody> {
        assertEquals(TOKEN, token)
        assertEquals(NOTE_ID, id)
        downloads += id to photoId
        return download(photoId)
    }
}
