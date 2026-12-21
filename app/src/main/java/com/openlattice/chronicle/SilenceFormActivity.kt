package com.openlattice.chronicle

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.openlattice.chronicle.services.upload.SilenceForm
import com.openlattice.chronicle.study.SilenceReason
import com.openlattice.chronicle.ui.storageFailureHandler
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The silence form ([SilenceForm]): why the phone sent nothing since the last upload the server accepted. One tap
 * saves the answer and sends it; with no open silence the form closes.
 */
class SilenceFormActivity : AppCompatActivity() {
    private lateinit var answers: Map<Button, SilenceReason>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_silence_form)
        answers = linkedMapOf(
            findViewById<Button>(R.id.silence_phone_off_btn) to SilenceReason.PHONE_OFF,
            findViewById<Button>(R.id.silence_lost_btn) to SilenceReason.LOST,
            findViewById<Button>(R.id.silence_broken_btn) to SilenceReason.BROKEN,
            findViewById<Button>(R.id.silence_with_someone_else_btn) to SilenceReason.WITH_SOMEONE_ELSE,
        )
        setAnswersEnabled(false)
        lifecycleScope.launch(storageFailureHandler()) {
            val since = withContext(Dispatchers.IO) { SilenceForm.silentSince(applicationContext) }
            if (since == null) {
                finish()
                return@launch
            }
            val at = Instant.ofEpochMilli(since).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(resources.configuration.locales[0]))
            findViewById<TextView>(R.id.silence_form_since).text = getString(R.string.silence_form_since, at)
            bindAnswers(since)
            setAnswersEnabled(true)
        }
    }

    private fun bindAnswers(since: Long) {
        answers.forEach { (button, reason) ->
            button.setOnClickListener {
                setAnswersEnabled(false)
                lifecycleScope.launch(storageFailureHandler()) {
                    val result = withContext(Dispatchers.IO) { SilenceForm.answer(applicationContext, reason, expectedSince = since) }
                    if (result != SilenceForm.AnswerResult.STALE) {
                        Toast.makeText(this@SilenceFormActivity, R.string.silence_form_thanks, Toast.LENGTH_SHORT).show()
                    }
                    finish()
                }
            }
        }
    }

    private fun setAnswersEnabled(enabled: Boolean) = answers.keys.forEach { it.isEnabled = enabled }
}
