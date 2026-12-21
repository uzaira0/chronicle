package com.openlattice.chronicle.ui

import android.content.Context
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.children
import androidx.core.graphics.ColorUtils
import com.openlattice.chronicle.R

/** Move the entire footer into the scroll content if pinning it would hide most of the page. */
class FlowFrame(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val footer by lazy { getChildAt(1) as? LinearLayout }
    private val body get() = (getChildAt(0) as ScrollView).getChildAt(0) as LinearLayout

    override fun onFinishInflate() {
        super.onFinishInflate()
        footer?.let {
            it.line()
            it.showDividers = SHOW_DIVIDER_BEGINNING
        }
        findViewById<View>(R.id.flowBack)?.setOnClickListener {
            findViewTreeOnBackPressedDispatcherOwner()?.onBackPressedDispatcher?.onBackPressed()
        }
    }

    private fun spaceActions(actions: LinearLayout) {
        val first = actions.children.firstOrNull { it.visibility != GONE } ?: return
        actions.children.forEach { child ->
            val paired = first.id == R.id.orientationRequirementDetail && child.id == R.id.orientationAccept
            (child.layoutParams as LayoutParams).topMargin = if (child === first || paired) 0 else px(R.dimen.eq_space_2)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        footer?.let { actions ->
            val limit = resources.getDimensionPixelSize(R.dimen.chronicle_title_max_width)
            val side = px(R.dimen.eq_space_4) + maxOf(0, (MeasureSpec.getSize(widthMeasureSpec) - limit) / 2)
            body.setPadding(side, 0, side, px(R.dimen.eq_space_4))
            spaceActions(actions)
            actions.setPadding(side, px(R.dimen.eq_space_3), side, px(R.dimen.eq_space_4))
            measureChild(actions, widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val scroll = actions.measuredHeight * 2 > MeasureSpec.getSize(heightMeasureSpec)
            val target = if (scroll) body else this
            if (actions.parent !== target) {
                (actions.parent as LinearLayout).removeView(actions)
                target.addView(actions, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            if (scroll) {
                actions.setPadding(0, px(R.dimen.eq_space_3), 0, 0)
                (actions.layoutParams as LayoutParams).topMargin = px(R.dimen.eq_space_4)
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

class FlowColumn(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = px(R.dimen.eq_space_4) + maxOf(0, (MeasureSpec.getSize(widthMeasureSpec) - px(R.dimen.chronicle_title_max_width)) / 2)
        if (side != paddingLeft) setPadding(side, 0, side, px(R.dimen.eq_space_4))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

class StepLine(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    fun bind(current: Int, count: Int, required: Boolean) {
        findViewById<LinearLayout>(R.id.orientationSegments).segments(current, count)
        val step = findViewById<TextView>(R.id.orientationStep)
        step.text = context.getString(R.string.orientation_step_line, context.getString(R.string.orientation_action_title),
            context.getString(R.string.orientation_step, current + 1, count))
        findViewById<TextView>(R.id.orientationPill).apply {
            setText(if (required) R.string.orientation_required else R.string.orientation_optional)
            setTextColor(context.getColor(if (required) R.color.eq_focus else R.color.eq_muted))
            background = rounded(R.color.eq_surface_muted).apply {
                cornerRadius = px(R.dimen.eq_space_6).toFloat()
                if (required) setColor(ColorUtils.blendARGB(context.getColor(R.color.eq_bg), context.getColor(R.color.eq_primary), .14f))
            }
            inset(R.dimen.eq_space_3, R.dimen.eq_space_1)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val row = getChildAt(1) as LinearLayout
        row.isBaselineAligned = false
        val pill = row.getChildAt(1)
        pill.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val stack = pill.measuredWidth * 2 > MeasureSpec.getSize(widthMeasureSpec)
        row.orientation = if (stack) VERTICAL else HORIZONTAL
        val label = row.getChildAt(0).layoutParams as LayoutParams
        label.width = if (stack) MATCH_PARENT else 0
        label.weight = if (stack) 0f else 1f
        label.marginEnd = px(R.dimen.eq_space_2)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

class FlowIcon(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    override fun onFinishInflate() {
        super.onFinishInflate()
        val (symbol, tone) = when (id) {
            R.id.enrolledMark -> R.drawable.symbol_check to Tone.OK
            R.id.recoveryMark -> R.drawable.symbol_warning to Tone.ATTENTION
            R.id.userMark -> R.drawable.symbol_group to Tone.NORMAL
            R.id.notificationMark -> R.drawable.symbol_notifications to Tone.NORMAL
            else -> R.drawable.symbol_verified_user to Tone.NORMAL
        }
        val side = px(R.dimen.chronicle_touch_target_large)
        addView(chip(symbol, tone, big = true), LayoutParams(side, side,
            if (id == R.id.userMark) Gravity.CENTER else Gravity.START))
    }
}

class Callout(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    override fun onFinishInflate() {
        super.onFinishInflate()
        background = rounded(R.color.eq_surface_muted)
        inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
        val icon = if (id == R.id.enrollmentInstruction) R.drawable.symbol_link else R.drawable.symbol_arrow_forward
        addView(symbol(icon), 0, LayoutParams(px(R.dimen.study_icon), px(R.dimen.study_icon)).apply { marginEnd = px(R.dimen.eq_space_3) })
    }
}

class IdentityButton(context: Context, attrs: AttributeSet) :
    com.google.android.material.button.MaterialButton(context, attrs) {
    init {
        if (id == R.id.participant_user_btn) {
            val side = px(R.dimen.chronicle_identification_icon_size)
            val star = requireNotNull(context.getDrawable(R.drawable.star)).apply { setBounds(0, 0, side, side) }
            val balance = android.graphics.drawable.ColorDrawable(0).apply { setBounds(0, 0, side, side) }
            setCompoundDrawablesRelative(star, null, balance, null)
            compoundDrawablePadding = px(R.dimen.eq_space_2)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = minOf(MeasureSpec.getSize(widthMeasureSpec), px(R.dimen.choice_width))
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }
}
