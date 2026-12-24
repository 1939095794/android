package com.x8bit.bitwarden.data.autofill.processor

import android.os.Build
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
import com.x8bit.bitwarden.data.autofill.manager.AutofillSaveManager
import com.x8bit.bitwarden.data.autofill.model.AutofillAppInfo
import com.x8bit.bitwarden.data.autofill.model.AutofillPartition
import com.x8bit.bitwarden.data.autofill.model.AutofillRequest
import com.x8bit.bitwarden.data.autofill.model.AutofillView
import com.x8bit.bitwarden.data.autofill.parser.AutofillParser
import com.x8bit.bitwarden.data.auth.repository.AuthRepository
import com.x8bit.bitwarden.data.autofill.util.createAutofillUnlockIntentSender
import com.x8bit.bitwarden.data.autofill.util.login
import com.x8bit.bitwarden.data.autofill.util.toAutofillSaveItem
import com.x8bit.bitwarden.data.platform.manager.PolicyManager
import com.x8bit.bitwarden.data.platform.manager.ciphermatching.CipherMatchingManager
import com.x8bit.bitwarden.data.platform.repository.SettingsRepository
import com.x8bit.bitwarden.data.platform.util.isActive
import com.x8bit.bitwarden.data.vault.manager.VaultLockManager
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
    private val authRepository: AuthRepository,
    private val vaultLockManager: VaultLockManager,
    private val autofillSaveManager: AutofillSaveManager,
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
        // Android 14+ 密码保存由 CredentialManager 的 CreatePassword 流程统一处理（独立解锁小窗），
        // 这里不再响应旧版 AutofillService 保存，避免同一次保存触发两个界面。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            saveCallback.onSuccess()
            return
        }
        if (settingsRepository.isAutofillSavePromptDisabled) {
            saveCallback.onSuccess()
            return
        }

        if (policyManager.getActivePolicies(PolicyType.ORGANIZATION_DATA_OWNERSHIP).any()) {
            saveCallback.onSuccess()
            return
        }

        val autofillSaveItem = request
            .fillContexts
            .lastOrNull()
            ?.structure
            ?.let { assistStructure ->
                parser.parse(
                    assistStructure = assistStructure,
                    autofillAppInfo = autofillAppInfo,
                )
            }
            ?.let { autofillRequest ->
                (autofillRequest as? AutofillRequest.Fillable)?.toAutofillSaveItem()
            }

        if (autofillSaveItem == null) {
            saveCallback.onSuccess()
            return
        }

        val activeUserId = authRepository.userStateFlow.value?.activeUserId
        when {
            activeUserId != null && vaultLockManager.isVaultUnlocked(activeUserId) -> {
                // The vault is already unlocked: save directly in the background so the user
                // is not sent into the app to confirm the same credentials a second time.
                autofillSaveManager.saveInBackground(
                    context = autofillAppInfo.context,
                    autofillSaveItem = autofillSaveItem,
                )
                saveCallback.onSuccess()
            }
            activeUserId != null -> {
                // The vault is locked: show a standalone unlock dialog that saves the item
                // directly afterwards, instead of opening the app's add/edit screen.
                saveCallback.onSuccess(
                    createAutofillUnlockIntentSender(
                        autofillAppInfo = autofillAppInfo,
                        autofillSaveItem = autofillSaveItem,
                    ),
                )
            }
            else -> {
                // No account is signed in yet, so there is nothing to unlock. Never launch
                // MainActivity from the save flow; just notify the user to sign in and retry.
                autofillSaveManager.showSignInRequiredNotification(autofillAppInfo.context)
                saveCallback.onSuccess()
            }
        }
    }

    /**
     * Process the [fillRequest] and invoke the [FillCallback] with the response.
     */
    private suspend fun process(
        autofillAppInfo: AutofillAppInfo,
        fillCallback: FillCallback,
        fillRequest: FillRequest,
    ) {
        val autofillRequest = parser.parse(
            autofillAppInfo = autofillAppInfo,
            fillRequest = fillRequest,
        )
        when (autofillRequest) {
            is AutofillRequest.Fillable -> {
                Timber.d("Autofill request is Fillable -- ${fillRequest.id}")
                val filledData = filledDataBuilder.build(autofillRequest = autofillRequest)
                // Android 14+ 不再附带旧版自动填充保存提示，统一由 CredentialManager 处理。
                val saveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    null
                } else {
                    saveInfoBuilder.build(
                        autofillPartition = autofillRequest.partition,
                        fillRequest = fillRequest,
                        packageName = autofillRequest.packageName,
                        isUpdate = isMatchingVaultItem(autofillRequest),
                    )
                }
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
                    Timber.e(e, "Autofill Error")
                }
            }
            AutofillRequest.Unfillable -> {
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
        val matchUri = if (uri.startsWith("http://") || uri.startsWith("https://") || uri.startsWith("androidapp://")) {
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