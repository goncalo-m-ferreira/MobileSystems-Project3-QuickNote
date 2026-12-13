package pt.goncalomferreira.quicknote.adapter

import android.content.Context
import android.text.Layout
import android.util.AttributeSet
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import pt.goncalomferreira.quicknote.R
import kotlin.math.min

class EditorialNoteRow(context: Context, attrs: AttributeSet) : ConstraintLayout(context, attrs) {
    private val inline by lazy {
        ConstraintSet().apply {
            clone(this@EditorialNoteRow)
            setVisibilityMode(R.id.textViewNoteContent, ConstraintSet.VISIBILITY_MODE_IGNORE)
        }
    }
    private val stacked by lazy {
        ConstraintSet().apply {
            clone(inline)
            connect(R.id.textViewNoteTitle, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END, 0)
            clear(R.id.textViewNoteDate, ConstraintSet.BASELINE)
            connect(R.id.textViewNoteDate, ConstraintSet.TOP, R.id.textViewNoteTitle, ConstraintSet.BOTTOM)
            connect(R.id.textViewNoteContent, ConstraintSet.TOP, R.id.textViewNoteDate, ConstraintSet.BOTTOM,
                resources.getDimensionPixelSize(R.dimen.editorial_space_4))
        }
    }
    private var dateOnOwnLine = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val title = findViewById<TextView>(R.id.textViewNoteTitle)
        val date = findViewById<TextView>(R.id.textViewNoteDate)
        val gap = resources.getDimensionPixelSize(R.dimen.editorial_space_12)
        val titleWidth = min(Layout.getDesiredWidth(title.text, title.paint), title.textSize * 10)
        val dateWidth = Layout.getDesiredWidth(date.text, date.paint)
        val stack = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            MeasureSpec.getSize(widthMeasureSpec) - dateWidth - gap < titleWidth
        if (stack != dateOnOwnLine) {
            dateOnOwnLine = stack
            (if (stack) stacked else inline).applyTo(this)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
