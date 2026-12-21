package com.openlattice.chronicle.layout

import android.graphics.Rect
import android.graphics.Bitmap
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import com.openlattice.chronicle.R
import com.openlattice.chronicle.ui.Panel
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckPreset
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType
import com.google.android.apps.common.testing.accessibility.framework.Parameters
import com.google.android.apps.common.testing.accessibility.framework.uielement.AccessibilityHierarchyAndroid
import com.google.android.apps.common.testing.accessibility.framework.utils.contrast.BitmapImage
import java.util.Locale

private const val TOLERANCE_PX = 1

/** Geometry checks that hold on any device: text fits, children fit, nothing sits under a system bar. */
object LayoutChecks {
    fun run(root: View, bars: Rect): List<String> {
        val issues = mutableListOf<String>()
        walk(root) { view ->
            checkView(view, root, bars, issues)
            if (view is Panel && view.isShown) checkPanel(view, issues)
        }
        checkText(root, issues)
        checkButtonSpacing(root, issues)
        val scrollers = mutableListOf<View>()
        walk(root) { if (it.isShown && (it is ScrollView || it is NestedScrollView)) scrollers += it }
        if (scrollers.isNotEmpty()) checkScrolledToEnd(root, bars, scrollers, issues)
        return issues.distinct()
    }

    /** Last check on the disposable screen. Exercise the widget state without changing study decisions. */
    fun toggleGeometry(root: View): List<String> {
        val controls = mutableListOf<CompoundButton>()
        val before = mutableMapOf<View, Rect>()
        fun box(view: View) = Rect(view.left, view.top, view.right, view.bottom)
        walk(root) { view ->
            if (!view.isShown) return@walk
            before[view] = box(view)
            if (view is RadioGroup) view.setOnCheckedChangeListener(null)
            if (view is CompoundButton && view.isEnabled) {
                view.setOnCheckedChangeListener(null)
                controls += view
            }
        }
        val issues = mutableListOf<String>()
        for (control in controls) {
            control.toggle()
            root.measure(View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY))
            root.layout(root.left, root.top, root.right, root.bottom)
            for ((view, original) in before) {
                if (box(view) != original) issues += "${name(control)} changed ${name(view)} from $original to ${box(view)}"
            }
        }
        return issues
    }

    fun accessibility(root: View, screenshot: Bitmap? = null): List<String> {
        val hierarchy = AccessibilityHierarchyAndroid.newBuilder(root).setObtainRenderingInfo(true).build()
        val parameters = Parameters().apply { screenshot?.let { putScreenCapture(BitmapImage(it)) } }
        return AccessibilityCheckPreset.getAccessibilityHierarchyChecksForPreset(AccessibilityCheckPreset.LATEST)
            .flatMap { it.runCheckOnHierarchy(hierarchy, null, parameters) }
            .filter { it.type == AccessibilityCheckResultType.ERROR }
            .map { result ->
                val element = result.element
                val id = element?.resourceName ?: element?.className ?: "?"
                "a11y $id: ${result.getMessage(Locale.ENGLISH)}"
            }
            .distinct()
    }
}

/** Content at the end of a scrolling screen must also clear the bottom bar once scrolled to it. */
private fun checkScrolledToEnd(root: View, bars: Rect, scrollers: List<View>, issues: MutableList<String>) {
    scrollers.forEach { it.scrollTo(0, Int.MAX_VALUE / 2) }
    root.layout(root.left, root.top, root.right, root.bottom)
    walk(root) { view ->
        checkUnderBars(view, root, bars, issues, "scrolled to end")
    }
    for (scroll in scrollers) checkReachedAtScrollEnd(scroll, root, bars, issues)
    checkText(root, issues)
    checkButtonSpacing(root, issues)
    scrollers.forEach { it.scrollTo(0, 0) }
}

/** Every control and text inside [scroll] sits inside its reading area once it is scrolled to the end. */
private fun checkReachedAtScrollEnd(scroll: View, root: View, bars: Rect, issues: MutableList<String>) {
    val viewport = Rect()
    if (!scroll.getGlobalVisibleRect(viewport)) {
        issues += "No visible reading area for ${name(scroll)}"
        return
    }
    walk(scroll) { child ->
        if (child === scroll || !child.isShown) return@walk
        if (!child.isClickable && child !is TextView) return@walk
        val end = IntArray(2).also(child::getLocationInWindow)[1] + child.height
        if (end > minOf(viewport.bottom, root.height - bars.bottom) + TOLERANCE_PX)
            issues += "${name(child)} still below ${name(scroll)} at scroll end"
    }
}

private fun checkButtonSpacing(root: View, issues: MutableList<String>) {
    val buttons = mutableMapOf<Button, Rect>()
    val labels = mutableMapOf<TextView, Rect>()
    walk(root) { view ->
        if (view !is TextView) return@walk
        val bounds = spacedTextBounds(view) ?: return@walk
        if (view is Button && view !is CompoundButton) buttons[view] = bounds
        else labels[view] = bounds
    }
    for ((button, b) in buttons) for ((label, t) in labels) {
        if (b.left >= t.right || t.left >= b.right) continue
        val gap = maxOf(b.top - t.bottom, t.top - b.bottom)
        val minimum = root.resources.getDimensionPixelSize(
            if (label.id == R.id.orientationRequirementDetail) R.dimen.eq_space_3 else R.dimen.eq_space_2)
        if (gap < minimum) issues += "${name(label)} and ${name(button)} gap ${gap}px < ${minimum}px"
    }
}

/** Visible bounds of shown, non-empty, non-editable text below the app bar; null when it takes no part in spacing. */
private fun spacedTextBounds(view: TextView): Rect? {
    if (view is EditText || !view.isShown || view.text.isEmpty()) return null
    val bounds = Rect()
    if (!view.getGlobalVisibleRect(bounds)) return null
    // Scrolled content can pass directly under the fixed app bar.
    return bounds.takeUnless { view.parent is Toolbar }
}

private fun checkPanel(panel: Panel, issues: MutableList<String>) {
    val rows = mutableListOf<TextView>()
    walk(panel) { if (it is TextView && isPanelRow(it)) rows += it }
    // The prominent count is a figure, not competing copy.
    val metricSize = TextView(panel.context).apply { setTextAppearance(R.style.Chronicle_MetricValue) }.textSize
    val largest = rows.filterNot { it !is Button && it.textSize == metricSize && it.text.all(Char::isDigit) }
        .maxOfOrNull { it.textSize } ?: return
    if (typeFamilyCount(rows) > 2) issues += "More than two type families in ${name(panel)}"
    val origin = IntArray(2).also(panel::getLocationInWindow)
    val inset = panel.resources.getDimensionPixelSize(R.dimen.eq_space_4)
    for (row in rows) {
        if (ViewCompat.isAccessibilityHeading(row) && row.textSize < largest) issues += "Small heading ${row.text}"
        val left = IntArray(2).also(row::getLocationInWindow)[0] - origin[0]
        if (left + row.compoundPaddingLeft < maxOf(inset, panel.paddingLeft) ||
            left + row.width - row.compoundPaddingRight > panel.width - maxOf(inset, panel.paddingRight)) {
            issues += "Text outside ${name(panel)} inset: ${row.text}"
        }
    }
}

/** A shown line of copy in a panel; a bullet alone is decoration. */
private fun isPanelRow(view: TextView) = view.isShown && view.text.isNotBlank() && view.text.toString() != "•"

/** Distinct type families among [rows], told apart by measured glyph widths at regular weight. */
private fun typeFamilyCount(rows: List<TextView>): Int {
    // Android can return different Typeface objects for the same packaged family and weight.
    val probe = android.graphics.Paint().apply { textSize = 100f }
    return rows.map {
        probe.typeface = Typeface.create(it.typeface, 400, false)
        listOf("W", "i", "02", "Quiz").map(probe::measureText)
    }.distinct().size
}

private fun checkText(root: View, issues: MutableList<String>) {
    val sentences = mutableSetOf<String>()
    val bounds = mutableMapOf<TextView, Rect>()
    walk(root) { row ->
        if (row !is TextView || row is EditText) return@walk
        if (!row.isShown || row.text.isBlank()) return@walk
        val text = row.text.toString().trim()
        if (text.endsWith(':')) issues += "Empty value: $text"
        // Facts can share a value (for example the study operator and responsible institution).
        if (row !is Button) checkRepeatedSentences(text, sentences, issues)
        val rect = Rect()
        if (row.getGlobalVisibleRect(rect)) {
            for ((other, box) in bounds) if (Rect.intersects(rect, box))
                issues += "Overlap between ${name(other)} and ${name(row)}: $text"
            bounds[row] = rect
        }
        checkStrayPunctuation(row, text, issues)
    }
}

private fun checkRepeatedSentences(text: String, sentences: MutableSet<String>, issues: MutableList<String>) {
    for (sentence in text.split(Regex("""(?<=[.!?])\s+"""))) {
        if (' ' in sentence && sentence.last() in ".!?" && !sentences.add(sentence))
            issues += "Repeated sentence: $sentence"
    }
}

private fun checkStrayPunctuation(row: TextView, text: String, issues: MutableList<String>) {
    val layout = row.layout ?: return
    for (line in 0 until layout.lineCount) {
        val value = layout.text.subSequence(layout.getLineStart(line), layout.getLineEnd(line)).trim()
        if (value.length == 1 && value[0] in ".,:;!?") issues += "Stray punctuation in $text"
    }
}

private fun checkView(view: View, root: View, bars: Rect, issues: MutableList<String>) {
    if (!view.isShown || view.width == 0 || view.height == 0) return
    // The action bar title is single-line by platform design (Material truncates long top
    // app bar titles); screens must not rely on it for anything the content does not repeat.
    val actionBarTitle = view.parent is Toolbar
    if (view is TextView && view !is EditText && !actionBarTitle) checkTextFits(view, issues)
    val parent = view.parent as? ViewGroup ?: return
    if (parent.clipChildren && !scrollsChildren(parent)) checkInsideParent(view, parent, issues)
    checkUnderBars(view, root, bars, issues, "at rest")
}

private fun checkTextFits(view: TextView, issues: MutableList<String>) {
    if (view.text.isEmpty()) return
    val layout = view.layout ?: return
    val ellipsized = (0 until layout.lineCount).any { layout.getEllipsisCount(it) > 0 }
    if (ellipsized) {
        issues += "${name(view)} text cut off with … (lines ${layout.lineCount}, max ${view.maxLines}): " +
            "\"${view.text.take(40)}\""
    }
    val room = view.height - view.totalPaddingTop - view.totalPaddingBottom
    if (layout.height > room + TOLERANCE_PX) {
        issues += "${name(view)} text taller than its box (${layout.height}px > ${room}px): \"${view.text.take(40)}\""
    }
}

private fun checkInsideParent(view: View, parent: ViewGroup, issues: MutableList<String>) {
    val outsideX = view.left < -TOLERANCE_PX || view.right > parent.width + TOLERANCE_PX
    val outsideY = view.top < -TOLERANCE_PX || view.bottom > parent.height + TOLERANCE_PX
    if (outsideX || outsideY) {
        issues += "${name(view)} cut off by its parent ${name(parent)} at " +
            "${view.left},${view.top}..${view.right},${view.bottom} in ${parent.width}x${parent.height}"
    }
}

private fun checkUnderBars(view: View, root: View, bars: Rect, issues: MutableList<String>, state: String) {
    if (!view.isShown || !(view is TextView || view.isClickable)) return
    val visible = Rect()
    if (!view.getGlobalVisibleRect(visible)) return
    val under = listOfNotNull(
        "top".takeIf { visible.top < bars.top },
        "bottom".takeIf { visible.bottom > root.height - bars.bottom },
        "left".takeIf { visible.left < bars.left },
        "right".takeIf { visible.right > root.width - bars.right },
    )
    if (under.isNotEmpty()) issues += "${name(view)} under the ${under.joinToString("+")} system bar ($state)"
}

private fun scrollsChildren(parent: ViewGroup) =
    parent is ScrollView || parent is NestedScrollView || parent is HorizontalScrollView || parent is RecyclerView

private fun name(view: View): String {
    val id = if (view.id != View.NO_ID) runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull() else null
    return "${view.javaClass.simpleName}${id?.let { "#$it" } ?: ""}"
}

private fun walk(view: View, visit: (View) -> Unit) {
    visit(view)
    if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i), visit)
}
