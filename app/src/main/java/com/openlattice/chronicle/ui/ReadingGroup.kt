package com.openlattice.chronicle.ui

import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.descendants
import com.openlattice.chronicle.R

class ReadingGroup @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    init { orientation = VERTICAL }
    private var pair: LinearLayout? = null

    fun card(): ReadingGroup = ReadingGroup(context).also {
        it.setBackgroundResource(R.drawable.bg_panel)
        it.line()
        stack(it, R.dimen.eq_space_2)
    }

    fun heading(value: String) = label(value, R.style.Chronicle_SectionTitle, true).also {
        it.inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
        stack(it)
    }

    fun actionHeading(value: String, click: OnClickListener) {
        heading(value).setOnClickListener(click)
    }

    fun link(text: String, icon: Int, click: OnClickListener) {
        stack(ActionRow(context).apply {
            bindText(text, icon)
            setOnClickListener(click)
        })
    }

    fun section(title: String, value: String) {
        stack(column().apply {
            inset(R.dimen.eq_space_4, R.dimen.eq_space_4)
            stack(label(title, R.style.Chronicle_SectionTitle, true))
            stack(label(value, R.style.Chronicle_ReadingBody), R.dimen.eq_space_1)
        })
    }

    fun caption(value: String) = stack(label(value), R.dimen.eq_space_2)

    fun fact(formatted: String, mono: Boolean = false) =
        fact(formatted.substringBefore(':'), formatted.substringAfter(':', "").trimStart(), mono)

    fun fact(name: String, content: String, mono: Boolean = false, id: Int = View.NO_ID): TextView {
        val value = label(content, if (mono) R.style.Chronicle_ReadingMono else R.style.Chronicle_SectionTitle)
        value.id = id
        val cell = column().apply {
            ViewCompat.setScreenReaderFocusable(this, true)
            inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
            stack(label(name))
            stack(value, R.dimen.eq_space_1)
        }
        val row = pair
        when {
            !wide -> stack(cell)
            row == null || row.parent !== this || row !== getChildAt(childCount - 1) -> {
                pair = LinearLayout(context).apply {
                    isBaselineAligned = false
                    weighted(cell)
                }.also { stack(it) }
            }
            else -> {
                row.weighted(cell)
                pair = null
            }
        }
        return value
    }

    fun items(values: List<String>) {
        removeAllViews()
        val collects = id == R.id.orientationCollects
        values.ifEmpty { listOf(context.getString(R.string.orientation_none)) }.forEachIndexed { i, value ->
            stack(LinearLayout(context).apply {
                val icon = if (collects) symbol(R.drawable.symbol_check)
                    else symbol(R.drawable.symbol_block, R.color.eq_muted)
                addView(icon, px(R.dimen.study_icon), px(R.dimen.study_icon))
                weighted(label(value, R.style.Chronicle_ReadingBody), start = true)
            }, if (i == 0) 0 else R.dimen.eq_space_3)
        }
    }
}

internal fun TextView.setReadingItem(description: String) {
    minHeight = resources.getDimensionPixelSize(R.dimen.chronicle_touch_target)
    setTextAppearance(R.style.Chronicle_Body)
    text = android.text.SpannableString(description).apply {
        setSpan(android.text.style.TextAppearanceSpan(context, R.style.Chronicle_ReadingHeading),
            0, description.substringBefore('\n').length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

class ReadingNavigation(context: Context, attrs: AttributeSet) :
    com.google.android.material.bottomnavigation.BottomNavigationView(context, attrs) {
    private var preferredSize = 0f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Material caps individual destinations on wide screens. Fit the longest label to the narrowest item.
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val width = (0 until menu.size()).minOfOrNull { findViewById<View>(menu.getItem(it).itemId)?.measuredWidth ?: 0 } ?: 0
        val available = width - px(R.dimen.eq_space_4)
        if (available > 0) {
            val labels = descendants.filterIsInstance<TextView>().filter { it.text.isNotEmpty() }.toList()
            if (preferredSize == 0f) preferredSize = labels.maxOfOrNull { it.textSize } ?: 0f
            val size = labels.fold(preferredSize) { fit, label ->
                minOf(fit, label.textSize * available / label.paint.measureText(label.text.toString()))
            }
            if (labels.any { kotlin.math.abs(it.textSize - size) > .01f }) {
                labels.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, size) }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
    }
}
