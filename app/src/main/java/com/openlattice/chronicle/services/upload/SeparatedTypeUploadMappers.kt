package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidNotificationEntry
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.storage.InAppSectionSampleEntry
import com.openlattice.chronicle.storage.NotificationSampleEntry
import com.openlattice.chronicle.storage.SharedDeviceUseSampleEntry
import com.openlattice.chronicle.storage.SystemEventSampleEntry
import com.openlattice.chronicle.study.SharedDeviceUseAnswer
import java.time.OffsetDateTime
import java.util.UUID

/*
 * Queued rows of the four data types the 19 Dec separation added, as their upload payloads. Each throws on a row it
 * cannot read (an unparseable time or id, an answer string the contract does not name); the upload path catches that
 * per row, so one corrupt row never aborts a batch.
 */

internal fun SystemEventSampleEntry.toAndroidSystemEvent(): AndroidSystemEvent = AndroidSystemEvent(
    id = UUID.fromString(id),
    eventType = eventType,
    interactionType = interactionType,
    appPackageName = appPackageName,
    timestamp = OffsetDateTime.parse(timestamp),
    timezone = timezone,
    timezoneProvenance = timezoneProvenance,
    usageIdentityVersion = usageIdentityVersion,
    uncertainReread = uncertainReread,
    androidVersion = androidVersion,
    androidSdk = androidSdk,
    androidBuild = androidBuild,
    securityPatch = securityPatch,
    previousAndroidVersion = previousAndroidVersion,
    clockShiftMillis = clockShiftMillis,
    memoryTrimLevel = memoryTrimLevel,
)

internal fun InAppSectionSampleEntry.toAndroidInAppSection(): AndroidInAppSection = AndroidInAppSection(
    clientEventId = UUID.fromString(id),
    appPackageName = appPackageName,
    eventType = eventType,
    timestamp = OffsetDateTime.parse(timestamp),
    timezone = timezone,
    activityClass = activityClass,
)

internal fun NotificationSampleEntry.toAndroidNotificationEntry(): AndroidNotificationEntry = AndroidNotificationEntry(
    clientEventId = UUID.fromString(id),
    appPackageName = appPackageName,
    applicationLabel = applicationLabel,
    interactionType = interactionType,
    eventType = eventType,
    timestamp = OffsetDateTime.parse(timestamp),
    timezone = timezone,
    timezoneProvenance = timezoneProvenance,
    usageIdentityVersion = usageIdentityVersion,
    uncertainReread = uncertainReread,
)

internal fun SharedDeviceUseSampleEntry.toAndroidSharedDeviceUseAnswer(): AndroidSharedDeviceUseAnswer =
    AndroidSharedDeviceUseAnswer(
        id = UUID.fromString(id),
        promptedAt = OffsetDateTime.parse(promptedAt),
        answeredAt = OffsetDateTime.parse(answeredAt),
        answer = SharedDeviceUseAnswer.fromWireValue(answer),
        appliesFrom = OffsetDateTime.parse(appliesFrom),
        appliesUntil = OffsetDateTime.parse(appliesUntil),
        timezone = timezone,
    )
