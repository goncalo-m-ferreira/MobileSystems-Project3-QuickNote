package pt.goncalomferreira.quicknote.data

import androidx.room3.Dao
import androidx.room3.Delete
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update
import pt.goncalomferreira.quicknote.model.Note
import pt.goncalomferreira.quicknote.model.cachedLocation
import pt.goncalomferreira.quicknote.model.withLocation

// Define as operacoes de acesso a tabela de notas.
@Dao
interface NoteDao {

    // Insere uma nova nota e devolve o identificador gerado.
    @Insert
    suspend fun insert(note: Note): Long

    // Atualiza uma nota existente na base de dados.
    @Update
    suspend fun update(note: Note)

    // Elimina uma nota existente da base de dados.
    @Delete
    suspend fun delete(note: Note)

    // Obtem uma nota especifica atraves do seu identificador.
    @Query("SELECT * FROM notes WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): Note?

    @Query("SELECT * FROM notes WHERE ownerEmail = :ownerEmail AND remoteId = :remoteId LIMIT 1")
    suspend fun getByRemoteId(ownerEmail: String, remoteId: Long): Note?

    // Obtem todas as notas de um determinado utilizador (ownerEmail), ordenadas pela mais recente.
    @Query("SELECT * FROM notes WHERE ownerEmail = :ownerEmail ORDER BY updatedAt DESC")
    suspend fun getByOwnerEmail(ownerEmail: String): List<Note>

    // Elimina todas as notas de cache de um determinado utilizador.
    @Query("DELETE FROM notes WHERE ownerEmail = :ownerEmail")
    suspend fun deleteByOwnerEmail(ownerEmail: String)

    // Insere ou substitui varias notas no cache.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(notes: List<Note>)

    @Transaction
    suspend fun storeRemoteNote(note: Note, preserveLocation: Boolean): Note {
        val existing = getByRemoteId(note.ownerEmail, requireNotNull(note.remoteId))
        val record = mergeCachedNote(note, existing, preserveLocation)
        return if (existing == null) record.copy(id = insert(record)) else record.also { update(it) }
    }

    // Substitui todo o cache local de um determinado utilizador de forma transacional.
    @Transaction
    suspend fun replaceCacheForOwner(
        ownerEmail: String,
        notes: List<Note>,
        preserveLocationFor: Set<Long> = emptySet()
    ) {
        require(notes.all { it.ownerEmail == ownerEmail })
        val existing = getByOwnerEmail(ownerEmail).associateBy { it.remoteId }
        val replacements = notes.map { note ->
            val remoteId = note.remoteId
            mergeCachedNote(note, remoteId?.let(existing::get), remoteId != null && remoteId in preserveLocationFor)
        }
        deleteByOwnerEmail(ownerEmail)
        if (replacements.isNotEmpty()) insertAll(replacements)
    }
}

private fun mergeCachedNote(note: Note, cached: Note?, preserveLocation: Boolean): Note {
    val record = note.copy(id = cached?.id ?: 0)
    return if (preserveLocation) record.withLocation(cached?.cachedLocation()) else record
}
