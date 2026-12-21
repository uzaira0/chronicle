package com.openlattice.chronicle.serialization

import com.openlattice.chronicle.study.SilenceFormSetting
import com.openlattice.chronicle.study.SharedDeviceUseAnswer
import androidx.annotation.Keep
import com.openlattice.chronicle.services.upload.DedicatedRowReceipt
import com.openlattice.chronicle.android.DiscardedRow
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.api.EnrollmentResponse
import com.openlattice.chronicle.api.OperationalUploadReceipt
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.data.PurgeCutoff
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.sources.AndroidDevice
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.sources.SourceDevice
import com.squareup.moshi.FromJson
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import com.squareup.moshi.ToJson
import com.squareup.moshi.Types
import com.squareup.moshi.adapters.PolymorphicJsonAdapterFactory
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.lang.reflect.Type
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Canonical network and persistence JSON boundary for the Android app. */
object ChronicleJson {
    // Keep stored queue bytes stable when changing request timestamps.
    val moshi = build(wireDates = false)
    val wire = build(wireDates = true)

    private fun build(wireDates: Boolean): Moshi = Moshi.Builder()
        .add(PlatformValueJsonAdapters(wireDates))
        .add(NameStableEnumJsonAdapterFactory)
        .add(EnrollmentResponse::class.java, EnrollmentResponseJsonAdapter())
        .add(AndroidCollectionSettingsJsonAdapterFactory)
        .add(ChronicleDataJsonAdapterFactory)
        .add(
            PolymorphicJsonAdapterFactory.of(SourceDevice::class.java, "@class")
                .withSubtype(AndroidDevice::class.java, "com.openlattice.chronicle.sources.AndroidDevice")
                .withSubtype(IOSDevice::class.java, "com.openlattice.chronicle.sources.IOSDevice")
        )
        .add(
            PolymorphicJsonAdapterFactory.of(ChronicleSample::class.java, "@class")
                .withSubtype(ExtractedUsageEvent::class.java, "com.openlattice.chronicle.models.ExtractedUsageEvent")
                .withSubtype(ChronicleUsageEvent::class.java, "com.openlattice.chronicle.android.ChronicleUsageEvent")
        )
        .addLast(KotlinJsonAdapterFactory())
        .build()

    fun <T> adapter(type: Type): JsonAdapter<T> = moshi.adapter<T>(type).serializeNulls()
}

/**
 * Moshi's reflective enum adapter calls `Class.getField(Enum.name())` to inspect optional
 * `@Json` annotations. R8 is allowed to rename those public fields while preserving
 * [Enum.name], so minified Play builds otherwise crash before a request is sent. Chronicle's
 * special wire-id enums have explicit adapters registered ahead of this factory; every other
 * wire enum intentionally uses its stable enum name and therefore needs no reflective field
 * lookup.
 */
private object NameStableEnumJsonAdapterFactory : JsonAdapter.Factory {
    override fun create(
        type: Type,
        annotations: MutableSet<out Annotation>,
        moshi: Moshi,
    ): JsonAdapter<*>? {
        if (annotations.isNotEmpty()) return null
        val rawType = Types.getRawType(type)
        if (!rawType.isEnum) return null

        @Suppress("UNCHECKED_CAST")
        val constants = rawType.enumConstants as Array<out Enum<*>>
        val constantsByName = constants.associateBy(Enum<*>::name)
        return object : JsonAdapter<Enum<*>>() {
            override fun fromJson(reader: JsonReader): Enum<*> {
                val name = reader.nextString()
                return constantsByName[name]
                    ?: ParticipationStatus.UNKNOWN.takeIf { rawType == ParticipationStatus::class.java }
                    ?: throw JsonDataException("Unknown ${rawType.name} value '$name' at ${reader.path}")
            }

            override fun toJson(writer: JsonWriter, value: Enum<*>?) {
                if (value == null) {
                    writer.nullValue()
                } else {
                    writer.value(value.name)
                }
            }
        }.nullSafe()
    }
}

// Decode the arrays before converting them to sets, which would conceal duplicate acknowledgments.
@Keep private data class ReceiptJson(
    val acceptedIds: List<UUID?>,
    val discardedIds: List<UUID?>,
    val settingsVersion: Int = 0,
    val discarded: List<DiscardedRow> = emptyList(),
)

private class PlatformValueJsonAdapters(private val wireDates: Boolean) {
    // IDs are opaque. Moshi's ordinary String adapter also accepts JSON numbers.
    @FromJson
    fun dedicatedReceipt(reader: JsonReader): DedicatedRowReceipt {
        var ids: List<String>? = null
        var version: Int? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "acceptedIds" -> {
                    require(ids == null)
                    reader.beginArray()
                    ids = buildList {
                        while (reader.hasNext()) {
                            require(reader.peek() == JsonReader.Token.STRING)
                            add(reader.nextString().also { require(it.isNotBlank()) })
                        }
                    }
                    reader.endArray()
                }
                "settingsVersion" -> {
                    require(version == null && reader.peek() == JsonReader.Token.NUMBER)
                    version = reader.nextInt()
                }
                else -> throw JsonDataException("Unexpected dedicated receipt field")
            }
        }
        reader.endObject()
        return DedicatedRowReceipt(requireNotNull(ids), requireNotNull(version))
    }

    @FromJson
    fun receiptFromJson(value: ReceiptJson): UploadReceipt {
        if (value.settingsVersion <= 0) throw JsonDataException("Missing research receipt revision")
        return checkedReceipt(value)
    }

    @FromJson
    fun operationalReceiptFromJson(value: ReceiptJson): OperationalUploadReceipt {
        if (value.settingsVersion != 0 || value.discarded.isNotEmpty()) {
            throw JsonDataException("Unexpected operational receipt metadata")
        }
        return OperationalUploadReceipt(checkedReceipt(value))
    }

    private fun checkedReceipt(value: ReceiptJson): UploadReceipt {
        val accepted = value.acceptedIds.filterNotNull().toSet()
        val discarded = value.discardedIds.filterNotNull().toSet()
        if (accepted.size != value.acceptedIds.size || discarded.size != value.discardedIds.size ||
            accepted.any { it in discarded }) {
            throw JsonDataException("Invalid upload receipt IDs")
        }
        return UploadReceipt(accepted, discarded, value.settingsVersion, value.discarded)
    }

    @ToJson
    fun offsetDateTimeToJson(value: OffsetDateTime): String =
        if (wireDates) DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(value) else value.toString()

    @FromJson
    fun offsetDateTimeFromJson(value: String): OffsetDateTime = OffsetDateTime.parse(value)

    // ISO-8601 date, as the server's Jackson reads it. Moshi refuses to reflect over platform
    // classes, so without this every upload-diagnostics batch failed to encode.
    @ToJson
    fun localDateToJson(value: LocalDate): String = value.toString()

    @FromJson
    fun localDateFromJson(value: String): LocalDate = LocalDate.parse(value)

    @ToJson
    fun uuidToJson(value: UUID): String = value.toString()

    @FromJson
    fun uuidFromJson(value: String): UUID = UUID.fromString(value)

    // Protocol enums use their stable wire ids rather than JVM constant names.

    @ToJson
    fun sharedDeviceUseAnswerToJson(value: SharedDeviceUseAnswer): String = value.wireValue

    @FromJson
    fun sharedDeviceUseAnswerFromJson(value: String): SharedDeviceUseAnswer =
        SharedDeviceUseAnswer.fromWireValue(value)

    @ToJson
    fun androidCollectionSourceToJson(value: AndroidCollectionSource): String = value.id

    // Strict: a value names a source this build must know (acknowledgments, the app's own records). Settings maps are
    // read by AndroidCollectionSettingsJsonAdapterFactory, which skips ids this build does not know.
    @FromJson
    fun androidCollectionSourceFromJson(value: String): AndroidCollectionSource =
        AndroidCollectionSource.fromIdOrNull(value)
            ?: throw JsonDataException("Unknown Android collection source: $value")

    @ToJson
    fun healthConnectRecordTypeToJson(value: HealthConnectRecordType): String = value.id

    @FromJson
    fun healthConnectRecordTypeFromJson(value: String): HealthConnectRecordType =
        runCatching { HealthConnectRecordType.fromId(value) }.getOrNull()
            ?: throw JsonDataException("Unknown Health Connect record type: $value")
}

private class EnrollmentResponseJsonAdapter : JsonAdapter<EnrollmentResponse>() {
    override fun fromJson(reader: JsonReader): EnrollmentResponse {
        if (reader.peek() == JsonReader.Token.STRING) {
            return EnrollmentResponse(UUID.fromString(reader.nextString()))
        }
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            throw JsonDataException("Expected UUID string or enrollment object at ${reader.path}")
        }

        var chronicleId: UUID? = null
        var enrollmentId: UUID? = null
        var apiKey: String? = null
        var hardStopGeneration: Long? = null
        var purgeCutoff: PurgeCutoff? = null
        var seenCutoff = false
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "chronicleId" -> chronicleId = readRequiredUuid(reader, "chronicleId")
                "enrollmentId" -> enrollmentId = readNullableUuid(reader, "enrollmentId")
                "apiKey" -> apiKey = readNullableString(reader, "apiKey")
                "purgeCutoff" -> {
                    if (seenCutoff) throw JsonDataException("Duplicate purgeCutoff")
                    seenCutoff = true
                    purgeCutoff = ChronicleJson.moshi.adapter(PurgeCutoff::class.java).nullSafe().fromJson(reader)
                }
                "hardStopGeneration" -> hardStopGeneration = if (reader.peek() == JsonReader.Token.NULL) {
                    reader.nextNull<Long>()
                } else reader.nextLong().also { require(it >= 0) { "Negative hard-stop generation" } }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return EnrollmentResponse(
            chronicleId = chronicleId
                ?: throw JsonDataException("EnrollmentResponse missing chronicleId at ${reader.path}"),
            enrollmentId = enrollmentId,
            apiKey = apiKey,
            hardStopGeneration = hardStopGeneration,
            purgeCutoff = purgeCutoff,
        )
    }

    override fun toJson(writer: JsonWriter, value: EnrollmentResponse?) {
        if (value == null) {
            writer.nullValue()
            return
        }
        writer.beginObject()
        writer.name("chronicleId").value(value.chronicleId.toString())
        writer.name("enrollmentId")
        value.enrollmentId?.let { writer.value(it.toString()) } ?: writer.nullValue()
        writer.name("apiKey")
        value.apiKey?.let(writer::value) ?: writer.nullValue()
        writer.name("hardStopGeneration").value(value.hardStopGeneration)
        value.purgeCutoff?.let {
            writer.name("purgeCutoff")
            ChronicleJson.moshi.adapter(PurgeCutoff::class.java).toJson(writer, it)
        }
        writer.endObject()
    }

    private fun readRequiredUuid(reader: JsonReader, field: String): UUID =
        UUID.fromString(readRequiredString(reader, field))

    private fun readNullableUuid(reader: JsonReader, field: String): UUID? =
        readNullableString(reader, field)?.let(UUID::fromString)

    private fun readNullableString(reader: JsonReader, field: String): String? =
        if (reader.peek() == JsonReader.Token.NULL) {
            reader.nextNull<Unit>()
            null
        } else {
            readRequiredString(reader, field)
        }

    private fun readRequiredString(reader: JsonReader, field: String): String {
        if (reader.peek() != JsonReader.Token.STRING) {
            throw JsonDataException("$field must be a string or null at ${reader.path}")
        }
        return reader.nextString()
    }
}

private object ChronicleDataJsonAdapterFactory : JsonAdapter.Factory {
    override fun create(
        type: Type,
        annotations: MutableSet<out Annotation>,
        moshi: Moshi,
    ): JsonAdapter<*>? {
        if (annotations.isNotEmpty() || Types.getRawType(type) != ChronicleData::class.java) return null
        val listType = Types.newParameterizedType(List::class.java, ChronicleSample::class.java)
        val delegate = moshi.adapter<List<ChronicleSample>>(listType)
        return object : JsonAdapter<ChronicleData>() {
            override fun fromJson(reader: JsonReader): ChronicleData =
                ChronicleData(delegate.fromJson(reader) ?: emptyList())

            override fun toJson(writer: JsonWriter, value: ChronicleData?) {
                delegate.toJson(writer, value?.toList())
            }
        }
    }
}

/** Reads the `sources` object into [into], skipping a source id this build does not know. */
private fun readAndroidSources(
    reader: JsonReader,
    sourceAdapter: JsonAdapter<AndroidSourceSetting>,
    into: MutableMap<AndroidCollectionSource, AndroidSourceSetting>,
) {
    reader.beginObject()
    while (reader.hasNext()) {
        val source = AndroidCollectionSource.fromIdOrNull(reader.nextName())
        if (source == null) {
            reader.skipValue()
        } else {
            into[source] = sourceAdapter.fromJson(reader) ?: throw JsonDataException("${source.id} has no setting at ${reader.path}")
        }
    }
    reader.endObject()
}

/**
 * The android projection of the study's DataCollection setting (`GET .../settings/collection/android` and the
 * enrollment manifest's `collectionSettings`). Only `platform` android and `CollectionSettings.version` 3 are
 * read; a source id this build does not know is skipped (a newer server can add sources), and so is any field a
 * source entry carries that this build does not know. `originalChronicle` (absent = false) and `silentAfterHours`
 * (absent or null = no silence form, else 1 to SilenceFormSetting.MAX_SILENT_AFTER_HOURS) are the study's Original Chronicle
 * switch and silence form length.
 */
private object AndroidCollectionSettingsJsonAdapterFactory : JsonAdapter.Factory {
    override fun create(
        type: Type,
        annotations: MutableSet<out Annotation>,
        moshi: Moshi,
    ): JsonAdapter<*>? {
        if (annotations.isNotEmpty() || Types.getRawType(type) != AndroidCollectionSettings::class.java) return null
        val sourceAdapter = moshi.adapter(AndroidSourceSetting::class.java)
        return object : JsonAdapter<AndroidCollectionSettings>() {
            override fun fromJson(reader: JsonReader): AndroidCollectionSettings {
                val sources = linkedMapOf<AndroidCollectionSource, AndroidSourceSetting>()
                var platform: String? = null
                var version: Int? = null
                var settingsVersion: Int? = null
                var silentAfterHours: Int? = null
                var originalChronicle = false
                var sawSources = false
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "platform" -> platform = reader.nextString()
                        "version" -> version = reader.nextInt()
                        "settingsVersion" -> settingsVersion = reader.nextInt()
                        "silentAfterHours" -> silentAfterHours =
                            if (reader.peek() == JsonReader.Token.NULL) reader.nextNull<Int>() else reader.nextInt()
                        "originalChronicle" -> originalChronicle =
                            if (reader.peek() == JsonReader.Token.NULL) reader.nextNull<Boolean>() == true else reader.nextBoolean()
                        "sources" -> {
                            sawSources = true
                            readAndroidSources(reader, sourceAdapter, sources)
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (platform != CollectionPlatform.android.name) {
                    throw JsonDataException("Not the android collection settings: platform $platform at ${reader.path}")
                }
                if (version != CollectionSettings.CURRENT_VERSION) {
                    throw JsonDataException("Unsupported collection settings version $version at ${reader.path}")
                }
                val revision = settingsVersion ?: throw JsonDataException("settingsVersion missing at ${reader.path}")
                if (revision < 1) throw JsonDataException("settingsVersion must be positive at ${reader.path}")
                if (!sawSources) throw JsonDataException("sources missing at ${reader.path}")
                if (silentAfterHours != null && silentAfterHours !in SILENT_AFTER_HOURS_RANGE) {
                    throw JsonDataException("silentAfterHours $silentAfterHours outside $SILENT_AFTER_HOURS_RANGE at ${reader.path}")
                }
                return AndroidCollectionSettings(CollectionSettings.CURRENT_VERSION, revision, sources, silentAfterHours,
                    originalChronicle)
            }

            override fun toJson(writer: JsonWriter, value: AndroidCollectionSettings?) {
                if (value == null) {
                    writer.nullValue()
                    return
                }
                writer.beginObject()
                writer.name("platform").value(value.platform.name)
                writer.name("version").value(value.version)
                writer.name("settingsVersion").value(value.settingsVersion)
                writer.name("sources").beginObject()
                value.sources.forEach { (source, setting) ->
                    writer.name(source.id)
                    sourceAdapter.toJson(writer, setting)
                }
                writer.endObject()
                value.silentAfterHours?.let { writer.name("silentAfterHours").value(it) }
                writer.name("originalChronicle").value(value.originalChronicle)
                writer.endObject()
            }
        }
    }

    private val SILENT_AFTER_HOURS_RANGE = 1..SilenceFormSetting.MAX_SILENT_AFTER_HOURS
}
