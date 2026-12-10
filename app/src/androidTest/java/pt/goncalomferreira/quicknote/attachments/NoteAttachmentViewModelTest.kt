package pt.goncalomferreira.quicknote.attachments

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MultipartBody
import okhttp3.ResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.network.ApiPhoto
import pt.goncalomferreira.quicknote.network.ApiService
import pt.goncalomferreira.quicknote.network.MessageResponse
import pt.goncalomferreira.quicknote.network.PhotoUploadResponse
import pt.goncalomferreira.quicknote.network.PhotosResponse
import retrofit2.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.net.SocketTimeoutException
import java.util.UUID

private const val OWNER = "synthetic@example.invalid"
private const val TOKEN = "Bearer synthetic-token"
private const val NOTE_ID = 42L
private const val BIG_PHOTO_ID = "9223372036854775807"
private const val JPEG = "image/jpeg"
private const val MAX_BYTES = 5 * 1024 * 1024L
private val jpegPrefix = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
private val unusedApi = Proxy.newProxyInstance(
    ApiService::class.java.classLoader,
    arrayOf(ApiService::class.java)
) { _, method, _ -> error("Unexpected API call: ${method.name}") } as ApiService

@RunWith(AndroidJUnit4::class)
class NoteAttachmentViewModelTest {
    private lateinit var cacheDir: File
    private lateinit var source: File
    private lateinit var api: FakeAttachmentApi

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        cacheDir = File(context.cacheDir, "attachment-test-${UUID.randomUUID()}").apply { mkdir() }
        source = File(cacheDir, "source.jpg").apply { writeBytes(jpegPrefix) }
        api = FakeAttachmentApi()
    }

    @After
    fun cleanUp() {
        cacheDir.deleteRecursively()
    }

    @Test
    fun addsSeparateFilesAndRemovesPendingAttachments() = runBlocking {
        val editor = editor()
        val first = editor.addPendingAttachment(source, JPEG)
        val second = editor.addPendingAttachment(source, JPEG)
        assertNotEquals(first.localId, second.localId)
        assertNotEquals(first.file, second.file)
        assertArrayEquals(jpegPrefix, first.file.readBytes())
        assertEquals(2, editor.state.value.effectiveCount)

        editor.removePendingAttachment(first.localId)
        assertFalse(first.file.exists())
        assertTrue(second.file.exists())
        assertTrue(source.exists())
        assertEquals(listOf(second), editor.state.value.pendingUploads)
    }

    @Test
    fun ordersRemoteMetadataAndMarksAndUndoesBigintDeletion() = runBlocking {
        api.remote = mutableListOf(photo("9007199254740993", 3), photo(BIG_PHOTO_ID, 0))
        val editor = loadedEditor()
        assertEquals(listOf(BIG_PHOTO_ID, "9007199254740993"), editor.state.value.remotePhotos.map { it.id })

        editor.markForDeletion(BIG_PHOTO_ID)
        assertEquals(setOf(BIG_PHOTO_ID), editor.state.value.pendingDeletions)
        assertEquals(1, editor.state.value.effectiveCount)
        editor.undoDeletion(BIG_PHOTO_ID)
        assertTrue(editor.state.value.pendingDeletions.isEmpty())
        assertEquals(2, editor.state.value.effectiveCount)
    }

    @Test
    fun enforcesTenEffectivePhotosIncludingPendingDeletesAndUndo() = runBlocking {
        api.remote = (1..10).map { photo(it.toString(), it - 1) }.toMutableList()
        val editor = loadedEditor()
        failsWith<IllegalStateException> { editor.addPendingAttachment(source, JPEG) }
        editor.markForDeletion("3")
        val pending = editor.addPendingAttachment(source, JPEG)
        assertEquals(10, editor.state.value.effectiveCount)
        failsWith<IllegalStateException> { editor.undoDeletion("3") }

        editor.removePendingAttachment(pending.localId)
        editor.undoDeletion("3")
        assertEquals(10, editor.state.value.effectiveCount)
    }

    @Test
    fun validatesEmptyOversizedAndMismatchedFilesAndAcceptsExactLimit() = runBlocking {
        val editor = editor()
        val empty = File(cacheDir, "empty.jpg").apply { createNewFile() }
        failsWith<IllegalArgumentException> { editor.addPendingAttachment(empty, JPEG) }
        failsWith<IllegalArgumentException> { editor.addPendingAttachment(source, "image/gif") }
        failsWith<IllegalArgumentException> { editor.addPendingAttachment(source, "image/png") }
        val large = File(cacheDir, "large.jpg").apply { writeBytes(jpegPrefix) }
        RandomAccessFile(large, "rw").use { it.setLength(MAX_BYTES + 1) }
        failsWith<IllegalArgumentException> { editor.addPendingAttachment(large, JPEG) }
        assertTrue(editor.state.value.pendingUploads.isEmpty())

        RandomAccessFile(large, "rw").use { it.setLength(MAX_BYTES) }
        assertEquals(MAX_BYTES, editor.addPendingAttachment(large, JPEG).file.length())
    }

    @Test
    fun deletesBeforeUploadingAndCommitsEachSuccessAtTheLimit() = runBlocking {
        api.remote = (1..9).map { photo(it.toString(), it - 1) }.toMutableList()
        api.remote += photo(BIG_PHOTO_ID, 9)
        val editor = loadedEditor()
        editor.markForDeletion(BIG_PHOTO_ID)
        val pending = editor.addPendingAttachment(source, JPEG)
        api.onUpload = { part ->
            assertTrue(part.headers()!!.get("Content-Disposition")!!.contains("name=\"photo\""))
            val body = part.body()
            val buffer = Buffer()
            assertTrue(body.isOneShot())
            body.writeTo(buffer)
            assertArrayEquals(jpegPrefix, buffer.readByteArray())
            failsWith<IOException> { body.writeTo(Buffer()) }
            api.commitUpload()
        }

        val result = editor.synchronise(OWNER, TOKEN)
        assertEquals(AttachmentSyncResult(uploaded = 1, deleted = 1), result)
        assertEquals(listOf("list", "delete:$BIG_PHOTO_ID", "upload"), api.calls)
        assertFalse(pending.file.exists())
        assertEquals(10, editor.state.value.effectiveCount)
        assertEquals("9007199254740993", editor.state.value.remotePhotos.last().id)
        assertTrue(editor.synchronise(OWNER, TOKEN).isComplete)
        assertEquals(3, api.calls.size)
    }

    @Test
    fun partialUploadFailureKeepsTheFileAndDoesNotRepeatTheSuccess() = runBlocking {
        val editor = loadedEditor()
        val first = editor.addPendingAttachment(source, JPEG)
        val second = editor.addPendingAttachment(source, JPEG)
        api.onUpload = {
            if (api.calls.count { it == "upload" } == 2) errorResponse(413) else api.commitUpload()
        }

        val result = editor.synchronise(OWNER, TOKEN)
        assertEquals(1, result.uploaded)
        assertEquals(AttachmentProblem(AttachmentProblemKind.TOO_LARGE, 413), result.problem)
        assertFalse(first.file.exists())
        assertTrue(second.file.exists())
        assertEquals(result.problem, editor.state.value.pendingUploads.single().problem)

        api.onUpload = null
        assertEquals(AttachmentSyncResult(uploaded = 1), editor.synchronise(OWNER, TOKEN))
        assertEquals(3, api.calls.count { it == "upload" })
        assertFalse(second.file.exists())
    }

    @Test
    fun partialDeleteFailureKeepsTheMarkAndRetriesOnlyTheRemainingDelete() = runBlocking {
        api.remote = mutableListOf(photo(BIG_PHOTO_ID, 0), photo("9007199254740993", 1))
        val editor = loadedEditor()
        editor.markForDeletion("9007199254740993")
        editor.markForDeletion(BIG_PHOTO_ID)
        api.onDelete = { id ->
            if (id == "9007199254740993") errorResponse(503) else api.commitDelete(id)
        }

        val result = editor.synchronise(OWNER, TOKEN)
        assertEquals(1, result.deleted)
        assertEquals(AttachmentProblem(AttachmentProblemKind.SERVER_ERROR, 503), result.problem)
        assertEquals(setOf("9007199254740993"), editor.state.value.pendingDeletions)
        assertEquals(result.problem, editor.state.value.deletionProblems["9007199254740993"])

        api.onDelete = null
        assertEquals(AttachmentSyncResult(deleted = 1), editor.synchronise(OWNER, TOKEN))
        assertEquals(1, api.calls.count { it == "delete:$BIG_PHOTO_ID" })
        assertTrue(editor.state.value.remotePhotos.isEmpty())
    }

    @Test
    fun deletion404IsReconciledOnlyWithAnAccessibleNote() = runBlocking {
        api.remote = mutableListOf(photo("1", 0), photo("2", 1))
        val editor = loadedEditor()
        editor.markForDeletion("1")
        editor.markForDeletion("2")
        api.onDelete = {
            api.remote.clear()
            errorResponse(404)
        }

        assertTrue(editor.synchronise(OWNER, TOKEN).isComplete)
        assertTrue(editor.state.value.pendingDeletions.isEmpty())
        assertEquals(listOf("list", "delete:1", "list"), api.calls)

        api.remote += photo("3", 0)
        assertNull(editor.loadRemoteAttachments(OWNER, TOKEN))
        editor.markForDeletion("3")
        api.onList = { errorResponse(404) }
        val result = editor.synchronise(OWNER, TOKEN)
        assertEquals(AttachmentProblem(AttachmentProblemKind.NOT_FOUND, 404), result.problem)
        assertEquals(setOf("3"), editor.state.value.pendingDeletions)
    }

    @Test
    fun uncertainUploadRefreshesMetadataAndBlocksReplayEvenWhenTheServerSavedIt() = runBlocking {
        val editor = loadedEditor()
        val pending = editor.addPendingAttachment(source, JPEG)
        val next = editor.addPendingAttachment(source, JPEG)
        api.onUpload = {
            api.commitUpload()
            throw SocketTimeoutException("Synthetic lost response")
        }

        val result = editor.synchronise(OWNER, TOKEN)
        assertEquals(AttachmentProblemKind.UNCERTAIN_UPLOAD, result.problem?.kind)
        assertEquals(1, editor.state.value.remotePhotos.size)
        assertEquals(result.problem, editor.state.value.pendingUploads.first().problem)
        assertTrue(pending.file.exists())
        assertTrue(next.file.exists())
        assertEquals(listOf("list", "upload", "list"), api.calls)

        assertEquals(result.problem, editor.synchronise(OWNER, TOKEN).problem)
        assertEquals(1, api.calls.count { it == "upload" })
        editor.removePendingAttachment(pending.localId)
        api.onUpload = null
        assertEquals(AttachmentSyncResult(uploaded = 1), editor.synchronise(OWNER, TOKEN))
        assertEquals(2, editor.state.value.remotePhotos.size)
    }

    @Test
    fun retryOfAnUncertainUploadRequiresApprovalAndSuccessfulRefresh() = runBlocking {
        val editor = loadedEditor()
        val pending = editor.addPendingAttachment(source, JPEG)
        api.onUpload = { throw SocketTimeoutException("Synthetic upload timeout") }
        val result = editor.synchronise(OWNER, TOKEN)
        assertEquals(AttachmentProblemKind.UNCERTAIN_UPLOAD, result.problem?.kind)
        api.onList = { errorResponse(503) }
        assertEquals(
            AttachmentProblemKind.SERVER_ERROR,
            editor.approveUncertainUploadRetry(pending.localId, OWNER, TOKEN)?.kind
        )
        assertEquals(result.problem, editor.state.value.pendingUploads.single().problem)

        api.onList = null
        assertNull(editor.approveUncertainUploadRetry(pending.localId, OWNER, TOKEN))
        assertEquals(1, api.calls.count { it == "upload" })
        assertTrue(pending.file.exists())
        api.onUpload = null
        assertEquals(AttachmentSyncResult(uploaded = 1), editor.synchronise(OWNER, TOKEN))
        assertFalse(pending.file.exists())
    }

    @Test
    fun blocksOverlappingSavesAndPreservesCancellationAsAnUncertainUpload() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val editor = loadedEditor()
        val pending = editor.addPendingAttachment(source, JPEG)
        api.onUpload = {
            entered.complete(Unit)
            awaitCancellation()
        }
        val attempt = launch { editor.synchronise(OWNER, TOKEN) }
        entered.await()
        assertTrue(editor.state.value.isBusy)
        assertEquals(AttachmentProblemKind.BUSY, editor.synchronise(OWNER, TOKEN).problem?.kind)
        attempt.cancelAndJoin()

        assertTrue(attempt.isCancelled)
        assertFalse(editor.state.value.isBusy)
        assertTrue(pending.file.exists())
        assertEquals(AttachmentProblemKind.UNCERTAIN_UPLOAD, editor.synchronise(OWNER, TOKEN).problem?.kind)
        assertEquals(listOf("list", "upload", "list"), api.calls)
    }

    @Test
    fun classifiesKnownHttpRejectionsAndTreatsUploadServerErrorsAsUncertain() = runBlocking {
        for ((status, kind) in listOf(
            400 to AttachmentProblemKind.INVALID_REQUEST,
            401 to AttachmentProblemKind.AUTHENTICATION,
            403 to AttachmentProblemKind.AUTHENTICATION,
            404 to AttachmentProblemKind.NOT_FOUND,
            409 to AttachmentProblemKind.LIMIT_REACHED,
            413 to AttachmentProblemKind.TOO_LARGE,
            500 to AttachmentProblemKind.UNCERTAIN_UPLOAD
        )) {
            val editor = loadedEditor()
            val pending = editor.addPendingAttachment(source, JPEG)
            api.onUpload = { errorResponse(status) }
            val result = editor.synchronise(OWNER, TOKEN)
            assertEquals(AttachmentProblem(kind, status), result.problem)
            assertTrue(pending.file.exists())
            editor.discardChanges()
        }
    }

    @Test
    fun newNoteBindingAndSeparateSessionsKeepStateAndFilesIsolated() = runBlocking {
        val firstEditor = editor()
        val pending = firstEditor.addPendingAttachment(source, JPEG)
        assertEquals(AttachmentProblemKind.NOTE_REQUIRED, firstEditor.synchronise(OWNER, TOKEN).problem?.kind)
        firstEditor.bindRemoteNote(NOTE_ID)
        failsWith<IllegalStateException> { firstEditor.bindRemoteNote(NOTE_ID + 1) }
        val otherEditor = NoteAttachmentViewModel(api, cacheDir, "other@example.invalid")
        val otherPending = otherEditor.addPendingAttachment(source, JPEG)
        assertNotEquals(pending.file.parentFile, otherPending.file.parentFile)
        assertEquals(
            AttachmentProblemKind.ACCOUNT_CHANGED,
            firstEditor.synchronise("other@example.invalid", TOKEN).problem?.kind
        )
        assertTrue(api.calls.isEmpty())

        assertTrue(firstEditor.synchronise(OWNER, TOKEN).isComplete)
        assertEquals(listOf("list", "upload"), api.calls)
        assertFalse(pending.file.exists())
        assertTrue(otherPending.file.exists())
    }

    @Test
    fun discardAndViewModelStoreCleanupRemoveOnlySessionFiles() = runBlocking {
        api.remote = mutableListOf(photo(BIG_PHOTO_ID, 0))
        val editor = loadedEditor()
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = modelClass.cast(editor)!!
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val provider = ViewModelProvider(store, factory)
            assertTrue(editor === provider[NoteAttachmentViewModel::class.java])
            assertTrue(editor === ViewModelProvider(store, factory)[NoteAttachmentViewModel::class.java])
        }

        editor.markForDeletion(BIG_PHOTO_ID)
        val pending = editor.addPendingAttachment(source, JPEG)
        editor.discardChanges()
        assertFalse(pending.file.exists())
        assertTrue(editor.state.value.pendingDeletions.isEmpty())
        assertEquals(listOf(BIG_PHOTO_ID), editor.state.value.remotePhotos.map { it.id })
        val remaining = editor.addPendingAttachment(source, JPEG)
        instrumentation.runOnMainSync { store.clear() }
        assertFalse(remaining.file.parentFile!!.exists())
        assertTrue(source.exists())
    }

    private fun editor(remoteNoteId: Long? = null) =
        NoteAttachmentViewModel(api, cacheDir, OWNER, remoteNoteId)

    private suspend fun loadedEditor(): NoteAttachmentViewModel =
        editor(NOTE_ID).also { assertNull(it.loadRemoteAttachments(OWNER, TOKEN)) }

    private suspend inline fun <reified T : Throwable> failsWith(action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull()
        assertTrue("Expected ${T::class.java.simpleName}, got $failure", failure is T)
    }
}

private fun photo(id: String, order: Int) = ApiPhoto(id, NOTE_ID, JPEG, order, "2026-12-10T09:00:00.000Z")

private fun <T> errorResponse(status: Int): Response<T> =
    Response.error(status, ResponseBody.create(null, """{"error":"Synthetic error"}"""))

private class FakeAttachmentApi : ApiService by unusedApi {
    val calls = mutableListOf<String>()
    var remote = mutableListOf<ApiPhoto>()
    var onList: (() -> Response<PhotosResponse>)? = null
    var onUpload: (suspend (MultipartBody.Part) -> Response<PhotoUploadResponse>)? = null
    var onDelete: ((String) -> Response<MessageResponse>)? = null
    private var nextId = 9007199254740993L

    override suspend fun getNotePhotos(token: String, id: Long): Response<PhotosResponse> {
        verifyScope(token, id)
        calls += "list"
        return onList?.invoke() ?: Response.success(PhotosResponse(remote.toList()))
    }

    override suspend fun uploadNoteAttachment(
        token: String,
        id: Long,
        photo: MultipartBody.Part
    ): Response<PhotoUploadResponse> {
        verifyScope(token, id)
        calls += "upload"
        return onUpload?.invoke(photo) ?: commitUpload()
    }

    override suspend fun deleteNoteAttachment(token: String, id: Long, photoId: String): Response<MessageResponse> {
        verifyScope(token, id)
        calls += "delete:$photoId"
        return onDelete?.invoke(photoId) ?: commitDelete(photoId)
    }

    fun commitUpload(): Response<PhotoUploadResponse> {
        val created = photo((nextId++).toString(), (remote.maxOfOrNull { it.sortOrder } ?: -1) + 1)
        remote.add(created)
        return Response.success(201, PhotoUploadResponse("Uploaded", created))
    }

    fun commitDelete(id: String): Response<MessageResponse> {
        remote.removeAll { it.id == id }
        return Response.success(MessageResponse(message = "Deleted"))
    }

    private fun verifyScope(token: String, id: Long) {
        assertEquals(TOKEN, token)
        assertEquals(NOTE_ID, id)
    }
}
