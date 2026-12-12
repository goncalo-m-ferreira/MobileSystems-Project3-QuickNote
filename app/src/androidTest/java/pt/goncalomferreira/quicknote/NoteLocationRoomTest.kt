package pt.goncalomferreira.quicknote

import android.database.sqlite.SQLiteDatabase
import androidx.room3.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.data.AppDatabase
import pt.goncalomferreira.quicknote.model.Note
import pt.goncalomferreira.quicknote.model.NoteLocation
import pt.goncalomferreira.quicknote.model.NoteLocationChange
import pt.goncalomferreira.quicknote.model.cachedLocation
import pt.goncalomferreira.quicknote.model.withLocation
import pt.goncalomferreira.quicknote.network.ApiNote
import pt.goncalomferreira.quicknote.network.ApiNoteMapper
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class NoteLocationRoomTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val owner = "owner@example.invalid"
    private val other = "other@example.invalid"
    private val location = NoteLocation(52.2297, 21.0122, "Warsaw, Poland")

    @Test
    fun upgradesVersionTwoAndPreservesLegacyRowsOwnersAndUniqueIndex() = runBlocking {
        withDatabaseFile { file ->
            createOldFile(file, 2)
            withRoom(file) { db ->
                val dao = db.noteDao()
                assertEquals(Note(13, "Draft", "Existing text", 10, 20, 42, owner), dao.getById(13))
                assertEquals(Note(14, "Other", "Other text", 11, 21, 42, other), dao.getById(14))
                assertEquals(Note(15, "Legacy", "Local text", 12, 22), dao.getById(15))
                assertTrue(runCatching {
                    dao.insert(Note(title = "Duplicate", content = "Text", remoteId = 42, ownerEmail = owner))
                }.isFailure)
            }
            assertVersionThree(file)
        }
    }

    @Test
    fun chainsVersionOneUpgradeAndPreservesLegacyIdentifiersAndTimestamps() = runBlocking {
        withDatabaseFile { file ->
            createOldFile(file, 1)
            withRoom(file) { db ->
                assertEquals(Note(13, "Draft", "Existing text", 10, 20), db.noteDao().getById(13))
            }
            assertVersionThree(file)
        }
    }

    @Test
    fun freshDatabasePersistsReplacesAndRemovesLocationsAcrossReopen() = runBlocking {
        withDatabaseFile { file ->
            val initial = Note(title = "Trip", content = "Text", ownerEmail = owner, remoteId = 42).withLocation(location)
            val id = withRoom(file) { db -> db.noteDao().storeRemoteNote(initial, preserveLocation = false).id }
            val replacement = NoteLocation(0.0, -180.0)
            withRoom(file) { db ->
                val dao = db.noteDao()
                assertEquals(location, dao.getByOwnerEmail(owner).single().cachedLocation())
                assertEquals(id, dao.storeRemoteNote(initial.withLocation(replacement), preserveLocation = false).id)
            }
            withRoom(file) { db ->
                val dao = db.noteDao()
                assertEquals(replacement, dao.getByRemoteId(owner, 42)?.cachedLocation())
                dao.storeRemoteNote(initial.withLocation(null), preserveLocation = false)
            }
            withRoom(file) { db ->
                val note = db.noteDao().getById(id)
                assertNotNull(note)
                assertNull(note?.latitude)
                assertNull(note?.longitude)
                assertNull(note?.locationAddress)
            }
            assertVersionThree(file)
        }
    }

    @Test
    fun cacheMergePreservesUntrustedLocationsAndKeepsOwnersIsolated() = runBlocking {
        withDatabaseFile { file ->
            withRoom(file) { db ->
                val dao = db.noteDao()
                val original = Note(title = "Cached", content = "Text", remoteId = 42, ownerEmail = owner).withLocation(location)
                val originalId = dao.insert(original)
                val otherNote = original.copy(ownerEmail = other).withLocation(NoteLocation(-1.0, 0.0))
                val otherId = dao.insert(otherNote)
                val gson = Gson()
                for (field in listOf("", ""","location":{"latitude":0}""", ""","location":[]""")) {
                    val response = gson.fromJson("""{"id":42,"title":"Sync refresh"$field}""", ApiNote::class.java)
                    val record = checkNotNull(ApiNoteMapper.toEntity(response, owner))
                    assertEquals(NoteLocationChange.Unchanged, ApiNoteMapper.locationChange(response))
                    dao.replaceCacheForOwner(owner, listOf(record), setOf(42))
                    val saved = checkNotNull(dao.getById(originalId))
                    assertEquals(location, saved.cachedLocation())
                    assertEquals("Sync refresh", saved.title)
                    assertEquals(otherNote.copy(id = otherId), dao.getById(otherId))
                }
                val cleared = gson.fromJson("""{"id":42,"location":null}""", ApiNote::class.java)
                assertEquals(NoteLocationChange.Removed, ApiNoteMapper.locationChange(cleared))
                dao.replaceCacheForOwner(owner, listOf(checkNotNull(ApiNoteMapper.toEntity(cleared, owner))))
                assertNull(dao.getById(originalId)?.cachedLocation())
                assertEquals(otherNote.copy(id = otherId), dao.getById(otherId))
            }
        }
    }

    private suspend fun withDatabaseFile(block: suspend (File) -> Unit) {
        val directory = File(app.cacheDir, "location-room-" + UUID.randomUUID()).apply { mkdir() }
        try {
            block(File(directory, "fixture.db"))
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun createOldFile(file: File, version: Int) {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val ownerColumns = if (version == 2) ", remoteId INTEGER, ownerEmail TEXT NOT NULL" else ""
            db.execSQL(
                "CREATE TABLE notes (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, title TEXT NOT NULL, " +
                    "content TEXT NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL$ownerColumns)"
            )
            if (version == 1) {
                db.execSQL("INSERT INTO notes VALUES (13, 'Draft', 'Existing text', 10, 20)")
            } else {
                db.execSQL("CREATE UNIQUE INDEX index_notes_ownerEmail_remoteId ON notes (ownerEmail, remoteId)")
                db.execSQL("INSERT INTO notes VALUES (13, 'Draft', 'Existing text', 10, 20, 42, ?)", arrayOf(owner))
                db.execSQL("INSERT INTO notes VALUES (14, 'Other', 'Other text', 11, 21, 42, ?)", arrayOf(other))
                db.execSQL("INSERT INTO notes VALUES (15, 'Legacy', 'Local text', 12, 22, NULL, ?)", arrayOf(Note.LEGACY_OWNER))
                db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
                db.execSQL("INSERT INTO room_master_table VALUES (42, '159ed2c6cf12113948259b858514b277')")
            }
            db.version = version
        }
    }

    private suspend fun <T> withRoom(file: File, block: suspend (AppDatabase) -> T): T {
        val db = Room.databaseBuilder(app, AppDatabase::class.java, file.absolutePath)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3)
            .build()
        try {
            return block(db)
        } finally {
            db.close()
        }
    }

    private fun assertVersionThree(file: File) {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(3, db.version)
            db.rawQuery("PRAGMA index_list(notes)", null).use { indices ->
                val name = indices.getColumnIndexOrThrow("name")
                val unique = indices.getColumnIndexOrThrow("unique")
                var expected = false
                while (indices.moveToNext()) {
                    if (indices.getString(name) == "index_notes_ownerEmail_remoteId") expected = indices.getInt(unique) == 1
                }
                assertTrue(expected)
            }
        }
    }
}
