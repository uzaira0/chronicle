package com.openlattice.chronicle.ui

import com.openlattice.chronicle.uploadStatDay
import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.openlattice.chronicle.R
import com.openlattice.chronicle.services.upload.PendingUploadCounts
import com.openlattice.chronicle.services.upload.UploadTodaySummary
import com.openlattice.chronicle.collection.AndroidCollectionSource as Source
import com.openlattice.chronicle.collection.settings.SENSOR_SOURCES
import java.text.NumberFormat

internal fun studyUploadKinds(sources: Set<Source>): Set<Int> = buildSet {
    for (source in sources) when (source) {
        Source.USAGE_EVENTS -> add(R.string.kind_usage)
        Source.DEVICE_LIFECYCLE -> add(R.string.kind_system_events)
        Source.USAGE_EVENTS_ACTIVITY_CLASS -> add(R.string.kind_in_app_sections)
        Source.NOTIFICATIONS -> add(R.string.kind_usage_notifications)
        Source.BATTERY -> add(R.string.kind_battery)
        Source.CONNECTIVITY -> add(R.string.kind_connectivity)
        Source.DEVICE_SETTINGS -> add(R.string.kind_settings)
        Source.APP_NETWORK_USAGE -> add(R.string.uploads_pending_app_network)
        Source.USER_IDENTIFICATION -> { add(R.string.local_labels); add(R.string.kind_shared_device_use) }
        Source.ACCESSIBILITY_INTERACTION -> add(R.string.kind_interactions)
        Source.AUDIO_ACTIVITY -> add(R.string.kind_audio)
        Source.AUDIO_CONTENT -> add(R.string.kind_media)
        Source.NOTIFICATION_ACTIVITY -> add(R.string.kind_notifications)
        Source.SLEEP_SEGMENTS -> add(R.string.kind_sleep)
        Source.ACTIVITY_RECOGNITION -> add(R.string.kind_activity)
        Source.HEALTH_CONNECT -> add(R.string.kind_health)
        in SENSOR_SOURCES -> add(R.string.uploads_pending_sensors)
        else -> Unit
    }
}

// The same kind stays visible throughout Details while any of its counts are nonzero.
internal fun visibleUploadKinds(enabled: Set<Int>, pending: PendingUploadCounts?, today: UploadTodaySummary?,
                                servers: List<UploadServerSummary>): Set<Int> = buildSet {
    addAll(enabled)
    fun include(usage: Int, sensors: Int, battery: Int) {
        if (usage > 0) add(R.string.kind_usage)
        if (sensors > 0) add(R.string.uploads_pending_sensors)
        if (battery > 0) add(R.string.kind_battery)
    }
    fun day(counts: UploadTodaySummary) {
        with(counts.succeededToday) { include(usageAndLifecycle, sensorSamples, batterySamples) }
        with(counts.failedToday) { include(usageAttempts, sensorAttempts, batteryAttempts) }
    }
    pending?.let { include(it.usageAndLifecycle, it.sensorSamples, it.batterySamples) }
    today?.let(::day)
    for (server in servers) {
        include(server.usageItemsUploaded, server.sensorItemsUploaded, server.batteryItemsUploaded)
        include(server.usageFailedAttempts, server.sensorFailedAttempts, server.batteryFailedAttempts)
        server.history.forEach { day(it.counts) }
    }
}

private fun View.number(value: Number): String =
    NumberFormat.getIntegerInstance(resources.configuration.locales[0]).format(value)

internal fun TextView.remaining(count: Long?) {
    setTextAppearance(if (count == null) R.style.Chronicle_ReadingBody else R.style.Chronicle_MetricValue)
    text = count?.let { number(it) } ?: context.getString(R.string.dashboard_uploads_unavailable)
}

internal fun ActionRow.details(target: View) {
    bind(R.string.uploads_details)
    fun update() {
        isActivated = target.isVisible
        trailing(if (target.isVisible) R.drawable.symbol_expand_less else R.drawable.symbol_expand_more)
    }
    update()
    setOnClickListener {
        target.isVisible = !target.isVisible
        update()
    }
}

private fun LinearLayout.panel(content: Panel.() -> Unit) =
    stack(Panel(context).apply(content), R.dimen.eq_space_2)

private fun Panel.row(content: LinearLayout.() -> Unit) {
    stack(column().apply {
        inset(R.dimen.eq_space_4, R.dimen.eq_space_3)
        content()
    })
}

private fun LinearLayout.pending(kind: Int, value: Int) {
    orientation = LinearLayout.HORIZONTAL
    weighted(label(context.getString(kind), R.style.Chronicle_SectionTitle), end = true)
    addView(figure(value, kind == R.string.failures_label))
}

internal fun LinearLayout.pendingBreakdown(counts: PendingUploadCounts, kinds: Set<Int>) {
    removeAllViews()
    val box = Panel(context)
    fun item(kind: Int, count: Int) {
        if (kind in kinds || count > 0) box.row { pending(kind, count) }
    }
    item(R.string.kind_usage, counts.usageAndLifecycle)
    item(R.string.uploads_pending_sensors, counts.sensorSamples)
    item(R.string.kind_battery, counts.batterySamples)
    val aux = counts.auxiliary
    aux.restricted?.let {
        item(R.string.kind_interactions, it.interactionEvents)
        item(R.string.kind_audio, it.audioActivity)
        item(R.string.kind_media, it.audioContent)
        item(R.string.kind_notifications, it.notificationActivity)
        item(R.string.kind_sleep, it.sleep)
        item(R.string.kind_activity, it.activityRecognition)
        item(R.string.kind_health, it.healthMetrics)
    }
    item(R.string.kind_connectivity, aux.connectivityState)
    item(R.string.uploads_pending_app_network, aux.appNetworkUsage)
    item(R.string.kind_settings, aux.deviceSettings)
    item(R.string.kind_system_events, aux.systemEvents)
    item(R.string.kind_in_app_sections, aux.inAppSections)
    item(R.string.kind_usage_notifications, aux.notifications)
    item(R.string.kind_shared_device_use, aux.sharedDeviceUse)
    val labels = R.string.local_labels in kinds || counts.localParticipantLabels > 0
    if (box.childCount == 0 && !labels) return
    section(context.getString(R.string.uploads_breakdown))
    if (box.childCount > 0) stack(box, R.dimen.eq_space_2)
    if (labels) stack(label(context.getString(R.string.local_labels, counts.localParticipantLabels)), R.dimen.eq_space_2)
}

private fun View.figure(value: Int, failed: Boolean) =
    label(number(value), R.style.Chronicle_SectionTitle).apply {
        if (failed && value > 0) setTextColor(context.getColor(R.color.eq_danger))
    }

private fun Panel.figures(kind: Int, delivered: Int, failed: Int, successLabel: Int) = row {
    stack(label(context.getString(kind), R.style.Chronicle_SectionTitle, true))
    val cells = UploadCells(context)
    fun cell(value: Int, title: Int, failure: Boolean) = column().apply {
        stack(figure(value, failure))
        stack(label(context.getString(title)))
    }
    cells.stack(cell(delivered, successLabel, false))
    cells.stack(cell(failed, R.string.failures_label, true))
    stack(cells, R.dimen.eq_space_2)
}

/** The summary uses wider cells than the per-source figures; both stack above their fit threshold. */
class UploadCells @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val summary = id == R.id.uploadsTotals
        val minimum = px(if (summary) R.dimen.study_total_width else R.dimen.study_cell_width) * resources.configuration.fontScale
        val pair = getChildAt(1).isVisible && MeasureSpec.getSize(widthMeasureSpec) >= 2 * minimum + px(R.dimen.eq_space_4)
        orientation = if (pair) HORIZONTAL else VERTICAL
        for (i in 0 until childCount) {
            val params = getChildAt(i).layoutParams as LinearLayout.LayoutParams
            params.width = if (pair) 0 else android.view.ViewGroup.LayoutParams.MATCH_PARENT
            params.weight = if (pair) 1f else 0f
            params.marginStart = if (i == 1 && pair) px(R.dimen.eq_space_4) else 0
            params.topMargin = if (i == 1 && !pair) px(if (summary) R.dimen.eq_space_3 else R.dimen.eq_space_2) else 0
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal fun View.uploadSummary(summary: Pair<String, UploadTodaySummary>?, kinds: Set<Int>) {
    val failures = summary?.second?.failedToday
    val failed = failures?.let { it.usageAttempts.toLong() + it.sensorAttempts + it.batteryAttempts } ?: 0L
    findViewById<View>(R.id.uploadsFailedCell).isVisible = failed > 0
    findViewById<TextView>(R.id.uploadsFailed).apply {
        text = number(failed)
        setTextColor(context.getColor(R.color.eq_danger))
    }
    findViewById<LinearLayout>(R.id.uploadsAtAGlance).apply {
        removeAllViews()
        if (summary == null) uploadNotice(context.getString(R.string.dashboard_upload_summary_unavailable))
        else panel { factRow(R.drawable.symbol_schedule, R.string.last_upload_header, summary.first, View.NO_ID) }
    }
    findViewById<LinearLayout>(R.id.uploadsToday).apply {
        removeAllViews()
        if (summary != null) dailyFigures(context.getString(R.string.uploads_today), summary.second, kinds)
    }
}

private fun hasDailyKinds(kinds: Set<Int>) =
    R.string.kind_usage in kinds || R.string.kind_battery in kinds || R.string.uploads_pending_sensors in kinds

internal fun LinearLayout.dailyFigures(title: String, today: UploadTodaySummary, kinds: Set<Int>): Boolean {
    if (!hasDailyKinds(kinds)) return false
    section(title)
    val sent = today.succeededToday
    val failures = today.failedToday
    panel {
        if (R.string.kind_usage in kinds)
            figures(R.string.kind_usage, sent.usageAndLifecycle, failures.usageAttempts, R.string.succeeded_label)
        if (R.string.uploads_pending_sensors in kinds)
            figures(R.string.uploads_pending_sensors, sent.sensorSamples, failures.sensorAttempts, R.string.succeeded_label)
        if (R.string.kind_battery in kinds)
            figures(R.string.kind_battery, sent.batterySamples, failures.batteryAttempts, R.string.succeeded_label)
    }
    return true
}

private fun LinearLayout.dailyTable(kind: Int, history: List<UploadDay>, totals: (UploadTodaySummary) -> Pair<Int, Int>) {
    val stacked = resources.configuration.fontScale > 1.3f
    val sent = context.getString(R.string.delivered_label)
    val failed = context.getString(R.string.failures_label)
    fun LinearLayout.columns(first: TextView, second: TextView, third: TextView) {
        orientation = LinearLayout.HORIZONTAL
        weighted(first)
        weighted(second.apply { gravity = Gravity.END }, start = true)
        weighted(third.apply { gravity = Gravity.END }, start = true)
    }
    panel {
        row { stack(label(context.getString(kind), R.style.Chronicle_SectionTitle, true)) }
        if (!stacked) row { columns(label(""), label(sent), label(failed)) }
        for (day in history) row {
            val date = uploadStatDay(day.date, resources.configuration.locales[0])
            val (good, bad) = totals(day.counts)
            if (stacked) {
                stack(label(date, R.style.Chronicle_SectionTitle))
                stack(column().apply { pending(R.string.delivered_label, good) }, R.dimen.eq_space_1)
                stack(column().apply { pending(R.string.failures_label, bad) }, R.dimen.eq_space_1)
            } else columns(label(date, R.style.Chronicle_ReadingBody), figure(good, false), figure(bad, true))
        }
    }
}

internal fun LinearLayout.serverHistory(server: UploadServerSummary, kinds: Set<Int>) {
    section(context.getString(R.string.uploads_history))
    panel {
        factRow(R.drawable.symbol_science, R.string.summary_server, server.name, View.NO_ID)
        factRow(R.drawable.symbol_dns, R.string.overview_server_health, server.healthLabel, View.NO_ID)
        if (R.string.kind_usage in kinds)
            figures(R.string.kind_usage, server.usageItemsUploaded, server.usageFailedAttempts, R.string.delivered_label)
        if (R.string.uploads_pending_sensors in kinds)
            figures(R.string.uploads_pending_sensors, server.sensorItemsUploaded, server.sensorFailedAttempts, R.string.delivered_label)
        if (R.string.kind_battery in kinds)
            figures(R.string.kind_battery, server.batteryItemsUploaded, server.batteryFailedAttempts, R.string.delivered_label)
    }
    if (!hasDailyKinds(kinds)) return
    section(context.getString(R.string.daily_label))
    val history = server.history
    if (history.isEmpty()) {
        stack(label(context.getString(R.string.uploads_history_no_recent), R.style.Chronicle_ReadingBody), R.dimen.eq_space_2)
        return
    }
    if (R.string.kind_usage in kinds) dailyTable(R.string.kind_usage, history) {
        it.succeededToday.usageAndLifecycle to it.failedToday.usageAttempts
    }
    if (R.string.uploads_pending_sensors in kinds) dailyTable(R.string.uploads_pending_sensors, history) {
        it.succeededToday.sensorSamples to it.failedToday.sensorAttempts
    }
    if (R.string.kind_battery in kinds) dailyTable(R.string.kind_battery, history) {
        it.succeededToday.batterySamples to it.failedToday.batteryAttempts
    }
}

/** A problem the participant may need to act on, or a plain fact that asks nothing of them. */
internal enum class UploadNoticeTone(val symbol: Int, val tone: Tone) {
    PROBLEM(R.drawable.symbol_warning, Tone.ATTENTION),
    FACT(R.drawable.symbol_dns, Tone.NORMAL),
}

internal fun LinearLayout.uploadNotice(message: String, style: UploadNoticeTone = UploadNoticeTone.PROBLEM) {
    val lines = message.lines().filter(String::isNotBlank)
    if (lines.isEmpty()) return
    if (lines.size > 1) section(lines.first())
    panel {
        for (text in if (lines.size > 1) lines.drop(1) else lines) row {
            orientation = LinearLayout.HORIZONTAL
            addView(chip(style.symbol, style.tone))
            weighted(label(text, R.style.Chronicle_ReadingBody), start = true)
        }
    }
}
