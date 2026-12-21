package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.BatteryHealth
import com.openlattice.chronicle.collection.BatteryPlugType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.HealthMetricType
import com.openlattice.chronicle.collection.NetworkTransport
import com.openlattice.chronicle.collection.battery.BatteryReading
import com.openlattice.chronicle.collection.battery.BatterySampleSource
import com.openlattice.chronicle.collection.battery.BatteryTelemetryCollectionModule
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.device.AndroidDeviceSettingsSource
import com.openlattice.chronicle.collection.device.ConnectivityStateCollectionModule
import com.openlattice.chronicle.collection.device.ConnectivityStateReading
import com.openlattice.chronicle.collection.device.ConnectivityStateSource
import com.openlattice.chronicle.collection.device.DeviceSettingsCollectionModule
import com.openlattice.chronicle.collection.device.DeviceSettingsSource
import com.openlattice.chronicle.collection.device.HealthMetricCollectionModule
import com.openlattice.chronicle.collection.device.HealthMetricReading
import com.openlattice.chronicle.collection.device.HealthMetricSource
import com.openlattice.chronicle.collection.sink.BatterySampleSink
import com.openlattice.chronicle.collection.sink.ConnectivityStateSampleSink
import com.openlattice.chronicle.collection.sink.DeviceSettingsSampleSink
import com.openlattice.chronicle.collection.sink.HealthMetricSampleSink
import com.openlattice.chronicle.collection.usage.DaoUsagePollCheckpointStore
import com.openlattice.chronicle.collection.usage.UsageModulePersistence
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.preferences.PARTICIPANT_ID
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.collection.usageLogSource
import java.util.UUID
import com.openlattice.chronicle.storage.healthMetricSampleDao
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResearchCaptureErasureTest : ResearchErasureTestFixture() {
    @Test fun everyProducerFamilyRejectsCapturedAdmissionAfterDiscardAndReacceptance() {
        val families = listOf(AndroidCollectionSource.BATTERY, AndroidCollectionSource.CONNECTIVITY,
            AndroidCollectionSource.DEVICE_SETTINGS, AndroidCollectionSource.HEALTH_CONNECT, AndroidCollectionSource.USAGE_EVENTS,
            AndroidCollectionSource.SENSOR_ACCELEROMETER, AndroidCollectionSource.SLEEP_SEGMENTS, AndroidCollectionSource.ACTIVITY_RECOGNITION,
            AndroidCollectionSource.NOTIFICATION_ACTIVITY, AndroidCollectionSource.ACCESSIBILITY_INTERACTION,
            AndroidCollectionSource.DEVICE_LIFECYCLE)
        families.forEach { module ->
            val origin = ResearchPersistenceGate.captureObservation(context, module)
            eraseAndReaccept(module)
            assertFalse(module.id, origin.persist { db.queueEntryData().insertEntry(row()) })
        }
        assertEquals(0, db.queueEntryData().getSize())
    }

    @Test fun batteryAcquisitionSuspendedThroughErasureCannotRecreateItsRow() {
        val source = proxy(BatterySampleSource::class.java) {
            eraseAndReaccept(AndroidCollectionSource.BATTERY)
            BatteryReading(72, BatteryChargingState.DISCHARGING, BatteryPlugType.UNPLUGGED, 305, 4050, BatteryHealth.GOOD)
        }
        val module = BatteryTelemetryCollectionModule(BatterySampleSink(db.batterySampleDao(),
            ResearchPersistenceGate.guard(context, AndroidCollectionSource.BATTERY)), source, { true })
        assertTrue(module.sample() is ModuleResult.Skipped)
        assertEquals(0, db.batterySampleDao().count())
    }

    @Test fun otherPullFamiliesRejectErasureDuringAcquisition() {
        val connectivity = ConnectivityStateCollectionModule(ConnectivityStateSampleSink(db.connectivityStateSampleDao(),
            ResearchPersistenceGate.guard(context, AndroidCollectionSource.CONNECTIVITY)),
            proxy(ConnectivityStateSource::class.java) {
                eraseAndReaccept(AndroidCollectionSource.CONNECTIVITY)
                ConnectivityStateReading(NetworkTransport.WIFI, true, false, true)
            }, { true })
        val reading = AndroidDeviceSettingsSource(context).read()
        val settings = DeviceSettingsCollectionModule(DeviceSettingsSampleSink(db.deviceSettingsSampleDao(),
            ResearchPersistenceGate.guard(context, AndroidCollectionSource.DEVICE_SETTINGS)), proxy(DeviceSettingsSource::class.java) {
                eraseAndReaccept(AndroidCollectionSource.DEVICE_SETTINGS); reading
            }, { true })
        val health = HealthMetricCollectionModule(HealthMetricSampleSink(db.healthMetricSampleDao(),
            ResearchPersistenceGate.guard(context, AndroidCollectionSource.HEALTH_CONNECT)), proxy(HealthMetricSource::class.java) {
                eraseAndReaccept(AndroidCollectionSource.HEALTH_CONNECT)
                listOf(HealthMetricReading(HealthMetricType.STEPS, 42.0, "count", 1, 2, null))
            }, { true }, persistLease = { it() })
        val results = listOf(connectivity.sample(), settings.sample(), health.sample())
        assertTrue(results.toString(), results.all { it is ModuleResult.Skipped })
        assertEquals(0, db.connectivityStateSampleDao().count())
        assertEquals(0, db.deviceSettingsSampleDao().count())
        assertEquals(0, db.healthMetricSampleDao().count())
    }

    @Test fun capturedProducerAdmissionsCannotEnterAReplacementEnrollmentWithoutEpochReuse() {
        val admissions = AndroidCollectionSource.values().filter { it.active }.associateWith {
            ResearchPersistenceGate.captureObservation(context, it)
        }
        val previous = owner
        stopOnPersistenceWorker {
            db.uploadServerDao().delete(previous.id)
            db.uploadServerDao().insert(previous.copy(id = 0, participantId = "participant-B", createdAt = OffsetDateTime.now().toString()))
            prefs.edit().putString(PARTICIPANT_ID, "participant-B").commit()
        }
        admissions.forEach { (module, admission) -> assertFalse(module.id, admission.persist { db.queueEntryData().insertEntry(row()) }) }
        assertEquals(0, db.queueEntryData().getSize())
    }

    /**
     * One usage-log read gives each data type its own rows (contract section 2): App Usage keeps its types whatever the
     * others' consent; Settings History, Notifications, System Events and In-App Sections get rows only once accepted,
     * and erasing each removes its own rows and leaves App Usage's.
     */
    @Test fun usageRowsFollowTheirOwnSourceAtCapture() {
        val device = AndroidCollectionSource.DEVICE_SETTINGS
        val notifications = AndroidCollectionSource.NOTIFICATIONS
        val lifecycle = AndroidCollectionSource.DEVICE_LIFECYCLE
        val sections = AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS
        AndroidCollectionSource.entries.filter { it.active && it != AndroidCollectionSource.USAGE_EVENTS }
            .forEach { consent(it, ParticipantDecision.ACCEPTED, enabled = false) }
        val types = (0..31).toList() + 999
        val app = types.filter { usageLogSource(it, originalChronicle = false) == AndroidCollectionSource.USAGE_EVENTS }
            .map { "app" to it }
        var last = RoutedUsageRows()
        fun routed(): List<Pair<String, Int>> {
            val rows = types.map { event(System.currentTimeMillis() + 1_000).copy(eventType = it, clientEventId = UUID.randomUUID()) }
            val scopes = ResearchPersistenceGate.usageOwnerScopes(context)
            last = routeUsageRows(rows) { owner, at -> scopes[owner]?.admits(at) == true }
            return last.appUsage.map { "app" to it.eventType } + last.inAppSections.map { "section" to it.eventType } +
                last.systemEvents.map { "system" to it.eventType } + last.settings.map { "settings" to 5 } +
                last.notifications.map { "notification" to it.eventType }
        }
        assertEquals(app, routed())
        consent(device, ParticipantDecision.ACCEPTED)
        consent(notifications, ParticipantDecision.DECLINED)
        val withSettings = app + ("settings" to 5)
        assertEquals(withSettings, routed())
        consent(notifications, ParticipantDecision.ACCEPTED)
        val withNotifications = withSettings + listOf(10, 12).map { "notification" to it }
        assertEquals(withNotifications, routed())
        consent(lifecycle, ParticipantDecision.ACCEPTED)
        val system = listOf(15, 16, 17, 18, 26, 27, 28, 29).map { "system" to it }
        assertEquals(app + system + listOf("settings" to 5) + listOf(10, 12).map { "notification" to it }, routed())
        consent(sections, ParticipantDecision.ACCEPTED)
        assertEquals(app + listOf(1, 2, 23).map { "section" to it } + system + listOf("settings" to 5) +
            listOf(10, 12).map { "notification" to it }, routed())

        onPersistenceWorker { db.runInTransaction { writeRoutedUsageRows(db, last, null, null) } }
        assertEquals(ModuleResult.Ok(1), ResearchPersistenceGate.usageSink(context)
            .write(listOf(QueueEntry(5, 5, JsonSerializer.serializeQueueEntry(last.appUsage)))))
        fun count(table: UploadQueueTable) = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM ${table.tableName}")
            .use { it.moveToFirst(); it.getInt(0) }
        val typed = listOf(UploadQueueTable.IN_APP_SECTIONS, UploadQueueTable.SYSTEM_EVENTS, UploadQueueTable.DEVICE_SETTINGS,
            UploadQueueTable.NOTIFICATIONS)
        assertEquals(listOf(3, 8, 1, 2), typed.map(::count))

        eraseAndReaccept(device)
        eraseAndReaccept(notifications)
        eraseAndReaccept(lifecycle)
        eraseAndReaccept(sections)
        assertEquals(listOf(0, 0, 0, 0), typed.map(::count))
        val stored = db.queueEntryData().getNextEntries(10).single { it.id == 5L }
        assertEquals(app.map { it.second }, JsonSerializer.deserializeQueueEntry(stored.data).map { (it as ExtractedUsageEvent).eventType })
    }

    @Test fun usageReadStartsAtTheNewAcceptanceAndRefusalCannotResurrectItsOldCheckpoint() {
        val module = AndroidCollectionSource.USAGE_EVENTS
        val oldScope = ResearchPersistenceGate.observationScope(context, module)!!
        val oldCheckpoint = DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), oldScope.key, oldScope.floorMillis)
        oldCheckpoint.commitPollTimestamp(10)
        val oldSink = ResearchPersistenceGate.usageSink(context)
        eraseAndReaccept(module)
        val scope = ResearchPersistenceGate.observationScope(context, module)!!
        val checkpoint = DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), scope.key, scope.floorMillis)
        assertEquals(fence.floor(module), checkpoint.readPreviousPollTimestamp())
        assertFalse(UsageModulePersistence.persist(listOf(row()), 100, oldSink, oldCheckpoint::commitPollTimestamp,
            { db.runInTransaction(it) }))
        assertEquals(fence.floor(module), checkpoint.readPreviousPollTimestamp())
        assertEquals(0, db.queueEntryData().getSize())
    }

    @Test fun temporaryUsageClosureRetainsWindowAndReacceptanceKeepsItsEpochFloor() {
        val module = AndroidCollectionSource.USAGE_EVENTS
        stopOnPersistenceWorker {
            fence.erase(setOf(module), durableIntent = false, now = 500)
            fence.accepted(setOf(module), now = 1_000)
        }
        val scope = ResearchPersistenceGate.observationScope(context, module)!!
        val checkpoint = DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), scope.key, scope.floorMillis)
        checkpoint.commitPollTimestamp(2_000)
        val captured = ResearchPersistenceGate.usageSink(context)
        consent(module, ParticipantDecision.ACCEPTED, enabled = false)
        assertFalse(UsageModulePersistence.persist(listOf(row()), 3_000, captured, checkpoint::commitPollTimestamp,
            { db.runInTransaction(it) }))
        assertEquals(2_000L, checkpoint.readPreviousPollTimestamp())
        stopOnPersistenceWorker { fence.accepted(setOf(module), now = 4_000) }
        consent(module, ParticipantDecision.ACCEPTED)
        assertEquals(1_000L, fence.floor(module))
        assertTrue(UsageModulePersistence.persist(listOf(row()), 3_000, captured, checkpoint::commitPollTimestamp,
            { db.runInTransaction(it) }))
        assertEquals(3_000L, checkpoint.readPreviousPollTimestamp())
    }

    @Test fun localRecoveryDuringAnAdmittedUsageWriteRollsBackTheCursor() {
        val scope = checkNotNull(ResearchPersistenceGate.observationScope(context, AndroidCollectionSource.USAGE_EVENTS))
        val checkpoint = DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), scope.key, scope.floorMillis)
        val captured = ResearchPersistenceGate.usageSink(context)
        val event = event(System.currentTimeMillis() - 1_000)
        val observed = row(event)
        val start = event.timestamp.toInstant().toEpochMilli()
        val end = start + 1
        checkpoint.commitPollTimestamp(start)

        val attempt = runCatching {
            UsageModulePersistence.persist(
                prepareEntries = {
                    // This nonblocking failure boundary can run while a writer holds the admission lease.
                    ResearchPersistenceGate.closeForPersistenceFailure()
                    listOf(observed)
                },
                currentPollTimestamp = end,
                sink = captured,
                commitCheckpoint = checkpoint::commitPollTimestamp,
                transaction = { db.runInTransaction(it) },
            )
        }
        assertEquals(0, db.queueEntryData().getSize())
        assertEquals("The reader must be able to query this event again", start, checkpoint.readPreviousPollTimestamp())
        assertTrue(ResearchPersistenceGate.isStorageFailure(checkNotNull(attempt.exceptionOrNull())))

        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        assertTrue(UsageModulePersistence.persist(listOf(observed), end, captured, checkpoint::commitPollTimestamp,
            { db.runInTransaction(it) }))
        assertEquals(end, checkpoint.readPreviousPollTimestamp())
        val stored = db.queueEntryData().getNextEntries(10).flatMap { JsonSerializer.deserializeQueueEntry(it.data) }
        assertEquals(listOf(event.clientEventId), stored.filterIsInstance<ExtractedUsageEvent>().map { it.clientEventId })
    }

    @Test fun finalUsageInsertionRedactsOptionalFieldsCapturedBeforeTheirErasure() {
        val captured = ResearchPersistenceGate.usageSink(context)
        val observed = row()
        eraseAndReaccept(AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS)
        eraseAndReaccept(AndroidCollectionSource.USER_IDENTIFICATION)
        assertEquals(ModuleResult.Ok(1), captured.write(listOf(observed)))
        val stored = JsonSerializer.deserializeQueueEntry(db.queueEntryData().getEntriesAfter(Long.MIN_VALUE, Long.MIN_VALUE, 10).single().data)
            .single() as ExtractedUsageEvent
        assertNull(stored.activityClass)
        assertEquals("", stored.user)
    }
}
