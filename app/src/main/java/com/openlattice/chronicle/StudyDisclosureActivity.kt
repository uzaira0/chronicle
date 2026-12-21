package com.openlattice.chronicle

import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.ui.ReadingGroup
import com.openlattice.chronicle.ui.asLink
import com.openlattice.chronicle.ui.callout
import com.openlattice.chronicle.ui.section
import com.openlattice.chronicle.ui.stack
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.openlattice.chronicle.api.EnrollmentPreviewResponse
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionStateMachine
import com.openlattice.chronicle.utils.ExternalLinks
import com.openlattice.chronicle.utils.Utils
import java.net.URI
import com.openlattice.chronicle.study.WithdrawalMode
import com.openlattice.chronicle.collection.settings.effectiveEnabledSources

internal fun nonChoiceModuleDisclosureLines(
    preview: EnrollmentPreviewResponse,
    disclosure: (AndroidCollectionSource) -> String?,
): List<String> {
    val enabledNonChoiceModules = preview.manifest.collectionSettings.effectiveEnabledSources() -
        CollectionStateMachine.ACK_GATED_MODULES
    return enabledNonChoiceModules.map { moduleId ->
        requireNotNull(disclosure(moduleId)) {
            "Enabled Android module '${moduleId.id}' has no study-level participant disclosure"
        }
    }
}

/** Resource id of a non-choice module's disclosure line, or null when the module has none. */
private fun nonChoiceModuleDisclosureRes(moduleId: AndroidCollectionSource): Int? = when (moduleId) {
    AndroidCollectionSource.QUESTIONNAIRE -> R.string.disclosure_function_questionnaire
    else -> null
}

data class StudyDisclosureCopy(
    val title: String,
    val body: Body,
    val privacyPolicyUrl: String,
    val consentDocumentUrl: String?,
    val withdrawalUrl: String? = null,
) {
    data class Body(
        val identity: List<String>,
        val introduction: List<Pair<String, String>>,
        val functions: List<String>,
        val details: List<Pair<String, String>>,
        val footer: String,
    )

    /** Section headings and enabled-function lines of the disclosure body: the app resources ([fromResources]). */
    data class Labels(
        val responsibleInstitution: (String) -> String,
        val serverOperator: (String) -> String,
        val researchContact: (String) -> String,
        val dataDestination: (String) -> String,
        val purpose: String,
        val expectedDuration: String,
        val whatHappens: String,
        val enabledFunctions: String,
        val enabledFunctionsBody: String,
        val risks: String,
        val benefits: String,
        val useAndSharing: String,
        val retention: String,
        val withdrawalPolicy: String,
        val withdrawalKeeps: String,
        val effectiveAt: (String) -> String,
        val version: (String) -> String,
        val nonChoiceDisclosure: (AndroidCollectionSource) -> String?,
    ) {
        companion object {
            fun fromResources(context: Context) = Labels(
                responsibleInstitution = { context.getString(R.string.disclosure_responsible_institution) + ": " + it },
                serverOperator = { context.getString(R.string.disclosure_server_operator) + ": " + it },
                researchContact = { context.getString(R.string.disclosure_research_contact) + ": " + it },
                dataDestination = { context.getString(R.string.disclosure_data_destination) + ": " + it },
                purpose = context.getString(R.string.disclosure_purpose),
                expectedDuration = context.getString(R.string.disclosure_expected_duration),
                whatHappens = context.getString(R.string.disclosure_what_happens),
                enabledFunctions = context.getString(R.string.disclosure_enabled_functions),
                enabledFunctionsBody = context.getString(R.string.disclosure_enabled_functions_body),
                risks = context.getString(R.string.disclosure_risks),
                benefits = context.getString(R.string.disclosure_benefits),
                useAndSharing = context.getString(R.string.disclosure_use_sharing),
                retention = context.getString(R.string.disclosure_retention),
                withdrawalPolicy = context.getString(R.string.disclosure_withdrawal_policy),
                withdrawalKeeps = context.getString(R.string.disclosure_withdrawal_keeps),
                effectiveAt = { context.getString(R.string.study_policy_effective_at, it) },
                version = { context.getString(R.string.disclosure_version) + ": " + it },
                nonChoiceDisclosure = { moduleId ->
                    nonChoiceModuleDisclosureRes(moduleId)?.let(context::getString)
                },
            )
        }
    }

    companion object {
        fun from(preview: EnrollmentPreviewResponse, labels: Labels): StudyDisclosureCopy {
            val manifest = preview.manifest
            val policy = manifest.participantPolicy
            return StudyDisclosureCopy(
                title = manifest.studyTitle,
                body = Body(
                    identity = listOf(
                        labels.responsibleInstitution(policy.responsibleInstitution),
                        labels.serverOperator(policy.serverOperator),
                        labels.researchContact(policy.researchContact),
                        labels.dataDestination(URI(manifest.serverOrigin).host),
                    ),
                    introduction = listOf(
                        labels.purpose to policy.purpose,
                        labels.expectedDuration to policy.expectedDuration,
                        labels.whatHappens to policy.procedures,
                    ),
                    functions = nonChoiceModuleDisclosureLines(preview, labels.nonChoiceDisclosure),
                    details = listOf(
                        labels.risks to policy.foreseeableRisks,
                        labels.benefits to policy.expectedBenefits,
                        labels.useAndSharing to policy.dataUseAndSharing,
                        labels.retention to (policy.retentionAndDeletion + "\n\n" +
                            if (manifest.withdrawalMode == WithdrawalMode.ERASE) labels.withdrawalPolicy else labels.withdrawalKeeps),
                    ),
                    footer = labels.effectiveAt(Utils.formatPolicyDate(policy.effectiveAt)) + "\n" + labels.version(policy.version),
                ),
                privacyPolicyUrl = policy.privacyPolicyUrl,
                consentDocumentUrl = policy.consentDocumentUrl,
                withdrawalUrl = policy.withdrawalUrl,
            )
        }
    }
}

/** An https URL with a host and no user info; anything unparseable is not one. */
private fun isPlainHttpsUrl(url: String): Boolean =
    runCatching { URI(url).let { it.scheme == "https" && !it.host.isNullOrBlank() && it.rawUserInfo == null } }.getOrDefault(false)

/** Prominent, affirmative study disclosure shown before any module-specific choice or enrollment. */
class StudyDisclosureActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_study_disclosure)

        val preview = intent.getStringExtra(EXTRA_PREVIEW)?.let { runCatching { adapter.fromJson(it) }.getOrNull() }
        if (preview == null) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        val copy = StudyDisclosureCopy.from(preview, StudyDisclosureCopy.Labels.fromResources(this))
        findViewById<TextView>(R.id.studyDisclosureTitle).text = copy.title
        renderBody(copy.body)
        findViewById<TextView>(R.id.disclosureVersion).text = copy.body.footer
        bindDocumentLinks(copy)
        bindDecision()
    }

    private fun renderBody(body: StudyDisclosureCopy.Body) {
        findViewById<ReadingGroup>(R.id.studyDisclosureBody).apply {
            val identity = card()
            body.identity.forEach { identity.fact(it) }
            val information = card()
            body.introduction.forEach { (title, value) -> information.section(title, value) }
            body.details.forEachIndexed { i, (title, value) ->
                information.section(title, if (i == body.details.lastIndex) value.substringBeforeLast("\n\n") else value)
            }
            if (body.functions.isNotEmpty()) renderFunctions(body.functions)
            stack(callout(R.drawable.symbol_help, body.details.last().second.substringAfterLast("\n\n")), R.dimen.eq_space_4)
        }
    }

    private fun ReadingGroup.renderFunctions(functions: List<String>) {
        section(getString(R.string.disclosure_enabled_functions))
        caption(getString(R.string.disclosure_enabled_functions_body))
        functions.forEach {
            val separator = if ('—' in it) '—' else ':'
            val content = it.substringAfter(separator, "").trim()
            if (content.isEmpty()) card().heading(it)
            else card().section(it.substringBefore(separator).trim(), content)
        }
    }

    private fun bindDocumentLinks(copy: StudyDisclosureCopy) {
        listOf(R.id.studyPrivacyButton, R.id.studyWithdrawalButton, R.id.studyConsentDocumentButton).forEach {
            findViewById<MaterialButton>(it).asLink(R.drawable.symbol_description)
        }
        val privacyUrl = copy.privacyPolicyUrl
        findViewById<MaterialButton>(R.id.studyPrivacyButton).setOnClickListener { openHttps(privacyUrl) }
        val withdrawalUrl = copy.withdrawalUrl?.takeIf(::isPlainHttpsUrl)
        findViewById<MaterialButton>(R.id.studyWithdrawalButton).apply {
            visibility = if (withdrawalUrl == null) View.GONE else View.VISIBLE
            setOnClickListener { withdrawalUrl?.let(::openHttps) }
        }
        val consentUrl = copy.consentDocumentUrl
        findViewById<MaterialButton>(R.id.studyConsentDocumentButton).apply {
            visibility = if (consentUrl == null) View.GONE else View.VISIBLE
            setOnClickListener { consentUrl?.let(::openHttps) }
        }
    }

    /** Accept is enabled only while the eligibility attestation is checked; either button ends the screen. */
    private fun bindDecision() {
        val attestation = findViewById<com.google.android.material.checkbox.MaterialCheckBox>(R.id.studyEligibilityAttestation)
        val accept = findViewById<MaterialButton>(R.id.acceptStudyDisclosureButton)
        accept.isEnabled = attestation.isChecked
        attestation.setOnCheckedChangeListener { _, checked -> accept.isEnabled = checked }
        accept.setOnClickListener {
            if (!attestation.isChecked) return@setOnClickListener
            setResult(RESULT_OK)
            finish()
        }
        findViewById<MaterialButton>(R.id.declineStudyDisclosureButton).setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    private fun openHttps(url: String) {
        ExternalLinks.openHttps(this, url)
    }

    companion object {
        private const val EXTRA_PREVIEW = "study_disclosure_preview"
        private val adapter = ChronicleJson.moshi.adapter(EnrollmentPreviewResponse::class.java)

        // Resolve participant labels on each creation, including a change of app language.
        fun intent(context: Context, preview: EnrollmentPreviewResponse): Intent =
            Intent(context, StudyDisclosureActivity::class.java).putExtra(EXTRA_PREVIEW, adapter.toJson(preview))
    }
}
