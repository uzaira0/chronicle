package com.openlattice.chronicle.receivers.lifecycle

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.state.BackgroundPersistenceRule
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PowerSaveActionAuditTest {
    @get:org.junit.Rule val backgroundPersistence = BackgroundPersistenceRule()

    @Test fun unrelatedActionNeverObservesPowerStateOrStartsTransitionWork() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        var observations = 0
        val context = object : ContextWrapper(base) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.POWER_SERVICE) observations++
                return super.getSystemService(name)
            }
        }
        val receiver = PowerSaveModeReceiver()
        AuditStores.install(base, enrolled = false)
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        ResearchPersistenceGate.initialize(base)
        receiver.onReceive(context, Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        assertEquals(0, observations)
        AuditStores.install(base, enrolled = true)
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        ResearchPersistenceGate.initialize(base)
        receiver.onReceive(context, Intent("example.unrelated"))
        assertEquals(0, observations)
        receiver.onReceive(context, Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        assertEquals(1, observations)
    }
}
