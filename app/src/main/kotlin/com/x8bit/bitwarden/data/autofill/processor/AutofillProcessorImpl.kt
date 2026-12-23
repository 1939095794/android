package com.x8bit.bitwarden.data.autofill.processor

import android.annotation.SuppressLint
import android.content.Context
import android.os.CancellationSignal
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.bitwarden.core.data.manager.dispatcher.DispatcherManager
import com.bitwarden.policies.PolicyType
import com.bitwarden.ui.platform.base.util.toHostOrPathOrNull
import com.bitwarden.vault.CardView
import com.bitwarden.vault.CipherListViewType
import com.bitwarden.vault.CipherRepromptType
import com.bitwarden.vault.CipherType
import com.bitwarden.vault.CipherView
import com.bitwarden.vault.LoginUriView
import com.bitwarden.vault.LoginView
import com.bitwarden.vault.PasswordHistoryView
import com.x8bit.bitwarden.data.autofill.builder.FillResponseBuilder
import com.x8bit.bitwarden.data.autofill.builder.FilledDataBuilder
import com.x8bit.bitwarden.data.autofill.builder.SaveInfoBuilder
import com.x8bit.bitwarden.data.autofill.model.AutofillAppInfo
import com.x8bit.bitwarden.data.autofill.model.AutofillPartition
import com.x8bit.bitwarden.data.autofill.model.AutofillRequest
import com.x8bit.bitwarden.data.autofill.model.AutofillSaveItem
import com.x8bit.bitwarden.data.autofill.model.AutofillView
import com.x8bit.bitwarden.data.autofill.parser.AutofillParser
import com.x8bit.bitwarden.data.auth.repository.AuthRepository
import com.x8bit.bitwarden.data.autofill.util.createAutofillSavedItemIntentSender
import com.x8bit.bitwarden.data.autofill.util.login
import com.x8bit.bitwarden.data.autofill.util.toAutofillSaveItem
import com.x8bit.bitwarden.data.platform.manager.PolicyManager
import com.x8bit.bitwarden.data.platform.manager.ciphermatching.CipherMatchingManager
import com.x8bit.bitwarden.data.platform.repository.SettingsRepository
import com.x8bit.bitwarden.data.platform.util.isActive
import com.x8bit.bitwarden.data.vault.manager.VaultLockManager
import com.x8bit.bitwarden.data.vault.repository.VaultRepository
import com.x8bit.bitwarden.data.vault.repository.model.CreateCipherResult
import com.x8bit.bitwarden.data.vault.manager.model.GetCipherResult
import com.x8bit.bitwarden.data.vault.repository.model.UpdateCipherResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import java.time.Clock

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
) : AutofillProcessor {

    /**
     * The coroutine scope for launching asynchronous operations.
     */
    private val scope: CoroutineScope = CoroutineScope(dispatcherManager.unconfined)

    /**
     * Used for timestamps written into newly saved or updated ciphers.
     */
    private val clock: Clock = Clock.systemDefaultZone()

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
        if (activeUserId != null && vaultLockManager.isVaultUnlocked(activeUserId)) {
            // Save directly into the vault in the background so the user is no longer sent
            // into the app to confirm the same credentials a second time. This is only
            // possible while the vault is unlocked, because locking destroys the user's
            // in-memory SDK crypto client needed to encrypt the new cipher.
            scope.launch {
                saveAutofillItemInBackground(
                    context = autofillAppInfo.context,
                    autofillSaveItem = autofillSaveItem,
                )
            }
            saveCallback.onSuccess()
        } else {
            // The vault is locked (or there is no active user): fall back to the original
            // flow that opens the app so the user can unlock and save the item there.
            saveCallback.onSuccess(
                createAutofillSavedItemIntentSender(
                    autofillAppInfo = autofillAppInfo,
                    autofillSaveItem = autofillSaveItem,
                ),
            )
        }
    }

    /**
     * Persist the [autofillSaveItem] without launching the app. Updates a matching active
     * login cipher when one exists, otherwise creates a new cipher. Shows a notification on
     * failure since there is no UI for the user to observe the result.
     */
    private suspend fun saveAutofillItemInBackground(
        context: Context,
        autofillSaveItem: AutofillSaveItem,
    ) {
        val succeeded = try {
            when (autofillSaveItem) {
                is AutofillSaveItem.Login -> saveLogin(autofillSaveItem)
                is AutofillSaveItem.Card -> saveCard(autofillSaveItem)
            }
        } catch (e: Exception) {
            Timber.e(e, "Autofill background save failed")
            false
        }
        if (!succeeded) {
            showSaveErrorNotification(context)
        }
    }

    private suspend fun saveLogin(item: AutofillSaveItem.Login): Boolean {
        val matchedCipherId = findMatchingCipherId(item)
        val newLogin = LoginView(
            username = item.username?.takeIf { it.isNotBlank() },
            password = item.password?.takeIf { it.isNotBlank() },
            passwordRevisionDate = null,
            uris = item.uri
                ?.takeIf { it.isNotBlank() }
                ?.let { listOf(LoginUriView(uri = it, match = null, uriChecksum = null)) },
            totp = null,
            autofillOnPageLoad = null,
            httpAuthenticationEnabled = null,
            fido2Credentials = null,
        )

        return if (matchedCipherId != null) {
            val originalCipher = (vaultRepository.getCipher(matchedCipherId) as? GetCipherResult.Success)
                ?.cipherView
                ?: return false
            val updatedCipher = originalCipher.copy(
                login = newLogin,
                passwordHistory = buildPasswordHistory(
                    originalPassword = originalCipher.login?.password,
                    originalHistory = originalCipher.passwordHistory,
                    newPassword = item.password,
                ),
                revisionDate = clock.instant(),
            )
            vaultRepository.updateCipher(
                cipherId = matchedCipherId,
                cipherView = updatedCipher,
            ) is UpdateCipherResult.Success
        } else {
            vaultRepository.createCipher(
                cipherView = buildNewCipherView(
                    name = item.uri?.toHostOrPathOrNull() ?: item.username ?: "Autofill Login",
                    login = newLogin,
                ),
            ) is CreateCipherResult.Success
        }
    }

    private suspend fun saveCard(item: AutofillSaveItem.Card): Boolean {
        val cardView = CardView(
            cardholderName = item.cardholderName?.takeIf { it.isNotBlank() },
            expMonth = item.expirationMonth?.takeIf { it.isNotBlank() },
            expYear = item.expirationYear?.takeIf { it.isNotBlank() },
            code = item.securityCode?.takeIf { it.isNotBlank() },
            brand = item.brand?.takeIf { it.isNotBlank() },
            number = item.number?.takeIf { it.isNotBlank() },
        )
        return vaultRepository.createCipher(
            cipherView = buildNewCipherView(name = "Autofill Card", card = cardView),
        ) is CreateCipherResult.Success
    }

    /**
     * Find the id of an active login cipher matching the saved URI and username, mirroring
     * the matching used by the in-app add/edit screen.
     */
    private suspend fun findMatchingCipherId(item: AutofillSaveItem.Login): String? {
        val uri = item.uri?.takeIf { it.isNotBlank() } ?: return null
        val matchUri = if (uri.startsWith("http://") || uri.startsWith("https://") || uri.startsWith("androidapp://")) {
            uri
        } else {
            "https://$uri"
        }
        val loginCiphers = vaultRepository
            .vaultDataStateFlow
            .value
            .data
            ?.decryptCipherListResult
            ?.successes
            ?.filter { it.type is CipherListViewType.Login && it.isActive }
            ?: return null

        return cipherMatchingManager
            .filterCiphersForMatches(cipherListViews = loginCiphers, matchUri = matchUri)
            .firstOrNull { it.login?.username == item.username }
            ?.id
    }

    private fun buildPasswordHistory(
        originalPassword: String?,
        originalHistory: List<PasswordHistoryView>?,
        newPassword: String?,
    ): List<PasswordHistoryView>? {
        val newEntry = if (!originalPassword.isNullOrEmpty() && originalPassword != newPassword) {
            listOf(PasswordHistoryView(password = originalPassword, lastUsedDate = clock.instant()))
        } else {
            emptyList()
        }
        return (newEntry + originalHistory.orEmpty())
            .sortedByDescending { it.lastUsedDate }
            .take(5)
            .ifEmpty { null }
    }

    private fun buildNewCipherView(
        name: String,
        login: LoginView? = null,
        card: CardView? = null,
    ): CipherView {
        val now = clock.instant()
        return CipherView(
            id = null,
            collectionIds = emptyList(),
            key = null,
            edit = true,
            viewPassword = true,
            localData = null,
            attachments = null,
            organizationUseTotp = false,
            passwordHistory = null,
            permissions = null,
            creationDate = now,
            deletedDate = null,
            revisionDate = now,
            archivedDate = null,
            attachmentDecryptionFailures = null,
            partial = false,
            type = if (login != null) CipherType.LOGIN else CipherType.CARD,
            identity = null,
            secureNote = null,
            login = login,
            card = card,
            sshKey = null,
            bankAccount = null,
            driversLicense = null,
            passport = null,
            name = name,
            notes = null,
            favorite = false,
            folderId = null,
            organizationId = null,
            reprompt = CipherRepromptType.NONE,
            fields = emptyList(),
        )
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
                val saveInfo = saveInfoBuilder.build(
                    autofillPartition = autofillRequest.partition,
                    fillRequest = fillRequest,
                    packageName = autofillRequest.packageName,
                    isUpdate = isMatchingVaultItem(autofillRequest),
                )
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

    @SuppressLint("MissingPermission")
    private fun showSaveErrorNotification(context: Context) {
        val notificationManager = NotificationManagerCompat.from(context)
        val channelId = "autofill_save_error_channel"
        notificationManager.createNotificationChannel(
            NotificationChannelCompat
                .Builder(channelId, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("自动填充保存失败")
                .build(),
        )
        if (!notificationManager.areNotificationsEnabled()) return
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Bitwarden 自动填充")
            .setContentText("保存失败，请打开 Bitwarden 手动添加该账号")
            .setAutoCancel(true)
            .build()
        notificationManager.notify(AUTOFILL_SAVE_ERROR_NOTIFICATION_ID, notification)
    }
}

private const val AUTOFILL_SAVE_ERROR_NOTIFICATION_ID: Int = 2_6072_023