package com.openlattice.chronicle.collection.state

import android.content.Context
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.recordAccessEpisodes
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.checkLocalStoreWrite

/** Persisted provider failures supplement OS permission checks; each recovery ends its episode. */
internal object CaptureRegistrationStatus {
    private const val PREFS = LocalSourceIdMigration.CAPTURE_STATUS_PREFS
    private val modules = setOf(AndroidCollectionSource.SLEEP_SEGMENTS, AndroidCollectionSource.ACTIVITY_RECOGNITION)
    private fun prefs(context: Context) =
        context.applicationContext.also(LocalSourceIdMigration::ensure).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun episodePrefs(context: Context, module: AndroidCollectionSource) =
        context.applicationContext.also(LocalSourceIdMigration::ensure)
            .getSharedPreferences(LocalSourceIdMigration.CAPTURE_EPISODE_PREFS_PREFIX + module.id, Context.MODE_PRIVATE)

    fun clear(context: Context) {
        (listOf(prefs(context)) + modules.map { episodePrefs(context, it) }).forEach {
            checkLocalStoreWrite(it.edit().clear().commit())
        }
    }
    fun failedModules(context: Context): Set<AndroidCollectionSource> {
        val owner = ResearchPersistenceGate.captureOwner(context) ?: return emptySet()
        val scope = ResearchErasureFence.enrollmentKey(owner)
        val prefs = prefs(context)
        return modules
            .filterTo(linkedSetOf()) { prefs.getString(it.id, null) == scope }
    }
    fun recordOutcome(context: Context, owner: UploadServerEntity?, module: AndroidCollectionSource, success: Boolean) {
        if (owner == null) return
        ResearchPersistenceGate.runIfExpectedOwner(context, owner) {
            if (CollectionLoopStore.of(context).loadAll()[module]?.phase != CollectionModulePhase.ACTIVE) return@runIfExpectedOwner false
            val prefs = prefs(context)
            check(prefs.edit().apply {
                if (success) remove(module.id) else putString(module.id, ResearchErasureFence.enrollmentKey(owner))
            }.commit())
            val family = if (module == AndroidCollectionSource.SLEEP_SEGMENTS) LocalUploadModuleFamily.SLEEP
                else LocalUploadModuleFamily.ACTIVITY_RECOGNITION
            recordAccessEpisodes(LocalUploadDiagnosticsStore.of(context),
                episodePrefs(context, module),
                "${owner.studyId}:${owner.participantId}", if (success) emptySet() else setOf(family), setOf(family))
            true
        }
    }
}
