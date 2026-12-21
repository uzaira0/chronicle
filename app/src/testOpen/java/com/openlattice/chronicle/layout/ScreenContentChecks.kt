package com.openlattice.chronicle.layout

import android.app.Activity
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ancestors
import androidx.core.view.children
import androidx.core.view.descendants
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.layout.ScreenLayoutTest.Device
import com.openlattice.chronicle.layout.ScreenLayoutTest.Screen
import com.openlattice.chronicle.uploadStatDay
import com.openlattice.chronicle.usageAccessMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf

/**
 * What a [ScreenLayoutTest] case must show beyond the geometry [LayoutChecks] measures: each screen's own content,
 * the Data Sharing switches, and the Settings dialogs.
 */
internal class ScreenContentChecks(
    private val screen: Screen,
    private val device: Device,
    private val locale: String,
    private val historyDay: String,
) {
    fun check(activity: Activity, root: View) {
        if (screen == Screen.ENROLLMENT_WAITING) checkEnrollmentWaiting(root)
        if (activity.resources.configuration.smallestScreenWidthDp >= 600) checkTabletColumn(activity, root)
        if (screen in BOTTOM_NAV_SCREENS) checkBottomNavigation(root)
        if (screen in CONSENT_SCREENS) checkConsent(activity, root)
        if (screen in DATA_SHARING_SCREENS) checkSharingRows(root)
        if (screen in OVERVIEW_SCREENS) checkOverview(root)
        if (screen in UPLOAD_SCREENS) checkUploads(activity, root)
        if (screen in ID_SCREENS) checkIdLineBreaks(root)
        if (screen == Screen.SERVER_DETAILS) checkServerDetails(activity, root)
        if (device == Device.TABLET_LANDSCAPE) checkReadableColumn(activity, root)
    }

    private fun checkEnrollmentWaiting(root: View) {
        assertTrue(root.findViewById<View>(R.id.enrollingTitle).isShown)
        assertTrue(root.findViewById<View>(R.id.statusMessage).isShown)
        assertTrue(!root.findViewById<View>(R.id.enrollmentFields).isShown)
        assertTrue(root.findViewById<View>(R.id.enrollmentWaitStep).isShown)
        assertTrue("no animated progress", (root as ViewGroup).descendants.none { it is android.widget.ProgressBar })
        assertTrue("no button while nothing can be pressed",
            listOf(R.id.button, R.id.doneButton).none { root.findViewById<View>(it).isShown })
    }

    private fun checkTabletColumn(activity: Activity, root: View) {
        if (screen == Screen.ENROLLMENT) {
            val body = root.findViewById<View>(R.id.enrollmentFields).parent as View
            val limit = activity.resources.getDimensionPixelSize(R.dimen.chronicle_title_max_width)
            val inset = activity.resources.getDimensionPixelSize(R.dimen.eq_space_4)
            assertEquals("Enrollment must be centered", body.paddingLeft, body.paddingRight)
            assertEquals("Enrollment reading inset", inset + (body.width - limit).coerceAtLeast(0) / 2,
                body.paddingLeft)
            return
        }
        val columnId = when (screen) {
            Screen.SETTINGS -> R.id.settingsHomeContent
            Screen.OVERVIEW, Screen.OVERVIEW_ATTENTION -> R.id.overviewContent
            Screen.UPLOADS, Screen.UPLOADS_FAILED, Screen.UPLOADS_DETAILS -> R.id.uploadsContent
            Screen.DATA_SHARING, Screen.DATA_SHARING_WAITING -> R.id.dataSharingContent
            else -> null
        } ?: return
        val column = root.findViewById<ViewGroup>(columnId)
        val viewport = column.parent as View
        val inset = activity.resources.getDimensionPixelSize(R.dimen.page_horizontal_padding)
        val offset = (viewport.width - column.width) / 2
        assertEquals("$screen title must align with Data Sharing", offset + inset,
            column.left + column.getChildAt(0).left)
    }

    private fun checkBottomNavigation(root: View) {
        val labels = root.findViewById<ViewGroup>(R.id.mainBottomNav).descendants
            .filterIsInstance<TextView>().filter { it.isShown }.toList()
        assertEquals("One navigation text size", 1, labels.map { it.textSize }.distinct().size)
    }

    private fun checkConsent(activity: Activity, root: View) {
        val required = screen == Screen.CONSENT
        val pill = root.findViewById<TextView>(R.id.orientationPill)
        assertTrue(pill.isShown)
        assertEquals(activity.getString(if (required) R.string.orientation_required else R.string.orientation_optional),
            pill.text.toString())
        assertTrue(root.findViewById<TextView>(R.id.orientationStep).text.isNotBlank())
        val page = root.findViewById<View>(R.id.orientationRoot)
        val scroll = root.findViewById<View>(R.id.orientationScrollView)
        assertTrue("Consent must leave reading room", scroll.height * 2 >= page.height)
    }

    private fun checkOverview(root: View) {
        val status = root.findViewById<View>(R.id.overviewCollectionStatus)
        assertEquals("Overview status should offer access review only when needed",
            screen == Screen.OVERVIEW_ATTENTION, status.isClickable || status.ancestors.any { it is View && it.isClickable })
        for (id in listOf(R.id.overviewStudyId, R.id.overviewParticipantId)) {
            val value = root.findViewById<TextView>(id)
            assertTrue(value.isShown && value.text.isNotBlank() && '\n' !in value.text)
        }
    }

    private fun checkUploads(activity: Activity, root: View) {
        val failed = root.findViewById<TextView>(R.id.uploadsFailed)
        assertEquals(screen != Screen.UPLOADS, failed.isShown)
        if (failed.isShown) {
            assertEquals(2, java.text.NumberFormat.getIntegerInstance(activity.resources.configuration.locales[0])
                .parse(failed.text.toString())!!.toInt())
            assertEquals(activity.getColor(R.color.eq_danger), failed.currentTextColor)
        }
        val details = root.findViewById<ViewGroup>(R.id.uploadsDetails)
        assertEquals(screen == Screen.UPLOADS_DETAILS, details.isShown)
        assertEquals(details.isShown, root.findViewById<View>(R.id.uploadsToday).isShown)
        if (details.isShown) {
            val date = uploadStatDay(
                java.time.LocalDate.parse(historyDay), activity.resources.configuration.locales[0],
            )
            assertEquals("One localized history row per source", 2,
                details.descendants.filterIsInstance<TextView>().count { it.text.toString() == date })
        }
    }

    /** An ID breaks only after a hyphen, unless one of its groups is wider than the line. */
    private fun checkIdLineBreaks(root: View) {
        val ids = (root as ViewGroup).descendants.filterIsInstance<TextView>().filter { value ->
            val id = value.text.toString().replace("\u200B", "")
            id.matches(ID_TEXT) && id.split('-').none { value.paint.measureText(it) > value.layout.width }
        }
        for (value in ids) {
            val layout = value.layout
            for (line in 1 until layout.lineCount) {
                val before = value.text.take(layout.getLineStart(line)).trimEnd('\u200B')
                assertTrue("Split inside an ID group: $before", before.endsWith('-'))
            }
        }
    }

    private fun checkServerDetails(activity: Activity, root: View) {
        val withdraw = root.findViewById<com.google.android.material.button.MaterialButton>(R.id.serverDeleteButton)
        assertTrue(withdraw.isShown && withdraw.strokeWidth > 0)
        assertEquals(activity.getColor(R.color.eq_danger), withdraw.currentTextColor)
        val facts = root.findViewById<ViewGroup>(R.id.serverFacts)
        assertTrue(facts.descendants.none { it is android.widget.EditText })
        assertEquals(8, facts.descendants.filterIsInstance<TextView>().count())
        val history = root.findViewById<ViewGroup>(R.id.statsContainer)
        assertEquals(2, history.descendants.filterIsInstance<com.openlattice.chronicle.ui.UploadCells>().count())
        // Parsed in the screen's locale: the host JDK decides which digits Robolectric formats ar-XB with.
        val format = java.text.NumberFormat.getIntegerInstance(activity.resources.configuration.locales[0])
        assertTrue(history.descendants.filterIsInstance<TextView>().any {
            runCatching { format.parse(it.text.toString())?.toInt() }.getOrNull() == 508 && it.text.length == 3
        })
        assertTrue(root.findViewById<TextView>(R.id.serverUrlText).text.contains("localhost"))
    }

    private fun checkReadableColumn(activity: Activity, root: View) {
        listOf(R.id.overviewContent, R.id.uploadsContent, R.id.settingsHomeContent, R.id.dataSharingContent)
            .mapNotNull { root.findViewById<View>(it) }
            .forEach { content -> assertTrue("Expanded content must stay within its readable column",
                content.width <= activity.resources.getDimensionPixelSize(R.dimen.chronicle_content_max_width)) }
    }

    private fun checkSharingRows(root: View) {
        val context = root.context
        val allowed = listOf(R.string.ds_usage_waiting, R.string.ds_status_on, R.string.ds_status_required_collecting,
            R.string.ds_status_allowed).map(context::getString)
        val unavailable = listOf(R.string.ds_status_device_unavailable, R.string.ds_sensor_unavailable)
            .map(context::getString)
        val rows = listOf(R.id.appUsageModuleList, R.id.sensorToggleList).flatMap { id ->
            root.findViewById<ViewGroup>(id).children.filterIsInstance<ViewGroup>().toList()
        }
        var checkedRows = 0
        val labeledRows = rows.mapNotNull { row ->
            val label = (row.getChildAt(0) as? TextView)?.text ?: return@mapNotNull null
            label.lineSequence().drop(1).firstOrNull()?.let { status -> Triple(row, label, status) }
        }
        for ((row, label, status) in labeledRows) {
            if (screen == Screen.DATA_SHARING_WAITING && label.startsWith(context.getString(R.string.consent_usage_events_label))) {
                val title = row.getChildAt(0) as TextView
                assertEquals(0, title.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG)
                assertEquals(2, label.lines().size)
                if (locale == "en") assertEquals("Allowed — waiting for Usage Access", status)
            }
            val toggle = row.children.filterIsInstance<MaterialSwitch>().singleOrNull()
            if (status in unavailable) assertTrue("Unavailable row has a switch: $label", toggle == null)
            if (toggle == null) continue
            checkedRows++
            assertEquals(label.toString(), status in allowed, toggle.isChecked)
        }
        assertTrue("Data Sharing has no collection switches to check", checkedRows > 0)
    }

    /** The Settings screen's dialogs: body at study size, a bold title no smaller, nothing clipped. */
    fun checkDialogs(activity: Activity) {
        val bodySize = activity.resources.getDimension(R.dimen.study_body)
        val examples = listOf(
            R.string.notification_rationale_title to activity.getText(R.string.notification_rationale_body_identification),
            R.string.usage_access_disclosure_title to activity.usageAccessMessage(listOf(
                AndroidCollectionSource.USAGE_EVENTS, AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS)),
            R.string.hibernation_exemption_header to activity.getText(R.string.hibernation_exemption),
            R.string.identify_user_disclosure_title to activity.getText(R.string.identify_user_disclosure_body),
        )
        for ((heading, body) in examples) checkDialog(activity, heading, body, bodySize)
    }

    private fun checkDialog(activity: Activity, heading: Int, body: CharSequence, bodySize: Float) {
        val positive = if (heading == R.string.hibernation_exemption_header) R.string.settings else R.string.continue_action
        val dialog = MaterialAlertDialogBuilder(activity).setTitle(heading).setMessage(body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(positive, null)
            .show()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val panel = dialog.window!!.decorView as ViewGroup
            val title = panel.descendants.filterIsInstance<TextView>().single { it.text.toString() == activity.getString(heading) }
            val message = panel.findViewById<TextView>(android.R.id.message)
            val buttons = listOf(android.R.id.button1, android.R.id.button2).map { panel.findViewById<TextView>(it) }
            val tag = "$device $locale ${title.text}"
            assertTrue("$tag body ${message.textSize} vs $bodySize", message.textSize >= bodySize - 1)
            assertTrue("$tag title", title.textSize >= message.textSize && title.typeface.isBold)
            for (text in buttons + message + title) checkDialogText(text, tag, bodySize, title.textSize)
        } finally {
            dialog.dismiss()
        }
    }

    private fun checkDialogText(text: TextView, tag: String, bodySize: Float, titleSize: Float) {
        val layout = checkNotNull(text.layout) { tag }
        assertTrue("$tag ${text.text.take(15)} size ${text.textSize}", text.textSize in (bodySize - 1)..titleSize)
        assertTrue("$tag clipped ${text.text.take(15)} ${text.width}x${text.height} lines ${layout.lineCount}",
            text.width > 0 && text.height >= layout.height && layout.lineCount > 0 &&
                layout.getLineEnd(layout.lineCount - 1) == text.text.length &&
                (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
        // A long message can scroll, but its last line must be reachable.
        val last = Rect(0, text.height - 1, text.width, text.height)
        text.requestRectangleOnScreen(last, true)
        val visible = Rect()
        assertTrue("$tag clipped ${text.text.take(15)}: $visible",
            text.getLocalVisibleRect(visible) && visible.bottom == text.height && visible.width() == text.width)
    }

    private companion object {
        val ID_TEXT = Regex("[0-9a-fA-F-]{36}")
        val BOTTOM_NAV_SCREENS = setOf(Screen.SETTINGS, Screen.OVERVIEW, Screen.OVERVIEW_ATTENTION, Screen.UPLOADS,
            Screen.UPLOADS_FAILED, Screen.UPLOADS_DETAILS)
        val CONSENT_SCREENS = setOf(Screen.CONSENT, Screen.CONSENT_OPTIONAL)
        val DATA_SHARING_SCREENS = setOf(Screen.DATA_SHARING, Screen.DATA_SHARING_WAITING)
        val OVERVIEW_SCREENS = setOf(Screen.OVERVIEW, Screen.OVERVIEW_ATTENTION)
        val UPLOAD_SCREENS = setOf(Screen.UPLOADS, Screen.UPLOADS_FAILED, Screen.UPLOADS_DETAILS)
        val ID_SCREENS = setOf(Screen.SERVER_DETAILS, Screen.SETTINGS, Screen.OVERVIEW)
    }
}
