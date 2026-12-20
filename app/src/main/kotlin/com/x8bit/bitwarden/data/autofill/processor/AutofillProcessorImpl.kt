package com.x8bit.bitwarden.data.autofill.processor

import android.os.CancellationSignal
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import com.bitwarden.core.data.manager.dispatcher.DispatcherManager
import com.bitwarden.policies.PolicyType
import com.bitwarden.vault.CipherListViewType
import com.x8bit.bitwarden.data.autofill.builder.FillResponseBuilder
import com.x8bit.bitwarden.data.autofill.builder.FilledDataBuilder
import com.x8bit.bitwarden.data.autofill.builder.SaveInfoBuilder
import com.x8bit.bitwarden.data.autofill.model.AutofillAppInfo
import com.x8bit.bitwarden.data.autofill.model.AutofillPartition
import com.x8bit.bitwarden.data.autofill.model.AutofillRequest
import com.x8bit.bitwarden.data.autofill.model.AutofillView
import com.x8bit.bitwarden.data.autofill.parser.AutofillParser
import com.x8bit.bitwarden.data.autofill.util.login
import com.x8bit.bitwarden.data.autofill.util.createAutofillSavedItemIntentSender
import com.x8bit.bitwarden.data.autofill.util.toAutofillSaveItem
import com.x8bit.bitwarden.data.platform.manager.PolicyManager
import com.x8bit.bitwarden.data.platform.manager.ciphermatching.CipherMatchingManager
import com.x8bit.bitwarden.data.platform.repository.SettingsRepository
import com.x8bit.bitwarden.data.platform.util.isActive
import com.x8bit.bitwarden.data.vault.repository.VaultRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * The default implementation of [AutofillProcessor]. Its purpose is to handle autofill related
 * processing.
 */
@Suppress("LongParameterList")
class AutofillProcessorImpl(
    dispatcherManager: DispatcherManager,
    private val policyManager: PolicyManager,
    private val filledDataBuilder: FilledDataBuilder,
    private val fillResponseBuilder: FillResponseBuilder,
    private val parser: AutofillParser,
    private val saveInfoBuilder: SaveInfoBuilder,
    private val settingsRepository: SettingsRepository,
    private val vaultRepository: VaultRepository,
    private val cipherMatchingManager: CipherMatchingManager,
) : AutofillProcessor {

    /**
     * The coroutine scope for launching asynchronous operations.
     */
    private val scope: CoroutineScope = CoroutineScope(dispatcherManager.unconfined)

    /**
     * The job being used to process the fill request.
     */
    private var job: Job = Job().apply { complete() }

    override fun processFillRequest(
        autofillAppInfo: AutofillAppInfo,
        cancellationSignal: CancellationSignal,
        fillCallback: FillCallback,
        request: FillRequest,
    ) {
        Timber.d("Begin processing Autofill fill request -- ${request.id}")
        // Set the listener so that any long running work is cancelled when it is no longer needed.
        cancellationSignal.setOnCancelListener {
            Timber.d("Autofill job cancelled")
            job.cancel()
        }
        // Process the OS data and handle invoking the callback with the result.
        job.cancel()
        job = scope.launch {
            process(
                autofillAppInfo = autofillAppInfo,
                fillCallback = fillCallback,
                fillRequest = request,
            )
        }
    }

    override fun processSaveRequest(
        autofillAppInfo: AutofillAppInfo,
        request: SaveRequest,
        saveCallback: SaveCallback,
    ) {
        if (settingsRepository.isAutofillSavePromptDisabled) {
            saveCallback.onSuccess()
            return
        }

        if (policyManager.getActivePolicies(PolicyType.ORGANIZATION_DATA_OWNERSHIP).any()) {
            saveCallback.onSuccess()
            return
        }

        request
            .fillContexts
            .lastOrNull()
            ?.structure
            ?.let { assistStructure ->
                val autofillRequest = parser.parse(
                    assistStructure = assistStructure,
                    autofillAppInfo = autofillAppInfo,
                )

                when (autofillRequest) {
                    is AutofillRequest.Fillable -> {
                        autofillRequest
                            .toAutofillSaveItem()
                            ?.let { autofillSaveItem ->
                                createAutofillSavedItemIntentSender(
                                    autofillAppInfo = autofillAppInfo,
                                    autofillSaveItem = autofillSaveItem,
                                )
                            }
                            ?.let { saveCallback.onSuccess(it) }
                            ?: saveCallback.onSuccess()
                    }

                    AutofillRequest.Unfillable -> saveCallback.onSuccess()
                }
            }
            ?: saveCallback.onSuccess()
    }

    /**
     * Process the [fillRequest] and invoke the [FillCallback] with the response.
     */
    private suspend fun process(
        autofillAppInfo: AutofillAppInfo,
        fillCallback: FillCallback,
        fillRequest: FillRequest,
    ) {
        // Parse the OS data into an [AutofillRequest] for easier processing.
        val autofillRequest = parser.parse(
            autofillAppInfo = autofillAppInfo,
            fillRequest = fillRequest,
        )
        when (autofillRequest) {
            is AutofillRequest.Fillable -> {
                Timber.d("Autofill request is Fillable -- ${fillRequest.id}")
                // Fulfill the [autofillRequest].
                val filledData = filledDataBuilder.build(
                    autofillRequest = autofillRequest,
                )
                val saveInfo = saveInfoBuilder.build(
                    autofillPartition = autofillRequest.partition,
                    fillRequest = fillRequest,
                    packageName = autofillRequest.packageName,
                    isUpdate = isMatchingVaultItem(autofillRequest),
                )

                // Load the filledData and saveInfo into a FillResponse.
                val response = fillResponseBuilder.build(
                    autofillAppInfo = autofillAppInfo,
                    filledData = filledData,
                    saveInfo = saveInfo,
                )

                @Suppress("TooGenericExceptionCaught")
                try {
                    Timber.d("Autofill request success: Fillable -- ${fillRequest.id}")
                    fillCallback.onSuccess(response)
                } catch (e: RuntimeException) {
                    // This is to catch any TransactionTooLargeExceptions that could occur here.
                    // These exceptions get wrapped as a RuntimeException.
                    Timber.e(e, "Autofill Error")
                }
            }

            AutofillRequest.Unfillable -> {
                // If we are unable to fulfill the request, we should invoke the callback
                // with null. This effectively disables autofill for this view set and
                // allows the [AutofillService] to be unbound.
                Timber.d("Autofill request success: Unfillable -- ${fillRequest.id}")
                fillCallback.onSuccess(null)
            }
        }
    }

    /**
     * Returns true when the fill request matches an existing active login cipher, meaning the
     * upcoming save will update that item instead of creating a new one.
     */
    private suspend fun isMatchingVaultItem(request: AutofillRequest.Fillable): Boolean {
        val partition = request.partition as? AutofillPartition.Login ?: return false
        val uri = request.uri ?: return false
        val matchUri = if (uri.startsWith("http://") || uri.startsWith("https://")) {
            uri
        } else {
            "https://$uri"
        }
        val username = partition.views
            .filterIsInstance<AutofillView.Login.Username>()
            .firstOrNull()
            ?.data
            ?.textValue

        val loginCiphers = vaultRepository
            .vaultDataStateFlow
            .value
            .data
            ?.decryptCipherListResult
            ?.successes
            ?.filter { it.type is CipherListViewType.Login && it.isActive }
            ?: return false

        return cipherMatchingManager
            .filterCiphersForMatches(cipherListViews = loginCiphers, matchUri = matchUri)
            .any { username == null || it.login?.username == username }
    }
}
