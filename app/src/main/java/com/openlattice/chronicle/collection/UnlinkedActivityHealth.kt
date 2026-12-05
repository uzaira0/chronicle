package com.openlattice.chronicle.collection

import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract
import com.openlattice.chronicle.collection.activity.ACTIVITY_REGISTRATION_PREFS
import com.openlattice.chronicle.collection.state.LocalSourceIdMigration
import com.openlattice.chronicle.collection.device.HEALTH_CONNECT_PREFS
import com.openlattice.chronicle.storage.checkLocalStoreWrite

/** Builds without the sleep/activity and Health Connect SDKs: erasure clears their local state, requests do nothing. */
internal object UnlinkedActivityHealth {
    fun eraseActivityRegistration(context: Context, module: AndroidCollectionSource) {
        LocalSourceIdMigration.ensure(context)
        checkLocalStoreWrite(context.getSharedPreferences(ACTIVITY_REGISTRATION_PREFS, Context.MODE_PRIVATE)
            .edit().remove(module.id).commit())
    }

    /** No Play Services registration exists in these builds; only the scope stored under [storedId] is forgotten. */
    fun forgetStoredActivityRegistration(context: Context, storedId: String) {
        checkLocalStoreWrite(context.getSharedPreferences(ACTIVITY_REGISTRATION_PREFS, Context.MODE_PRIVATE)
            .edit().remove(storedId).commit())
    }

    fun eraseHealthSource(context: Context) {
        checkLocalStoreWrite(context.getSharedPreferences(HEALTH_CONNECT_PREFS, Context.MODE_PRIVATE)
            .edit().clear().commit())
    }

    val permissionContract: ActivityResultContract<Set<String>, Set<String>> =
        object : ActivityResultContract<Set<String>, Set<String>>() {
            override fun createIntent(context: Context, input: Set<String>): Intent = Intent()
            override fun parseResult(resultCode: Int, intent: Intent?): Set<String> = emptySet()
        }
}
