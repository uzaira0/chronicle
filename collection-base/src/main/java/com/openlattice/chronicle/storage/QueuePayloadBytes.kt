package com.openlattice.chronicle.storage

import okio.utf8Size

// Room TEXT and BLOB columns have no schema length constraint. Numeric columns are fixed width.
private fun encodedBytes(vararg values: String?): Long = values.sumOf { it?.utf8Size() ?: 0L }

internal fun SensorSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, sensorType, timestamp, timezone, valuesJson, captureClockEpoch)

internal fun BatterySampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, chargingState, plugType, health, producerVersion, trigger)

internal fun InteractionSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, eventType, elementRole, foregroundPackage, positionSource, episodeId)

internal fun AudioActivitySampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, eventType, audioPackage, contentType, playbackState, outputRoute, ringerMode)

internal fun AudioContentSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, audioPackage, title, artist, album)

internal fun NotificationActivitySampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, eventType, packageName, category)

internal fun SleepSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, eventType, segmentStatus)

internal fun ActivityRecognitionSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, activityType, transitionType)

internal fun HealthMetricSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, metricType, unit, sourcePackage)

internal fun ConnectivityStateSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, eventType, transport)

internal fun AppNetworkUsageSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, packageName, networkType)

internal fun DeviceSettingsSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, thermalStatus, ringerMode, homeScreenApp, trigger, configurationChanges)

internal fun UploadDiagnosticEntity.persistedPayloadBytes(): Long =
    encodedBytes(id, studyId, participantId, randomDeviceId, enrollmentEpoch, day, moduleFamily, issueCode, firstOccurredAt,
        lastOccurredAt, errorType, deliveryState.name, detail?.exitReason, detail?.appVersionBefore, detail?.appVersionAfter,
        detail?.readWindowStart, detail?.readWindowEnd,
        detail?.promptId, detail?.promptOutcome)

internal fun SystemEventSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, timestamp, timezone, interactionType, appPackageName, timezoneProvenance, androidVersion, androidBuild,
        securityPatch, previousAndroidVersion)

internal fun InAppSectionSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, appPackageName, timestamp, timezone, activityClass)

internal fun NotificationSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, appPackageName, applicationLabel, interactionType, timestamp, timezone, timezoneProvenance)

internal fun SharedDeviceUseSampleEntry.persistedPayloadBytes(): Long =
    encodedBytes(id, promptedAt, answeredAt, answer, appliesFrom, appliesUntil, timezone)
