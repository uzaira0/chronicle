package com.openlattice.chronicle.services.upload

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import com.openlattice.chronicle.EnrollmentInvitation
import com.openlattice.chronicle.EnrollmentRecoveryManager
import com.openlattice.chronicle.EnrollmentRecoveryResult
import com.openlattice.chronicle.WizardStep
import com.openlattice.chronicle.collection.state.CollectionLoopCoordinator
import com.openlattice.chronicle.reserveEnrollment
import com.openlattice.chronicle.security.InvitedServerCa
import com.openlattice.chronicle.security.parseInvitedCa
import com.openlattice.chronicle.utils.Utils
import com.openlattice.chronicle.utils.recoverCallFailure
import org.json.JSONObject
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.api.CollectedUploadHeaders
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionPersistenceGuard
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.preferences.SensorSettings
import com.openlattice.chronicle.sensor.SensorBurst
import com.openlattice.chronicle.sensor.SensorUpload
import com.openlattice.chronicle.services.sensors.SensorBursts
import com.openlattice.chronicle.services.sensors.toAndroidSensorSample
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.serializeMalformedRow
import java.io.File
import java.io.UncheckedIOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import okio.Buffer

/** The isolated test enrollment owns its own database. Never enumerate or drain other captures. */
internal class LiveSensorHour(private val context: Context, args: Bundle) {
    private val db: ChronicleDb
    private val owner: UploadServerEntity
    private val study: UUID
    private val device: UUID
    private val lineage: String
    private val output: File
    private val receipts: File
    private val records: File
    private var accepted = 0
    private var previousSequence = 0L
    private var authorization: Pair<Int, Long>? = null

    init {
        check(context.packageName == "com.bcm.chronicle.queueproof1213")
        db = ChronicleDb.getInstance(context)
        study = if (args.getString("enrollSensorHour") == "true") {
            enroll()
        } else {
            check(args.getString("edgeParticipant") == "tablet-debug-pg19")
            UUID.fromString(checkNotNull(args.getString("edgeStudy")))
        }
        owner = checkNotNull(exactActiveEnrollmentServer(context, db))
        check(owner.url == "https://127.0.0.1:8082" && owner.studyId == study.toString() &&
            owner.participantId == "tablet-debug-pg19")
        check(ResearchPersistenceGate.awaitAuthorization(context, 30_000))
        val settings = SensorSettings(context)
        val accel = AndroidSensorType.accelerometer
        val light = AndroidSensorType.light
        check(settings.getConfiguredSensors() == setOf(accel, light))
        check(settings.getSamplingRateHz(accel) == 5 && settings.getSamplingRateHz(light) == 1)
        check(settings.getDutyCycleActiveSeconds(accel) == settings.getDutyCyclePeriodSeconds(accel))
        check(settings.getDutyCycleActiveSeconds(light) >= 20)
        check(admit(accel).validate() && admit(light).validate())
        lineage = withFreshStatus { it }
        // The server derives a public device UUID before generating export IDs. Neither device ID is exported here.
        device = UUID.nameUUIDFromBytes("$study:${owner.participantId}:${owner.sourceRandomDeviceId}".toByteArray())
        output = File(context.filesDir, "hour-live")
        check(output.mkdir())
        receipts = File(output, "receipts.tsv")
        records = File(output, "records.tsv")
        receipts.writeText(listOf("file", "source", "capture_seq", "settings_version", "decision_seq", "generation",
            "lineage", "accepted_lsn", "zone", "offset_seconds", "readings", "sha256").joinToString("\t", postfix = "\n"))
        records.writeText("file\tposition\tqueue_id\texpected_sample_id\ttimestamp\taccuracy\n")
    }

    // An opt-in disposable test invitation is passed through run-as, never instrumentation arguments.
    private fun enroll(): UUID {
        val file = File(context.filesDir, "tablet.json")
        val fixture = try {
            check(file.length() in 1..32_768L)
            JSONObject(file.readText())
        } finally {
            check(file.delete())
        }
        val url = fixture.getString("serverUrl")
        val participant = fixture.getString("participantId")
        check(url == "https://127.0.0.1:8082" && participant == "tablet-debug-pg19")
        val id = UUID.fromString(fixture.getString("studyId"))
        val code = fixture.getString("accessCode")
        val existing = db.uploadServerDao().getAll()
        if (existing.isNotEmpty()) {
            val row = existing.single()
            check(row.studyId == id.toString() && row.participantId == participant && row.url == url)
            if (!row.enrollmentSetupComplete) recoverEnrollment()
            return id
        }
        InvitedServerCa.replace(context, url, checkNotNull(parseInvitedCa(fixture.getString("serverCa"))))
        val preview = UploadWorker.getChronicleStudyApi(url).getEnrollmentPreview(id, participant, code)
        val manifest = preview.manifest
        check(manifest.studyId == id && manifest.participantId == participant &&
            Utils.normalizeTrustedServerUrl(manifest.serverOrigin) == url)
        val coordinator = CollectionLoopCoordinator(context)
        check(coordinator.availability.requiredUnavailableSources(manifest.collectionSettings).isEmpty())
        val plan = coordinator.consentPlanFor(manifest.collectionSettings)
        val sensors = setOf(AndroidCollectionSource.forSensor(AndroidSensorType.accelerometer),
            AndroidCollectionSource.forSensor(AndroidSensorType.light))
        check(sensors.containsAll(plan.required) && (plan.required + plan.optional).containsAll(sensors))
        val reviewed = WizardStep.Reviewed(EnrollmentInvitation(id, participant, url, code), preview)
        reserveEnrollment(context, reviewed.submission(context, sensors, plan.optional.toSet() - sensors))
        recoverEnrollment()
        return id
    }

    private fun recoverEnrollment() {
        val transient = setOf(EnrollmentRecoveryResult.PENDING_RETRY_REQUIRED,
            EnrollmentRecoveryResult.RETRY_REQUIRED, EnrollmentRecoveryResult.STATUS_UNAVAILABLE)
        var result = EnrollmentRecoveryManager.resumeIfNeeded(context)
        var retries = 0
        while (result in transient && retries++ < 12) {
            Thread.sleep(5_000)
            result = EnrollmentRecoveryManager.resumeIfNeeded(context)
        }
        check(result == EnrollmentRecoveryResult.COMPLETED) { "Enrollment recovery: $result" }
    }

    fun admit(type: AndroidSensorType): CollectionPersistenceGuard {
        val source = AndroidCollectionSource.forSensor(type)
        check(ResearchPersistenceGate.collectsNow(context, source))
        return ResearchPersistenceGate.captureObservation(context, source)
    }

    // A scheduled uploader can hold the queue longer than an interactive read lease. Leave
    // both locks before retrying a failed poll. Recheck owner, policy and lineage on every try.
    // Only a poll can be retried here: no row has been persisted or submitted on that path.
    private fun <T : Any> withFreshStatus(operation: (String) -> T): T {
        val start = SystemClock.elapsedRealtime()
        var retries = 0
        while (true) {
            val result = checkNotNull(ResearchPersistenceGate.runIfExpectedOwner(context, owner) {
                UploadQueueSingleFlight.withExclusiveMutation {
                    val poll = try {
                        status()
                    } catch (failure: UncheckedIOException) {
                        if (retries++ >= 12 || SystemClock.elapsedRealtime() - start >= 240_000) throw failure
                        return@withExclusiveMutation Result.failure<T>(failure)
                    }
                    Result.success(operation(poll))
                }
            })
            if (result.isSuccess) return result.getOrThrow()
            Thread.sleep(1_000)
        }
    }

    private fun status(): String {
        val (status, backup) = BackupResponse.read {
            UploadWorker.getChronicleStudyApi(owner.url).getDeviceParticipationStatus(study, owner.participantId,
                owner.sourceRandomDeviceId, checkNotNull(owner.apiKey))
        }
        check(status.participationStatus == ParticipationStatus.ENROLLED && status.hardStop == null &&
            status.captureWindows.isEmpty())
        check(backup != null && backup.protobuf && backup.release == false)
        return checkNotNull(backup.lineage)
    }

    fun upload(stem: String, type: AndroidSensorType, rows: List<SensorSampleEntry>, origin: CollectionPersistenceGuard) =
        withFreshStatus { current ->
            val source = AndroidCollectionSource.forSensor(type)
            check(origin.validate() && ResearchPersistenceGate.collectsNow(context, source))
            check(current == lineage && ResearchErasureFence(context).queuedCaptureWindows().empty)
            check(origin.persist { db.sensorSampleDao().insertAll(rows) })
            send(stem, source, rows)
        }

    private fun send(stem: String, source: AndroidCollectionSource, rows: List<SensorSampleEntry>): ByteArray {
        val ids = rows.map { it.id }
        val stored = db.sensorSampleDao().getByIds(ids).associateBy { it.id }
        val evidence = db.uploadQueueEvidenceDao().get("SENSOR", ids).associateBy { it.rowId }
        val (revision, decision) = authorizedDecision(ids, evidence)
        val encoder = SensorBursts(db)
        val body = encoder.encode(ids.map { stored.getValue(it).toAndroidSensorSample(true) })
        val wire = Buffer().also(body::writeTo).readByteArray()
        val burst = SensorUpload.parseFrom(wire).burstsList.single()
        check(burst.captureSeq > previousSequence)
        val headers = CollectedUploadHeaders(owner.sourceRandomDeviceId, owner.apiKey, revision, decision).toMap()
        val (receipt, mark) = submit(headers, body, revision, decision)
        check(mark != null && mark.lineage == lineage && mark.accepted != null && mark.release == false)
        val entry = receipt.accepted.single()
        check(receipt.settingsVersion == revision && receipt.discarded.isEmpty() && entry.trimmed == 0)
        check(entry.source == source.id && entry.captureSeq == burst.captureSeq)
        check(encoder.receipt(receipt).acceptedIds == ids.map(UUID::fromString).toSet())
        keepAccepted(source, ids, stored, evidence, revision to decision, mark)
        previousSequence = burst.captureSeq
        val generation = ResearchErasureFence(context).generation(source)
        val digest = MessageDigest.getInstance("SHA-256").digest(wire).joinToString("") { "%02x".format(it) }
        receipts.appendText(listOf("$stem.pb", entry.source, entry.captureSeq, receipt.settingsVersion, decision,
            generation, lineage, mark.accepted, burst.timezone, burst.offsetSeconds, ids.size, digest).joinToString("\t") + "\n")
        records.appendText(sampleRecords(stem, ids, stored, burst, entry.captureSeq))
        accepted++
        return wire
    }

    /** The one decision every row was captured under: delivered, not held, and the same for the whole hour. */
    private fun authorizedDecision(ids: List<String>, evidence: Map<String, UploadQueueEvidence>): Pair<Int, Long> {
        val (revision, decision) = ids.map { id ->
            val row = evidence.getValue(id)
            checkNotNull(row.settingsVersion) to checkNotNull(row.decisionSeq)
        }.distinct().single()
        check(revision > 0 && decision > 0 && db.decisionDelivered(owner, revision, decision))
        check(!db.decisionHeld(owner, revision, decision))
        if (authorization == null) {
            check(db.decisionReceipt(owner, revision, decision) != null) { "Missing signed enrollment decision" }
            authorization = revision to decision
        }
        check(authorization == (revision to decision)) { "Consent or settings changed during capture" }
        return revision to decision
    }

    /**
     * Sends the burst; a refused decision the server does not know is held. Any call failure fails the hour, after
     * exactly one retry of the frozen body and original sequence under the same lease when the transport failed.
     */
    private fun submit(headers: Map<String, String>, body: CollectedUploadBody<AndroidSensorSample>, revision: Int, decision: Long) =
        recoverCallFailure({
            val api = RestrictedUploadApiFactory.get(owner.url)
            fun submit() = BackupResponse.read {
                api.uploadSensorBursts(study, owner.participantId, headers, body)
            }
            try {
                submit()
            } catch (_: UncheckedIOException) {
                submit()
            }
        }) { failure ->
            val status = uploadHttpStatus(failure)
            if (status == 400 && isDecisionUnknown(status, serverErrorBody(failure))) {
                db.holdUnknownDecision(owner, revision, decision)
            }
            error("Live burst refused (HTTP $status)")
        }

    /** Moves the accepted rows from the pending queue into backup holds; normal backup coverage owns release. */
    private fun keepAccepted(
        source: AndroidCollectionSource,
        ids: List<String>,
        stored: Map<String, SensorSampleEntry>,
        evidence: Map<String, UploadQueueEvidence>,
        authorized: Pair<Int, Long>,
        mark: BackupResponse,
    ) = db.runInTransaction {
        val (revision, decision) = authorized
        val holds = BackupHolds(db, owner)
        check(holds.observe(mark, upload = true) && !db.decisionHeld(owner, revision, decision))
        for (id in ids) {
            val row = stored.getValue(id)
            val key = "SENSOR:$id"
            holds.save(BackupRow(key, key, 0, listOf(source)), row.timestamp, serializeMalformedRow(row),
                revision, decision, mark, evidence.getValue(id))
        }
        // Only the accepted test rows leave the pending queue. Normal backup coverage owns release.
        db.sensorSampleDao().deleteByIds(ids)
    }

    private fun sampleRecords(
        stem: String,
        ids: List<String>,
        stored: Map<String, SensorSampleEntry>,
        burst: SensorBurst,
        captureSeq: Long,
    ) = buildString {
        for ((position, id) in ids.withIndex()) {
            // SensorExportReading.sampleId uses big-endian UUID, source, capture sequence and zero-based position.
            val key = ByteBuffer.allocate(32).putLong(device.mostSignificantBits).putLong(device.leastSignificantBits)
                .putInt(burst.sourceValue).putLong(captureSeq).putInt(position)
            appendLine(listOf("$stem.pb", position, id, UUID.nameUUIDFromBytes(key.array()),
                stored.getValue(id).timestamp, burst.getAccuracy(position)).joinToString("\t"))
        }
    }

    fun complete(bursts: Int, elapsedNs: Long) {
        check(bursts > 0 && accepted == bursts)
        File(output, "complete.tsv").writeText("bursts\telapsed_ns\n$accepted\t$elapsedNs\n")
    }
}
