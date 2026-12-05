package com.openlattice.chronicle.services.notifications

import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.StatusBarNotification
import android.util.Log
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.NotificationEventType
import com.openlattice.chronicle.collection.audio.AudioCaptureController
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.ResearchWriteRequest
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.NotificationActivitySampleEntry
import com.openlattice.chronicle.storage.capturedMillis
import com.openlattice.chronicle.storage.notificationActivitySampleDao
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import com.openlattice.chronicle.collection.state.ResearchErasureFence

class NotificationListener : NotificationListenerService(), ResearchErasureFence.Companion.Observer {


    override fun eraseResearchObservations() {
        ioExecutor.shutdownNow()
        ioExecutor = Executors.newSingleThreadExecutor()
    }

    // Hosts the mic-free app-audio capture; alive only while notification access is granted.
    private val audioController by lazy { AudioCaptureController(applicationContext) }

    // Notification-activity Room writes must stay off the main thread (onNotification* run on it).
    private var ioExecutor = Executors.newSingleThreadExecutor()

    init {
        ResearchErasureFence.registerObserver(this, setOf(AndroidCollectionSource.NOTIFICATION_ACTIVITY))
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        executeIo("audio registration") { runCatching { audioController.register() }
            .onFailure { Log.w(javaClass.name, "Failed to start audio capture", it) } }
    }

    override fun onListenerDisconnected() {
        executeIo("audio teardown") { runCatching { audioController.unregister() }
            .onFailure { Log.w(javaClass.name, "Failed to stop audio capture", it) } }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return

        recordNotificationActivity(sbn, NotificationEventType.POSTED)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        recordNotificationActivity(sbn, NotificationEventType.REMOVED)
    }

    /**
     * Content-free `android_notification_activity` capture: package + Android category + flags only — never
     * the notification's title, text, or any free-form payload. Gated; persists off the main thread.
     */
    private fun recordNotificationActivity(sbn: StatusBarNotification, eventType: NotificationEventType) {
        val origin = ResearchPersistenceGate.captureObservation(applicationContext, AndroidCollectionSource.NOTIFICATION_ACTIVITY)
        if (!origin.isCurrent()) return
        val expectedOwner = ResearchPersistenceGate.captureOwner(applicationContext)
        val observedAt = OffsetDateTime.now(ZoneOffset.UTC).toString()
        val pkg = sbn.packageName ?: return
        val category = sbn.notification?.category
        val ongoing = sbn.isOngoing
        val ranking = Ranking()
        val importance = runCatching {
            if (currentRanking.getRanking(sbn.key, ranking)) ranking.importance else null
        }.onFailure {
            Log.w(javaClass.name, "Notification ranking unavailable", it)
        }.getOrNull()
        executeIo("notification-activity capture") {
            runCatching {
                val entry = NotificationActivitySampleEntry(
                    id = UUID.randomUUID().toString(),
                    timestamp = observedAt,
                    timezone = ZoneId.systemDefault().id,
                    eventType = eventType.name,
                    packageName = pkg,
                    category = category,
                    ongoing = ongoing,
                    importance = importance,
                )
                origin.persist {
                    ResearchPersistenceGate.persistIfCollecting(
                        applicationContext,
                        ResearchWriteRequest(
                            moduleId = AndroidCollectionSource.NOTIFICATION_ACTIVITY,
                            expectedOwner = expectedOwner,
                            onRefused = { count ->
                                LocalUploadDiagnosticsStore.of(applicationContext).recordOperational(
                                    LocalUploadModuleFamily.NOTIFICATION,
                                    LocalOperationalIssue.COLLECTION_GATE_DROPPED, count,
                                )
                            },
                        ),
                    ) {
                        ChronicleDb.getInstance(applicationContext)
                            .notificationActivitySampleDao()
                            .insertAll(origin.outsideCaptureWindows(listOf(entry)) { capturedMillis(it.timestamp) })
                    }
                }
            }.onFailure { Log.w(javaClass.name, "Notification-activity capture failed", it) }
        }
    }

    private fun executeIo(label: String, block: () -> Unit) {
        try {
            ioExecutor.execute {
                runCatching(block)
                    .onFailure { Log.w(javaClass.name, "$label failed", it) }
            }
        } catch (error: RejectedExecutionException) {
            Log.w(javaClass.name, "$label rejected because listener is stopping", error)
        }
    }

    override fun onDestroy() {
        ResearchErasureFence.unregisterObserver(this)
        runCatching { audioController.unregister() }
            .onFailure { Log.w(javaClass.name, "Failed to stop audio capture during destroy", it) }
        ioExecutor.shutdown()
        super.onDestroy()
    }
}

/** Private namespace for Chronicle's own identify-user notification; never match ID alone. */
