package com.openlattice.chronicle.services.upload

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.api.RestrictedChronicleStudyApi
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.sensors.AndroidSensorGateway
import com.openlattice.chronicle.collection.sensors.SensorGateway
import com.openlattice.chronicle.collection.state.CollectionPersistenceGuard
import com.openlattice.chronicle.sensor.SensorUpload
import com.openlattice.chronicle.serialization.ChronicleCallAdapterFactory
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.services.sensors.SensorBursts
import com.openlattice.chronicle.services.sensors.toAndroidSensorSample
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.SensorSampleEntry
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/** Both modes require an isolated package. Only the live test uses an enrolled transport. */
@RunWith(AndroidJUnit4::class)
class SensorHourDeviceTest {
    private data class Reading(val type: AndroidSensorType, val ns: Long, val values: FloatArray, val accuracy: Int,
                               val origin: CollectionPersistenceGuard)

    @Test fun localAccelerometerAndLightHour() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("localSensorHour") == "true")
        Capture(null).run()
    }

    @Test fun liveAccelerometerAndLightHour() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveSensorHour") == "true")
        check(args.getString("localSensorHour") != "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        Capture(LiveSensorHour(context, args)).run()
    }

    private class Capture(private val live: LiveSensorHour?) {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        private val output = File(context.filesDir, "hour")
        private val index = File(output, "index.tsv")
        init {
            check(context.packageName == "com.bcm.chronicle.queueproof1213")
            check(output.mkdir())
            index.writeText("file\tsource_id\tcapture_seq\tutc_start\treadings\tvalue_count\n")
        }

        private val startNs = SystemClock.elapsedRealtimeNanos()
        private val clock = Instant.now()
        private val zone = if (live == null) ZoneId.of("UTC") else ZoneId.systemDefault()
        // Keep callbacks bounded while an admitted network exchange retries. Drain in 20s groups below.
        private val pending = ArrayBlockingQueue<Reading>(if (live == null) 512 else 4096)
        private val overflow = AtomicBoolean(false)
        private val accel = AndroidSensorType.accelerometer
        private val light = AndroidSensorType.light
        private val gateway = AndroidSensorGateway(context, object : SensorGateway.SampleListener {
            override fun onCapturedSample(sensorType: AndroidSensorType, values: FloatArray, accuracy: Int?,
                                          timestamp: OffsetDateTime, origin: CollectionPersistenceGuard, elapsedNanos: Long) {
                if (!pending.offer(Reading(sensorType, elapsedNanos, values.copyOf(), accuracy ?: -128, origin))) overflow.set(true)
            }
            override fun onSample(sensorType: AndroidSensorType, values: FloatArray, accuracy: Int,
                                  timestamp: OffsetDateTime) = error("Expected elapsed sensor time")
            override fun onTrigger(sensorType: AndroidSensorType, values: FloatArray,
                                   timestamp: OffsetDateTime) = error("No trigger sensors registered")
        }, captureAdmission = { live?.admit(it) ?: CollectionPersistenceGuard.ALLOW })
        private var wire = byteArrayOf()
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            wire = Buffer().also { checkNotNull(request.body).writeTo(it) }.readByteArray()
            val burst = SensorUpload.parseFrom(wire).burstsList.single()
            val source = if (burst.sourceValue == 9) "android_sensor_accelerometer" else "android_sensor_light"
            val item = """{"source":"$source","captureSeq":${burst.captureSeq},"trimmed":0}"""
            val reply = """{"accepted":[$item],"discarded":[],"settingsVersion":3}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply.toResponseBody()).build()
        }.build()
        private val api = Retrofit.Builder().baseUrl("https://example.invalid/").client(client)
            .addConverterFactory(MoshiConverterFactory.create(ChronicleJson.moshi))
            .addCallAdapterFactory(ChronicleCallAdapterFactory()).build().create(RestrictedChronicleStudyApi::class.java)
        private val study = UUID.randomUUID()
        private val headers = mapOf(CollectionUploadEvidence.SETTINGS_VERSION_HEADER to "3",
            CollectionUploadEvidence.DECISION_SEQ_HEADER to "4")
        private val local = if (live == null) ChronicleDb.openEncryptedDatabase(context, "hour.db") else null
        private var serial = 0
        private var first = Long.MAX_VALUE
        private var last = Long.MIN_VALUE
        private var lightCount = 0

        private fun hex(v: Float) = v.toRawBits().toUInt().toString(16).padStart(8, '0')

        private fun rows(group: List<Reading>, type: AndroidSensorType, width: Int) = group.map {
            val v = it.values
            check(v.size == width && it.type == type)
            val time = clock.plusNanos(it.ns - startNs).atZone(zone).toOffsetDateTime()
            SensorSampleEntry(UUID.randomUUID().toString(), type.name, time.toString(), zone.id,
                v[0], v.getOrNull(1), v.getOrNull(2), null, it.accuracy,
                v.joinToString(prefix = "[", postfix = "]") { value ->
                    if (value.isFinite()) value.toString() else "bits:" + hex(value)
                })
        }

        private fun store(group: List<Reading>) {
            val base = group.first().ns
            val type = group.first().type
            val width = if (type == accel) 3 else 1
            check(type == accel || type == light)
            val rows = rows(group, type, width)
            val stem = (++serial).toString().padStart(6, '0')
            if (live != null) {
                check(group.all { it.origin === group.first().origin })
                wire = live.upload(stem, type, rows, group.first().origin)
            } else {
                val db = checkNotNull(local)
                val dao = db.sensorSampleDao()
                dao.insertAll(rows)
                val ids = rows.map { it.id }
                val queued = dao.getByIds(ids).associateBy { it.id }
                val encoder = SensorBursts(db)
                val body = encoder.encode(ids.map { queued.getValue(it).toAndroidSensorSample(true) })
                val receipt = encoder.receipt(api.uploadSensorBursts(study, "fixture", headers, body))
                check(receipt.acceptedIds.size == rows.size)
            }
            val burst = SensorUpload.parseFrom(wire).burstsList.single()
            check(burst.sourceValue == if (type == accel) 9 else 16)
            check(burst.deltaNsList == group.map { it.ns - base })
            check(burst.valuesList == (0 until width).flatMap { axis -> group.map { it.values[axis].toRawBits() } })
            check(burst.timezone == zone.id && burst.valueCount == width)
            check(Instant.ofEpochSecond(burst.burstStart.seconds, burst.burstStart.nanos.toLong()) == clock.plusNanos(base - startNs))
            check(burst.accuracyList == group.map { it.accuracy })
            File(output, "$stem.pb").writeBytes(wire)
            File(output, "$stem.tsv").writeText(group.joinToString("\n", postfix = "\n") { reading ->
                reading.values.joinToString("\t") { hex(it) } + "\t" + (reading.ns - base)
            })
            index.appendText(listOf("$stem.pb", burst.sourceValue, burst.captureSeq,
                clock.plusNanos(base - startNs), group.size, width).joinToString("\t") + "\n")
            local?.sensorSampleDao()?.deleteByIds(rows.map { it.id })
            if (type == light) lightCount += group.size else {
                if (last != Long.MIN_VALUE) check(base - last in 0 until 40_000_000_000L)
                check(group.zipWithNext().all { (a, b) -> b.ns - a.ns in 0 until 40_000_000_000L })
                first = minOf(first, base)
                last = maxOf(last, group.last().ns)
            }
        }

        private fun flush() {
            check(!overflow.get())
            val buffer = mutableListOf<Reading>()
            pending.drainTo(buffer)
            for (group in buffer.groupBy { it.type }.values) {
                group.groupBy { (it.ns - startNs) / 20_000_000_000L }.values.forEach { store(it) }
            }
        }

        private fun collectReadings() {
            val started = SystemClock.elapsedRealtimeNanos()
            var lightArmed = true
            while (SystemClock.elapsedRealtimeNanos() - started < 3_605_000_000_000L) {
                Thread.sleep(1_000)
                val now = SystemClock.elapsedRealtimeNanos()
                if (now - started > 20_000_000_000L) {
                    if (lightArmed) {
                        gateway.unregisterPersistentSensor(light)
                        lightArmed = false
                    }
                    check(lightCount > 0 || pending.any { it.type == light }) { "No light window" }
                    check(gateway.batteryLevelPercent() >= 30)
                }
                if (pending.size >= 90 || (first == Long.MAX_VALUE && now - started >= 5_000_000_000L)) flush()
                if (now - started > 10_000_000_000L) check(last != Long.MIN_VALUE && now - last < 40_000_000_000L)
            }
        }

        fun run() {
            try {
                check(gateway.batteryLevelPercent() >= 40)
                check(gateway.registerContinuousSensor(accel, 200_000, 0))
                check(gateway.registerPersistentSensor(light, 1))
                collectReadings()
            } finally {
                gateway.unregisterAll()
                try {
                    flush()
                } finally {
                    local?.close()
                }
            }
            check(!overflow.get() && lightCount > 0 && first < last && last - first >= 3_600_000_000_000L)
            live?.complete(serial, last - first)
        }
    }
}
