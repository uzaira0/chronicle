package com.openlattice.chronicle.collection.identification

import com.openlattice.chronicle.study.SharedDeviceUseAnswer

/**
 * The device-user choices. [stored] is the English value written to the user queue and `current_user`, the same on
 * every phone locale: the [SharedDeviceUseAnswer] wire value for an immediate answer. The later App Usage Survey
 * has its own choices. Screens show the translated label for the choice instead of [stored].
 *
 * [legacy] holds the values older releases wrote: the sentence-case prompt answers ("Study participant" /
 * "Someone else") and the upstream ones ("Target child" / "Other"). Every read goes through [fromStored], so a
 * phone that still holds a legacy value shows the current one.
 */
public enum class DeviceUser(
    public val answer: SharedDeviceUseAnswer?,
    private val legacy: Set<String> = emptySet(),
) {
    STUDY_PARTICIPANT(SharedDeviceUseAnswer.STUDY_PARTICIPANT, legacy = setOf("Study participant", "Target child")),
    SOMEONE_ELSE(SharedDeviceUseAnswer.SOMEONE_ELSE, legacy = setOf("Someone else", "Other")),
    NOT_SET(null),
    ;

    public val stored: String get() = answer?.wireValue ?: NOT_SET_STORED

    public companion object {
        private const val NOT_SET_STORED = "Not set"

        /** The choice [value] names, current or legacy; null for a value no release wrote. */
        @JvmStatic
        public fun fromStored(value: String?): DeviceUser? =
            entries.firstOrNull { value == it.stored || value in it.legacy }

        /** [value] in its current spelling; an unknown value is returned unchanged. */
        @JvmStatic
        public fun current(value: String): String = fromStored(value)?.stored ?: value
    }
}
