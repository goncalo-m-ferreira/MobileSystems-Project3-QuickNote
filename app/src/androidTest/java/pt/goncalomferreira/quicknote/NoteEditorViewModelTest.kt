package pt.goncalomferreira.quicknote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.media.ExifInterface
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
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
import pt.goncalomferreira.quicknote.attachments.NoteAttachmentViewModel
import pt.goncalomferreira.quicknote.attachments.downloadAttachmentThumbnail
import pt.goncalomferreira.quicknote.attachments.prepareCameraPhoto
import pt.goncalomferreira.quicknote.data.NoteDao
import pt.goncalomferreira.quicknote.model.Note
import pt.goncalomferreira.quicknote.network.ApiNote
import pt.goncalomferreira.quicknote.network.ApiPhoto
import pt.goncalomferreira.quicknote.network.ApiService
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

private const val OWNER = "editor-test@example.invalid"
private const val REMOTE_ID = 42L
private const val LOCAL_ID = 13L

@RunWith(AndroidJUnit4::class)
class NoteEditorViewModelTest {
    private lateinit var cache: File
    private lateinit var source: File
    private lateinit var api: EditorApi
    private lateinit var dao: EditorDao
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
        val save = withContext(Dispatchers.Main) { checkNotNull(editor.save("Title", "Content")) }
        withTimeout(5_000) { reachedUpload.await() }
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
        assertTrue("get-note" in events)

        api.uploadFailure = null
        withContext(Dispatchers.Main) { checkNotNull(recreated.save("Title", "Content")) }.join()
        assertEquals(EditorExit.SAVED, recreated.state.value.exit)
        assertEquals(1, events.count { it == "create" })
        assertEquals(1, events.count { it == "update" })
        assertEquals(3, events.count { it == "upload" })
        assertFalse(second.file.exists())
    }

    @Test
    fun uncertainNoteCreationRemainsBlockedAfterRecreationAndDoesNotReplayTheBody() = runBlocking {
        val saved = SavedStateHandle()
        api.loseCreateResponse = true
        val initial = editor(saved)
        withContext(Dispatchers.Main) { checkNotNull(initial.save("Title", "Content")) }.join()
        assertTrue(initial.state.value.creationUncertain)
        assertNull(dao.note)
        assertEquals(listOf("create"), events)

        val restored = editor(saved)
        assertTrue(restored.state.value.creationUncertain)
        withContext(Dispatchers.Main) { checkNotNull(restored.save("Title", "Content")) }.join()
        assertEquals(EditorNotice.CREATE_UNCERTAIN, restored.state.value.notice)
        assertEquals(listOf("create"), events)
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
            assertFalse(cache.listFiles()!!.any { it.name.startsWith("note-thumbnail-") })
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
                saved, dao, cache, OWNER, initialLocalId, { "Bearer synthetic" },
                NoteAttachmentViewModel(api, cache, OWNER), api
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
        assertTrue(sent.readUtf8().contains("Title"))
        assertTrue(runCatching { request.writeTo(Buffer()) }.exceptionOrNull() is IOException)
        if (loseCreateResponse) throw SocketTimeoutException("Synthetic lost create response")
        return Response.success(201, note())
    }

    override suspend fun updateNote(token: String, id: Long, request: NoteRequest): Response<NoteResponse> {
        assertEquals(REMOTE_ID, id)
        events += "update"
        return Response.success(note())
    }

    override suspend fun getNote(token: String, id: Long): Response<NoteResponse> {
        assertEquals(REMOTE_ID, id)
        events += "get-note"
        updatedAt = "2026-12-11T00:00:00.000Z"
        return Response.success(note())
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

    private fun note() = NoteResponse(note = ApiNote(
        id = REMOTE_ID, title = "Title", content = "Content", createdAt = "2026-12-10T00:00:00.000Z", updatedAt = updatedAt
    ))

    private fun <T> errorResponse(status: Int): Response<T> =
        Response.error(status, ResponseBody.create(null, """{"error":"Synthetic error"}"""))
}
