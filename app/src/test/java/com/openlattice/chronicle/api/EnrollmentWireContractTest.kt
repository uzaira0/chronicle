package com.openlattice.chronicle.api

import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.recoveryEndMessage
import com.openlattice.chronicle.generated.EnrollmentAttemptContracts
import android.app.Application
import android.os.Build
import com.openlattice.chronicle.EnrollmentRecoveryResult
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.collection.state.PendingCollectionAckRecord
import com.openlattice.chronicle.collection.state.enrollmentModulePartition
import com.openlattice.chronicle.enrollmentRefusal
import com.openlattice.chronicle.generateProposedEnrollmentApiKey
import com.openlattice.chronicle.preferences.getDevice
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.services.upload.BackupResponse
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.utils.Utils
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.openlattice.chronicle.BuildConfig

/**
 * The production [ChronicleStudyApi] (Retrofit, Moshi, the Chronicle call adapter, the real OkHttp
 * client) against an HTTP server. Header names, paths, bodies and the server's error envelope are written out here as
 * the server defines them (StudyController, ApiError, ChronicleFields, ChronicleHeaders), not taken from the client.
 * With CHRONICLE_ANDROID_ENROLL_DIR set, the captured requests are written there for the server-side replay.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class EnrollmentWireContractTest {
    private lateinit var server: MockWebServer
    private lateinit var api: ChronicleStudyApi
    private val study = UUID.fromString("7a1c4e9e-2f0b-4b8e-9d55-0c1f4a2b3c4d")
    // Spaces, a slash and accents must survive as one path segment.
    private val participant = "Señora P/7 ñ"
    private val code = "A".repeat(64)
    private val digest = "0123456789abcdef".repeat(4)
    private val attempt = "00000000-0000-4000-8000-000000000008"
    private val device = "00000000-0000-4000-8000-000000000007"
    private val proposed = "ck_AAAAAAAA_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

    @Before fun start() {
        server = MockWebServer().apply { start() }
        api = Utils.createRetrofitAdapter(server.url("/").toString()).create(ChronicleStudyApi::class.java)
    }

    @After fun stop() = server.shutdown()

    private fun respond(status: Int, body: String) =
        server.enqueue(MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body))

    /** The server's ApiError envelope (Jackson, NON_NULL). */
    private fun apiError(status: Int, error: String, code: String? = null) = JSONObject()
        .put("status", status).put("error", error).put("message", "refused").put("errorId", UUID.randomUUID().toString())
        .put("timestamp", "2026-10-30T12:00:00-03:00").put("path", "/chronicle/v4/study/{studyId}/participant/{participantId}/enroll")
        .apply { code?.let { put("code", it) } }.toString()

    private fun export(name: String, request: RecordedRequest) {
        val dir = System.getenv("CHRONICLE_ANDROID_ENROLL_DIR")?.let(::File) ?: return
        dir.mkdirs()
        File(dir, "$name.json").writeText(JSONObject()
            .put("method", request.method).put("path", request.path)
            .put("headers", JSONObject(request.headers.names().associateWith { request.headers[it] }))
            .put("body", request.body.readUtf8()).toString(2))
    }

    private fun enroll() = api.enroll(study, participant, device, getDevice(), code, digest, attempt, proposed)

    private fun encodedPath(suffix: String) =
        "/chronicle/v4/study/$study/participant/Se%C3%B1ora%20P%2F7%20%C3%B1$suffix"

    @Test fun previewSendsTheCodeHeaderAndDecodesTheManifest() {
        val json = javaClass.getResource("/enrollment-preview.json")!!.readText()
        val preview = JSONObject(json)
        preview.getJSONObject("manifest").put("studyId", study.toString()).put("participantId", participant)
            .put("issuedAt", "2026-10-30T12:00:00-03:00").put("expiresAt", "2026-10-30T13:00:00-03:00")
        preview.put("manifestDigest", digest)
        respond(200, preview.toString())

        val decoded = api.getEnrollmentPreview(study, participant, code)

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        // The preview names the platform, so its manifest carries only the android projection.
        assertEquals(encodedPath("/enrollment-preview") + "?platform=android", request.path)
        assertEquals(code, request.getHeader("X-Chronicle-Enrollment-Code"))
        assertNull("no credential beyond the invitation code", request.getHeader("X-Api-Key"))
        assertEquals(digest, decoded.manifestDigest)
        assertEquals(study, decoded.manifest.studyId)
        assertEquals(participant, decoded.manifest.participantId)
        assertEquals(OffsetDateTime.parse("2026-10-30T15:00:00Z").toInstant(), decoded.manifest.issuedAt.toInstant())
    }

    @Test fun aPreviewWithAMalformedDigestIsRefusedNotTrusted() {
        val preview = JSONObject(javaClass.getResource("/enrollment-preview.json")!!.readText()).put("manifestDigest", digest.uppercase())
        respond(200, preview.toString())
        assertTrue(runCatching { api.getEnrollmentPreview(study, participant, code) }.isFailure)
    }

    /**
     * One enrollment, then the acknowledgment the app builds for it: the issued-enrollment row as
     * promotePendingEnrollment stores it, PendingCollectionAckRecord.from as reportEnrollmentDecisions calls it, and the report
     * call the retry queue makes. Both requests are exported from this one test, so they name the same device and key.
     */
    @Test fun enrollmentAndItsAcknowledgmentCarryOneDeviceKeyAndTheAuthoritativeEvidence() {
        respond(200, """{"chronicleId":"${UUID.randomUUID()}","enrollmentId":"${UUID.randomUUID()}","apiKey":"$proposed"}""")

        val response = enroll()

        val request = server.takeRequest()
        checkEnrollment(request)
        assertEquals("the issued key is the proposed one", proposed, response.apiKey)

        val manifest = checkNotNull(ChronicleJson.moshi.adapter(EnrollmentPreviewResponse::class.java)
            .fromJson(javaClass.getResource("/enrollment-preview.json")!!.readText())).manifest
        val enabled = setOf(AndroidCollectionSource.USAGE_EVENTS, AndroidCollectionSource.BATTERY,
            AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS, AndroidCollectionSource.UPLOAD_DIAGNOSTICS)
        val settings = manifest.collectionSettings.copy(sources = AndroidCollectionSource.entries.associateWith {
            AndroidSourceSetting(enabled = it in enabled, required = it == AndroidCollectionSource.USAGE_EVENTS)
        })
        // Diagnostics must be explicitly accepted before the acknowledgment can include them.
        val partition = enrollmentModulePartition(settings, availableSensorModules = emptySet(),
            accepted = setOf(AndroidCollectionSource.USAGE_EVENTS, AndroidCollectionSource.BATTERY,
                AndroidCollectionSource.UPLOAD_DIAGNOSTICS),
            declined = setOf(AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS))
        val settingsVersion = partition.settingsVersion
        val disclosureVersion = manifest.participantPolicy.version
        val enrolled = UploadServerEntity(name = "Pilot", url = server.url("/").toString(), studyId = study.toString(),
            participantId = participant, sourceRandomDeviceId = device, apiKey = response.apiKey,
            disclosureVersion = disclosureVersion, manifestDigest = digest)
        val acknowledgment = checkNotNull(PendingCollectionAckRecord.from(server = enrolled,
            accepted = partition.accepted, declined = partition.declined, unavailable = partition.unavailable,
            trigger = ConsentTrigger.ENROLLMENT,
            acknowledgedAt = OffsetDateTime.parse("2026-10-30T12:00:00-03:00"), settingsVersion = settingsVersion,
        ).toAcknowledgmentOrNull())
        respond(200, "{}")
        fun report(decision: com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment) =
            BackupResponse.readDecision(decision) {
                api.reportCollectionAck(UUID.fromString(enrolled.studyId), enrolled.participantId,
                    enrolled.sourceRandomDeviceId, enrolled.apiKey, decision)
            }.first
        assertNull(report(acknowledgment))

        val ack = server.takeRequest()
        checkAcknowledgment(ack, settingsVersion, disclosureVersion)
        export("enroll-request", request)
        export("collection-ack-request", ack)

        val sequenced = acknowledgment.copy(decisionSeq = Long.MAX_VALUE)
        val token = "v1." + "A_-Z".repeat(10)
        val reply = """{"msg":"OK","settingsVersion":$settingsVersion,"decisionSeq":${Long.MAX_VALUE},"receipt":"$token"}"""
        respond(200, reply)
        assertEquals(token, report(sequenced))
        assertEquals("v1", server.takeRequest().getHeader("X-Chronicle-Decision-Receipt"))
        respond(200, """{"msg":"Recorded"}""")
        assertNull(report(sequenced))
        for (bad in listOf(reply.replace(Long.MAX_VALUE.toString(), "1"),
            reply.replace("\"settingsVersion\":$settingsVersion", "\"settingsVersion\":0"),
            reply.replace(Long.MAX_VALUE.toString(), "\"1\""), reply.replace(token, token + "="),
            reply.replace(token, token + "AB"), reply.replace(token, token + "AAB"),
            reply.replace("\"msg\":\"OK\",", ""), reply.replace("OK", ""),
            reply.replace(token, "v1.AA"), reply.replace(token, "v2." + "A".repeat(40)),
            """{"receipt":"$token"}""", """{"synthetic_private_field":!}""")) {
            respond(200, bad)
            val failure = checkNotNull(runCatching { report(sequenced) }.exceptionOrNull())
            assertFalse(failure.stackTraceToString().contains("synthetic_private_field"))
        }
    }

    private fun checkEnrollment(request: RecordedRequest) {
        assertEquals("POST", request.method)
        assertEquals(encodedPath("/enroll"), request.path)
        assertEquals(device, request.getHeader("X-Chronicle-Random-Device-Id"))
        assertEquals(code, request.getHeader("X-Chronicle-Enrollment-Code"))
        assertEquals(digest, request.getHeader("X-Chronicle-Manifest-Digest"))
        assertEquals(attempt, request.getHeader("X-Chronicle-Enrollment-Attempt-Id"))
        assertEquals(proposed, request.getHeader("X-Chronicle-Proposed-Api-Key"))
        val body = JSONObject(request.body.clone().readUtf8())
        assertEquals("com.openlattice.chronicle.sources.AndroidDevice", body.getString("@class"))
        assertEquals(Build.DEVICE, body.getString("device"))
        assertEquals(Build.VERSION.CODENAME, body.getString("codename"))
        assertFalse(body.toString().contains(device))
        assertFalse(listOf("studyId", "participantId", "randomDeviceId").any(body::has))
        assertTrue(listOf("device", "model", "codename", "brand", "osVersion", "sdkVersion", "product").all(body::has))
    }

    private fun checkAcknowledgment(ack: RecordedRequest, settingsVersion: Int, disclosureVersion: String) {
        assertEquals("POST", ack.method)
        assertNull(ack.getHeader("X-Chronicle-Decision-Receipt"))
        assertEquals(encodedPath("/android/collection-ack"), ack.path)
        assertEquals(device, ack.getHeader("X-Chronicle-Random-Device-Id"))
        assertEquals(proposed, ack.getHeader("X-Api-Key"))
        val sent = JSONObject(ack.body.clone().readUtf8())
        fun ids(key: String) = sent.getJSONArray(key).let { a: JSONArray -> List(a.length()) { a.getString(it) }.toSet() }
        assertEquals(BuildConfig.FLAVOR, sent.getString("flavour"))
        assertEquals(setOf("android_usage_events", "android_battery", "android_upload_diagnostics"), ids("acknowledgedSources"))
        assertEquals(setOf("android_usage_events_activity_class"), ids("declinedSources"))
        assertEquals(emptySet<String>(), ids("unavailableSources"))
        assertEquals("ENROLLMENT", sent.getString("trigger"))
        assertEquals(OffsetDateTime.parse("2026-10-30T15:00:00Z").toInstant(),
            OffsetDateTime.parse(sent.getString("acknowledgedAt")).toInstant())
        // The evidence the backend requires to bind the decision to this enrollment receipt.
        assertEquals(settingsVersion, sent.getInt("settingsVersion"))
        assertEquals(disclosureVersion, sent.getString("disclosureVersion"))
        assertEquals(digest, sent.getString("manifestDigest"))
        assertTrue(sent.getString("appVersion").isNotBlank())
    }

    @Test fun aResponseWithoutTheProposedKeyIsVisibleToTheCaller() {
        respond(200, """{"chronicleId":"${UUID.randomUUID()}"}""")
        assertNull(enroll().apiKey)
        respond(200, "\"${UUID.randomUUID()}\"")
        assertNull("the upstream bare-UUID reply carries no key", enroll().apiKey)
        val differentKey = generateProposedEnrollmentApiKey()
        respond(200, """{"chronicleId":"${UUID.randomUUID()}","apiKey":"$differentKey"}""")
        assertEquals(differentKey, enroll().apiKey)
    }

    /** The server's real error envelopes, decoded through the call adapter, classify as the recovery expects. */
    @Test fun serverRefusalsClassifyFromTheirEnvelope() {
        val cases = listOf(
            Triple(410, apiError(410, "Gone", "ENROLLMENT_CANCELLED"), EnrollmentRecoveryResult.CANCELLED),
            Triple(409, apiError(409, "Conflict", "ENROLLMENT_STUDY_CHANGED"), EnrollmentRecoveryResult.STUDY_CHANGED),
            Triple(409, apiError(409, "Conflict"), null),
            Triple(409, apiError(409, "Conflict", EnrollmentAttemptContracts.PARTICIPANT_LIMIT_REACHED_CODE),
                EnrollmentRecoveryResult.PARTICIPANT_LIMIT_REACHED),
            Triple(401, apiError(401, "Unauthorized"), EnrollmentRecoveryResult.TERMINAL_FAILURE),
            Triple(400, apiError(400, "Bad Request"), EnrollmentRecoveryResult.SERVER_INCOMPATIBLE),
            Triple(404, apiError(404, "Not Found"), EnrollmentRecoveryResult.SERVER_INCOMPATIBLE),
            Triple(403, apiError(403, "Forbidden"), EnrollmentRecoveryResult.SERVER_REFUSED),
            Triple(429, apiError(429, "Too Many Requests"), null),
            Triple(503, "<html>maintenance</html>", null),
        )
        for ((status, body, expected) in cases) {
            respond(status, body)
            val error = checkNotNull(runCatching { enroll() }.exceptionOrNull()) { "HTTP $status must fail" }
            assertEquals("HTTP $status $body", expected, enrollmentRefusal(error))
            server.takeRequest()
        }
    }

    /** The participant limit refusal tells the participant, in English and Spanish, to contact the study team. */
    @Test fun theParticipantLimitRefusalAsksToContactTheStudyTeam() {
        val message = checkNotNull(recoveryEndMessage(EnrollmentRecoveryResult.PARTICIPANT_LIMIT_REACHED))
        val app = ApplicationProvider.getApplicationContext<Application>()
        fun inLocale(tag: String) = app.createConfigurationContext(android.content.res.Configuration(app.resources.configuration)
            .apply { setLocale(java.util.Locale.forLanguageTag(tag)) }).getString(message)
        assertEquals("This study is not taking more participants. Contact your study team.", inLocale("en"))
        assertEquals("Este estudio no admite más participantes. Contacte al equipo del estudio.", inLocale("es"))
    }

    @Test fun cancellationOfASentAttemptUsesTheProposedKey() {
        val requestId = UUID.randomUUID().toString()
        respond(200, """{"requestId":"${UUID.randomUUID()}","status":"accepted","deletionJobIds":[],"alreadyWithdrawn":false}""")
        val response = api.withdrawCurrentEnrollment(device, proposed, requestId)
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/chronicle/v4/mobile/enrollments/current", request.path)
        assertEquals(device, request.getHeader("X-Chronicle-Random-Device-Id"))
        assertEquals(proposed, request.getHeader("X-Api-Key"))
        assertEquals(requestId, request.getHeader("X-Chronicle-Withdrawal-Request-Id"))
        assertEquals("accepted", response.status)
    }
}
