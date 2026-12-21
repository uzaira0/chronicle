package com.openlattice.chronicle


import android.os.Bundle
import android.content.Context
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.identification.DeviceUser
import com.openlattice.chronicle.collection.identification.TargetUserRouter
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.services.notifications.SharedDevicePromptOutcomes
import com.openlattice.chronicle.ui.storageFailureHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class UserIdentificationActivity : AppCompatActivity() {
    private lateinit var answerButtons: Map<Button, DeviceUser>

    private val saveState: SaveState by viewModels()

    internal class SaveState : ViewModel() {
        var saving = false
            private set
        lateinit var targetUser: DeviceUser
            private set
        val outcome = MutableLiveData<Result<ModuleResult>?>()

        fun save(context: Context, user: DeviceUser) {
            if (saving) return
            saving = true
            targetUser = user
            val appContext = context.applicationContext
            viewModelScope.launch {
                val result = withContext(Dispatchers.IO) { runCatching {
                    TargetUserRouter.setTargetUser(appContext, user).also {
                        if (it is ModuleResult.Ok) {
                            SharedDevicePromptOutcomes.of(appContext).answered()
                            EnrolledWork.rescheduleSync(appContext)
                        }
                    }
                } }
                saving = false
                outcome.value = result
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_user_identification)

        answerButtons = linkedMapOf(
            findViewById<Button>(R.id.participant_user_btn) to DeviceUser.STUDY_PARTICIPANT,
            findViewById<Button>(R.id.someone_else_user_btn) to DeviceUser.SOMEONE_ELSE,
        )
        setAnswersEnabled(false)
        lifecycleScope.launch(storageFailureHandler()) {
            withContext(Dispatchers.IO) { EnrollmentSettings(applicationContext) }
            setAnswersEnabled(!saveState.saving)
        }
        saveState.outcome.observe(this) { outcome ->
            if (outcome == null) return@observe
            saveState.outcome.value = null
            setAnswersEnabled(true)
            lifecycleScope.launch(storageFailureHandler()) {
                val result = outcome.getOrThrow()
                if (result is ModuleResult.Ok) {
                    Toast.makeText(this@UserIdentificationActivity,
                        getString(R.string.user_set_toast, getString(TargetUserRouter.label(saveState.targetUser))), Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    Toast.makeText(this@UserIdentificationActivity,
                        getString(TargetUserRouter.failureMessage(result)), Toast.LENGTH_LONG).show()
                }
            }
        }

        answerButtons.forEach { (button, user) ->
            button.setOnClickListener {
                setAnswersEnabled(false)
                saveState.save(applicationContext, user)
            }
        }
    }

    private fun setAnswersEnabled(enabled: Boolean) = answerButtons.keys.forEach { it.isEnabled = enabled }
}
