package pt.goncalomferreira.quicknote

import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputLayout
import pt.goncalomferreira.quicknote.adapter.NoteAdapter
import pt.goncalomferreira.quicknote.model.Note

internal class NotesDashboard(root: View, onNoteClick: (Note) -> Unit) {
    private val profile = root.findViewById<MaterialButton>(R.id.buttonProfile)
    private val search = root.findViewById<EditText>(R.id.editTextSearch)
    private val searchField = root.findViewById<TextInputLayout>(R.id.dashboardSearch)
    private val empty = root.findViewById<TextView>(R.id.textViewSemNotas)
    private val list = root.findViewById<RecyclerView>(R.id.recyclerViewNotas)
    private val adapter = NoteAdapter(onNoteClick)
    private var notes = emptyList<Note>()
    private enum class LoadState { Loading, Confirmed, Failed }

    private var loadState = LoadState.Loading

    init {
        ViewCompat.setAccessibilityHeading(root.findViewById(R.id.textViewTitulo), true)
        list.layoutManager = LinearLayoutManager(root.context)
        list.adapter = adapter
        searchField.setEndIconOnClickListener {
            search.requestFocus()
            search.text.clear()
        }
        search.doAfterTextChanged { render() }
        render()
        applyInsets(root)
        adaptHeader(root.findViewById(R.id.dashboardColumn))
    }

    fun showProfileName(displayName: String?) {
        val name = displayName?.trim().orEmpty()
        profile.text = name
        profile.contentDescription = if (name.isEmpty()) {
            profile.resources.getString(R.string.open_account_desc)
        } else {
            profile.resources.getString(R.string.open_named_account_desc, name)
        }
    }

    fun showNotes(notes: List<Note>, collectionConfirmed: Boolean = false) {
        this.notes = notes
        loadState = if (collectionConfirmed) LoadState.Confirmed else LoadState.Loading
        render()
    }

    fun showLoadFailure(): Boolean {
        loadState = LoadState.Failed
        render()
        return notes.isNotEmpty()
    }

    private fun render() {
        searchField.isEndIconVisible = search.text.isNotEmpty()
        val query = search.text.toString().trim()
        val matches = if (query.isBlank()) notes else notes.filter { note ->
            note.title.contains(query, ignoreCase = true) ||
                note.content.contains(query, ignoreCase = true)
        }

        adapter.submitList(matches)
        list.isVisible = matches.isNotEmpty()
        val message = when {
            matches.isNotEmpty() -> null
            notes.isNotEmpty() -> R.string.no_notes_found
            loadState == LoadState.Confirmed -> R.string.empty_notes_message
            loadState == LoadState.Failed -> R.string.dashboard_load_failed
            else -> R.string.dashboard_loading_notes
        }
        // Keep a stable live region when consecutive edits have the same outcome.
        if (message != null) {
            val text = empty.resources.getText(message)
            if (empty.text != text) empty.text = text
        }
        empty.isVisible = message != null
    }

    private fun applyInsets(root: View) {
        val left = root.paddingLeft
        val top = root.paddingTop
        val right = root.paddingRight
        val bottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(left + safe.left, top + safe.top, right + safe.right, bottom + safe.bottom)
            insets
        }
        root.doOnAttach { ViewCompat.requestApplyInsets(it) }
    }

    private fun adaptHeader(column: ConstraintLayout) {
        val regular = ConstraintSet().apply {
            clone(column)
            setVisibilityMode(R.id.recyclerViewNotas, ConstraintSet.VISIBILITY_MODE_IGNORE)
            setVisibilityMode(R.id.textViewSemNotas, ConstraintSet.VISIBILITY_MODE_IGNORE)
        }
        val compact = ConstraintSet().apply {
            clone(regular)
            setVisibility(R.id.dashboardWordmark, View.GONE)
            setVisibility(R.id.dashboardBrandMark, View.GONE)
            val gap = column.resources.getDimensionPixelSize(R.dimen.editorial_space_8)
            connect(R.id.textViewTitulo, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP, 0)
            connect(R.id.dashboardBrandRule, ConstraintSet.TOP, R.id.textViewTitulo, ConstraintSet.BOTTOM, 0)
            connect(R.id.dashboardSearch, ConstraintSet.TOP, R.id.dashboardBrandRule, ConstraintSet.BOTTOM, gap)
            connect(R.id.dashboardSearch, ConstraintSet.END, R.id.buttonProfile, ConstraintSet.START, gap)
            connect(R.id.buttonProfile, ConstraintSet.TOP, R.id.dashboardSearch, ConstraintSet.TOP)
            connect(R.id.buttonProfile, ConstraintSet.BOTTOM, R.id.dashboardSearch, ConstraintSet.BOTTOM)
        }
        val shortest = ConstraintSet().apply {
            clone(compact)
            setVisibility(R.id.dashboardBrandRule, View.GONE)
            setVisibility(R.id.textViewTitulo, View.GONE)
            connect(R.id.dashboardSearch, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP, 0)
        }
        // The available size is measured after insets and is independent of header contents.
        val compactHeight = column.resources.getDimensionPixelSize(R.dimen.dashboard_compact_height)
        val landscapeHeight = column.resources.getDimensionPixelSize(R.dimen.dashboard_landscape_height)
        var applied = regular
        column.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val height = bottom - top
            val constraints = when {
                height < compactHeight -> shortest
                height < landscapeHeight && right - left > height -> compact
                else -> regular
            }
            if (applied !== constraints) {
                applied = constraints
                constraints.applyTo(column)
            }
        }
    }
}
