package com.openlattice.chronicle.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.openlattice.chronicle.R

internal fun View.px(id: Int) = resources.getDimensionPixelSize(id)
internal val View.wide get() = resources.configuration.run { screenWidthDp >= 600 && fontScale <= 1.3f }
internal fun View.dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
internal fun View.rounded(fill: Int, border: Int? = null) = GradientDrawable().apply {
    setColor(context.getColor(fill))
    cornerRadius = px(R.dimen.eq_radius_md).toFloat()
    if (border != null) setStroke(dp(1), context.getColor(border))
}
internal fun View.inset(horizontal: Int, vertical: Int) {
    setPadding(px(horizontal), px(vertical), px(horizontal), px(vertical))
}
internal fun LinearLayout.stack(child: View, gap: Int = 0) {
    addView(child, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        if (gap != 0) topMargin = px(gap)
    })
}
internal fun LinearLayout.line() {
    dividerDrawable = ShapeDrawable(RectShape()).also {
        it.intrinsicHeight = dp(1)
        it.paint.color = context.getColor(R.color.eq_border)
    }
    showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
}
internal fun View.column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

/** A step bar: [count] equal segments, filled through [current]. It reads the same with animations off. */
internal fun LinearLayout.segments(current: Int, count: Int) {
    removeAllViews()
    repeat(count) { index ->
        addView(View(context).apply {
            background = rounded(if (index <= current) R.color.eq_primary else R.color.eq_border)
        }, LinearLayout.LayoutParams(0, px(R.dimen.eq_space_1), 1f).apply {
            if (index > 0) marginStart = px(R.dimen.eq_space_1)
        })
    }
}
internal fun View.label(value: CharSequence, style: Int = R.style.Chronicle_Label, heading: Boolean = false) =
    TextView(context).apply {
        setTextAppearance(style)
        val font = if (style == R.style.Chronicle_ReadingMono) R.font.ibm_plex_mono else R.font.atkinson_hyperlegible
        setTypeface(resources.getFont(font), if (typeface.isBold) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        // Android normally avoids wrapping after a hyphen followed by a digit.
        if (style == R.style.Chronicle_ReadingMono && '-' in value) {
            text = value.toString().replace("-", "-\u200B")
            contentDescription = value
        } else text = value
        ViewCompat.setAccessibilityHeading(this, heading)
    }

internal fun LinearLayout.section(title: CharSequence) {
    stack(label(title, R.style.Chronicle_SectionTitle, true).apply {
        setTextColor(context.getColor(R.color.eq_muted))
    }, R.dimen.eq_space_5)
}

enum class Tone { NORMAL, OK, ATTENTION }
internal fun View.symbol(res: Int, color: Int = R.color.eq_primary) = ImageView(context).apply {
    setImageResource(res)
    setColorFilter(context.getColor(color))
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    scaleType = ImageView.ScaleType.CENTER_INSIDE
}
internal fun View.chip(res: Int, tone: Tone = Tone.NORMAL, solid: Boolean = false, big: Boolean = false): ImageView {
    val (fill, ink) = when (tone) {
        Tone.OK -> R.color.eq_ok_bg to R.color.eq_success
        Tone.ATTENTION -> R.color.eq_warn_bg to R.color.eq_danger
        else -> R.color.eq_surface_muted to R.color.eq_primary
    }
    val side = px(if (big) R.dimen.chronicle_touch_target_large else R.dimen.study_chip)
    return symbol(res, if (solid) R.color.eq_surface else ink).apply {
        background = rounded(if (solid) ink else fill)
        layoutParams = LinearLayout.LayoutParams(side, side)
    }
}
internal fun LinearLayout.weighted(child: View, start: Boolean = false, end: Boolean = false) {
    isBaselineAligned = false
    addView(child, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
        if (start) marginStart = px(R.dimen.eq_space_3)
        if (end) marginEnd = px(R.dimen.eq_space_3)
    })
}

class Panel @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    init {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.bg_panel)
        line()
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (children.none { it.isVisible && it.measuredHeight > 0 }) setMeasuredDimension(measuredWidth, 0)
    }
}

internal fun LinearLayout.factRow(icon: Int, name: Int, value: String, id: Int,
                                  mono: Boolean = false, health: Tone = Tone.NORMAL) {
    val row = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = px(R.dimen.study_row)
        inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
        ViewCompat.setScreenReaderFocusable(this, true)
        addView(chip(if (value == context.getString(R.string.server_health_offline)) R.drawable.symbol_wifi_off else icon,
            if (health == Tone.ATTENTION) health else Tone.NORMAL))
        val texts = column()
        texts.stack(label(context.getString(name)))
        val style = when {
            mono -> R.style.Chronicle_ReadingMono
            health == Tone.ATTENTION -> R.style.Chronicle_ReadingBody
            else -> R.style.Chronicle_SectionTitle
        }
        texts.stack(label(value, style).also { it.id = id }, R.dimen.eq_space_1)
        weighted(texts, start = true, end = health == Tone.OK)
        if (health == Tone.OK) addView(View(context).apply { background = rounded(R.color.eq_success) }, px(R.dimen.study_dot), px(R.dimen.study_dot))
    }
    stack(row)
}

internal fun View.callout(icon: Int, message: CharSequence) = LinearLayout(context).apply {
    gravity = Gravity.TOP
    inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
    background = rounded(R.color.eq_surface_muted)
    addView(symbol(icon), px(R.dimen.study_icon), px(R.dimen.study_icon))
    weighted(label(message, R.style.Chronicle_ReadingBody), start = true)
}

class Columns(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    override fun onFinishInflate() {
        super.onFinishInflate()
        isBaselineAligned = false
        orientation = if (wide) HORIZONTAL else VERTICAL
        if (wide) children.forEachIndexed { i, child ->
            child.layoutParams = LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = px(R.dimen.eq_space_4) }
        }
    }
}

/** A whole row is one action, with optional secondary copy and an end control. */
class ActionRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    private val texts = column()
    private val name = label("", R.style.Chronicle_SectionTitle)
    val detail = label("").apply { isVisible = false }
    private val end = symbol(R.drawable.symbol_chevron_right, R.color.eq_muted)
    private var leading: View? = null
    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = px(R.dimen.chronicle_touch_target_large)
        inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
        texts.stack(name)
        texts.stack(detail, R.dimen.eq_space_1)
        weighted(texts, end = true)
        addView(end, px(R.dimen.study_icon), px(R.dimen.study_icon))
        ViewCompat.setScreenReaderFocusable(this, true)
    }
    fun bind(title: Int, icon: Int = 0, secondaryId: Int = NO_ID) {
        bindText(context.getString(title), icon, secondaryId)
    }
    fun bindText(title: String, icon: Int = 0, secondaryId: Int = NO_ID) {
        name.text = title
        detail.id = secondaryId
        if (icon != 0) leading(icon)
    }
    fun leading(icon: Int, tone: Tone = Tone.NORMAL) {
        leading?.let { removeView(it) }
        val image = chip(icon, tone)
        (image.layoutParams as LayoutParams).marginEnd = px(R.dimen.eq_space_3)
        addView(image, 0)
        leading = image
    }
    fun trailing(icon: Int, tint: Int = R.color.eq_muted) {
        end.setImageResource(icon)
        end.setColorFilter(context.getColor(tint))
    }
    fun showAccessAllowed(allowed: Boolean) {
        isActivated = allowed
        if (id == R.id.batterySettingsButton) {
            leading(R.drawable.symbol_battery_full, if (allowed) Tone.OK else Tone.NORMAL)
            detail.isVisible = allowed
            detail.setText(R.string.ds_status_allowed)
            if (allowed) trailing(R.drawable.symbol_check, R.color.eq_success) else trailing(R.drawable.symbol_chevron_right)
        }
    }
    fun attachSwitch(toggle: CompoundButton) {
        minimumHeight = px(R.dimen.study_row)
        removeView(end)
        addView(toggle, WRAP_CONTENT, WRAP_CONTENT)
        toggle.contentDescription = name.text
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        texts.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        detail.doAfterTextChanged { value ->
            toggle.contentDescription = listOf(name.text, value).filterNot { it.isNullOrBlank() }.joinToString(", ")
        }
        setOnClickListener { if (toggle.isEnabled) toggle.performClick() }
    }
}

internal fun MaterialButton.asLink(icon: Int) {
    setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, R.drawable.symbol_chevron_right, 0)
    compoundDrawablePadding = px(R.dimen.eq_space_3)
    compoundDrawableTintList = context.getColorStateList(R.color.eq_primary)
    setTextColor(context.getColor(R.color.eq_ink))
    minimumHeight = px(R.dimen.chronicle_touch_target_large)
    gravity = Gravity.START or Gravity.CENTER_VERTICAL
    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
    inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
}

internal fun Panel.successRows() {
    listOf(
        R.drawable.symbol_sync to R.string.enrolled_sync,
        R.drawable.ic_sensors to R.string.enrolled_sharing,
        R.drawable.ic_settings to R.string.enrolled_withdrawal,
        R.drawable.symbol_help to R.string.enrolled_help,
    ).forEach { (icon, message) ->
        stack(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
            addView(chip(icon))
            weighted(label(context.getText(message), R.style.Chronicle_ReadingBody), start = true)
        })
    }
}

internal fun Panel.status(summary: CollectionStatusSummary?, access: Boolean, review: () -> Unit) {
    removeAllViews()
    val info = column().apply { inset(R.dimen.eq_space_4, R.dimen.eq_space_4) }
    stack(info)
    if (summary == null || !summary.showCounts) {
        background = rounded(R.color.eq_surface_muted)
        info.stack(label(summary?.message ?: context.getString(R.string.collection_status_unavailable),
            R.style.Chronicle_ReadingBody).apply { id = R.id.overviewCollectionStatus })
        return
    }
    val waiting = summary.waitingReview > 0
    val alert = waiting || access
    background = if (alert) rounded(R.color.eq_warn_bg, R.color.eq_warn_border)
        else rounded(R.color.eq_ok_bg, R.color.eq_ok_border)
    info.statusTitle(alert)
    info.statusCounts(summary, alert)
    if (summary.message.isNotEmpty()) info.stack(label(summary.message, R.style.Chronicle_ReadingBody), R.dimen.eq_space_2)
    if (access) info.stack(label(context.getString(R.string.overview_collection_status_access),
        R.style.Chronicle_SectionTitle).apply { setTextColor(context.getColor(R.color.eq_danger)) }, R.dimen.eq_space_2)
    if (alert) stack(label(context.getString(R.string.overview_collection_status_review),
        R.style.Chronicle_SectionTitle).apply {
        id = R.id.overviewCollectionStatus
        inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
        minimumHeight = px(R.dimen.chronicle_touch_target)
        gravity = Gravity.CENTER_VERTICAL
        setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.symbol_chevron_right, 0)
        compoundDrawableTintList = context.getColorStateList(R.color.eq_primary)
        setOnClickListener { review() }
        isFocusable = true
    })
}

private fun LinearLayout.statusTitle(alert: Boolean) {
    val title = label(context.getString(R.string.overview_collection_status), R.style.Chronicle_SectionTitle, true)
    if (!alert) title.id = R.id.overviewCollectionStatus
    stack(LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(if (alert) chip(R.drawable.symbol_warning, Tone.ATTENTION, true)
            else chip(R.drawable.symbol_check, Tone.OK, true))
        weighted(title, start = true)
    })
}

private fun LinearLayout.statusCounts(summary: CollectionStatusSummary, alert: Boolean) {
    stack(LinearLayout(context).apply {
        ViewCompat.setScreenReaderFocusable(this, true)
        gravity = Gravity.CENTER_VERTICAL
        addView(label(summary.active.toString(), R.style.Chronicle_MetricValue))
        weighted(label(context.getString(R.string.collection_active), R.style.Chronicle_ReadingBody), start = true)
    }, R.dimen.eq_space_3)
    stack(View(context).apply {
        setBackgroundColor(context.getColor(if (alert) R.color.eq_warn_border else R.color.eq_ok_border))
    }, R.dimen.eq_space_3)
    getChildAt(childCount - 1).layoutParams.height = dp(1)
    statusCount(R.string.collection_waiting, summary.waitingReview, summary.waitingReview > 0)
    statusCount(R.string.collection_disabled, summary.disabled)
}

private fun LinearLayout.statusCount(name: Int, number: Int, danger: Boolean = false) {
    stack(LinearLayout(context).apply {
        ViewCompat.setScreenReaderFocusable(this, true)
        val style = if (danger) R.style.Chronicle_SectionTitle else R.style.Chronicle_ReadingBody
        weighted(label(context.getString(name), style), end = true)
        addView(label(number.toString(), R.style.Chronicle_SectionTitle))
        if (danger) children.filterIsInstance<TextView>().forEach { it.setTextColor(context.getColor(R.color.eq_danger)) }
    }, R.dimen.eq_space_2)
}
