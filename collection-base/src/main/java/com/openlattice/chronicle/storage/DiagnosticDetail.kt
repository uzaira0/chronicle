package com.openlattice.chronicle.storage

/**
 * The Chronicle Diagnostics fields that describe one occurrence beyond its issue code (19 Dec). Every field is optional
 * and only the fields of the occurrence's own issue are set: a process exit names its reason, a Chronicle update names both
 * versions, a usage-log read names its window and row count, a standby or restriction reading names its value, and a
 * Shared Device Use prompt names its id and outcome. Stored with the row; the upload carries each on its code (AndroidUploadDiagnosticEvent).
 */
data class DiagnosticDetail(
    val exitReason: String? = null,
    val appVersionBefore: String? = null,
    val appVersionAfter: String? = null,
    val readWindowStart: String? = null,
    val readWindowEnd: String? = null,
    val rowsReturned: Int? = null,
    val standbyBucket: Int? = null,
    val backgroundRestricted: Boolean? = null,
    val promptId: String? = null,
    val promptOutcome: String? = null,
) {
    companion object {
        /** Column definitions for [SEPARATED_TYPES_MIGRATION]; the names match Room's embedded columns. */
        internal val COLUMNS = listOf(
            "exitReason TEXT", "appVersionBefore TEXT", "appVersionAfter TEXT", "readWindowStart TEXT",
            "readWindowEnd TEXT", "rowsReturned INTEGER", "standbyBucket INTEGER", "backgroundRestricted INTEGER",
            "promptId TEXT", "promptOutcome TEXT",
        )
    }
}
