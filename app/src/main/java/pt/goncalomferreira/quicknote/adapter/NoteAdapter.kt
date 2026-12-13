package pt.goncalomferreira.quicknote.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isGone
import androidx.recyclerview.widget.RecyclerView
import pt.goncalomferreira.quicknote.R
import pt.goncalomferreira.quicknote.model.Note
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Binds saved notes to the rows in the dashboard.
class NoteAdapter(
    private val onNoteClick: (Note) -> Unit
) : RecyclerView.Adapter<NoteAdapter.NoteViewHolder>() {

    private var notes: List<Note> = emptyList()
    private val dateFormat = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())

    // Guarda as referencias aos elementos visuais de cada nota.
    class NoteViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val title: TextView = itemView.findViewById(R.id.textViewNoteTitle)
        val content: TextView = itemView.findViewById(R.id.textViewNoteContent)
        val date: TextView = itemView.findViewById(R.id.textViewNoteDate)
    }

    // Cria o layout visual de cada item da lista.
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NoteViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_note, parent, false)

        ViewCompat.setScreenReaderFocusable(view, true)
        return NoteViewHolder(view)
    }

    // Bind the row and its click target to the same note.
    override fun onBindViewHolder(holder: NoteViewHolder, position: Int) {
        val note = notes[position]

        holder.title.text = note.title
        holder.content.text = note.content
        holder.content.isGone = note.content.isBlank()
        holder.date.text = dateFormat.format(Date(note.updatedAt))

        // Informa a Activity sobre a nota selecionada pelo utilizador.
        holder.itemView.setOnClickListener {
            onNoteClick(note)
        }
    }

    override fun getItemCount(): Int {
        return notes.size
    }

    // Atualiza os dados apresentados pelo RecyclerView.
    fun submitList(newNotes: List<Note>) {
        notes = newNotes
        notifyDataSetChanged()
    }
}