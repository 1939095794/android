package com.x8bit.bitwarden.data.credentials.manager

import android.app.Activity
import android.content.Intent
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.provider.ProviderCreateCredentialRequest
import androidx.credentials.provider.ProviderGetCredentialRequest
import com.bitwarden.core.data.manager.dispatcher.DispatcherManager
import com.bitwarden.sdk.Fido2CredentialStore
import com.bitwarden.fido.ClientData
import com.bitwarden.fido.Origin
import com.bitwarden.fido.UnverifiedAssetLink
import com.bitwarden.vault.CipherRepromptType
import com.bitwarden.vault.CipherType
import com.bitwarden.vault.CipherView
import com.bitwarden.vault.LoginUriView
import com.bitwarden.vault.LoginView
import com.x8bit.bitwarden.data.auth.repository.AuthRepository
import com.x8bit.bitwarden.data.platform.util.getAppOrigin
import com.x8bit.bitwarden.data.platform.util.getSignatureFingerprintAsHexString
import com.x8bit.bitwarden.data.credentials.model.Fido2CredentialAssertionResult
import com.x8bit.bitwarden.data.credentials.model.Fido2RegisterCredentialResult
import com.x8bit.bitwarden.data.credentials.util.getCreatePasskeyCredentialRequestOrNull
import com.x8bit.bitwarden.data.vault.datasource.sdk.VaultSdkSource
import com.x8bit.bitwarden.data.vault.datasource.sdk.model.RegisterFido2CredentialRequest
import com.x8bit.bitwarden.data.vault.datasource.sdk.util.toAndroidAttestationResponse
import com.x8bit.bitwarden.data.vault.manager.model.GetCipherResult
import com.x8bit.bitwarden.data.vault.repository.VaultRepository
import com.x8bit.bitwarden.data.vault.repository.model.CreateCipherResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Completes passkey creation and assertion directly from the standalone unlock dialog, so the
 * full app UI (MainActivity) is never launched by Credential Manager pending intents.
 *
 * The OS Credential Manager selector itself remains mandatory on Android; only the provider
 * activity launched after the user picks Bitwarden is replaced with the compact unlock sheet.
 */
@Singleton
class PasskeyStandaloneCompletionManager @Inject constructor(
    private val authRepository: AuthRepository,
    private val vaultRepository: VaultRepository,
    private val bitwardenCredentialManager: BitwardenCredentialManager,
    private val vaultSdkSource: VaultSdkSource,
    private val fido2CredentialStore: Fido2CredentialStore,
    private val json: Json,
    private val clock: Clock,
    dispatcherManager: DispatcherManager,
) {
    private val ioScope = CoroutineScope(dispatcherManager.io)

    fun completePasskeyCreation(
        intent: Intent,
        onResult: (Int, Intent?) -> Unit,
    ) {
        ioScope.launch {
            val systemRequest = runCatching {
                PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent)
            }.getOrNull()
            val createRequest = systemRequest?.getCreatePasskeyCredentialRequestOrNull()
            val userId = authRepository.userStateFlow.value?.activeUserId
            val resultIntent = Intent()
            Timber.d("Passkey creation: requestPresent=${systemRequest != null}, createPresent=${createRequest != null}, user=$userId")
            if (systemRequest == null || createRequest == null || userId == null) {
                Timber.w("Passkey creation: missing system request or active user")
                PendingIntentHandler.setCreateCredentialException(
                    resultIntent,
                    CreateCredentialCancellationException(),
                )
                onResult(Activity.RESULT_OK, resultIntent)
                return@launch
            }
            val callingAppInfo = systemRequest.callingAppInfo
            val host = callingAppInfo.getAppOrigin()
                .removePrefix("android:apk-key-hash:")
                .ifBlank { callingAppInfo.packageName }
            val cipherView = buildNewPasskeyCipherView(name = host, uri = host)
            val result = runCatching {
                bitwardenCredentialManager.registerFido2Credential(
                    userId = userId,
                    callingAppInfo = callingAppInfo,
                    createPublicKeyCredentialRequest = createRequest,
                    selectedCipherView = cipherView,
                )
            }.getOrElse {
                Timber.e(it, "Passkey creation failed")
                Fido2RegisterCredentialResult.Error.InternalError
            }
            Timber.d("Passkey creation: register result=$result")
            when (result) {
                is Fido2RegisterCredentialResult.Success -> {
                    // Only persist the new cipher after registration succeeded with this cipherView.
                    val saved = vaultRepository.createCipher(cipherView = cipherView)
                    if (saved !is CreateCipherResult.Success) {
                        Timber.w("Passkey registered but cipher could not be saved")
                        PendingIntentHandler.setCreateCredentialException(
                            resultIntent,
                            CreateCredentialCancellationException(),
                        )
                    } else {
                        PendingIntentHandler.setCreateCredentialResponse(
                            resultIntent,
                            CreatePublicKeyCredentialResponse(result.responseJson),
                        )
                    }
                }
                else -> PendingIntentHandler.setCreateCredentialException(
                    resultIntent,
                    CreateCredentialCancellationException(),
                )
            }
            onResult(Activity.RESULT_OK, resultIntent)
        }
    }

    fun completePasskeyAssertion(
        intent: Intent,
        onResult: (Int, Intent?) -> Unit,
    ) {
        ioScope.launch {
            val systemRequest = runCatching {
                PendingIntentHandler.retrieveProviderGetCredentialRequest(intent)
            }.getOrNull()
            val userId = authRepository.userStateFlow.value?.activeUserId
            val cipherId = intent.getStringExtra(EXTRA_KEY_CIPHER_ID)
            val resultIntent = Intent()
            Timber.d("Passkey assertion: requestPresent=${systemRequest != null}, user=$userId, cipherId=$cipherId")
            if (systemRequest == null || userId == null || cipherId == null) {
                Timber.w("Passkey assertion: missing system request, cipherId or active user")
                PendingIntentHandler.setGetCredentialException(
                    resultIntent,
                    GetCredentialCancellationException(),
                )
                onResult(Activity.RESULT_OK, resultIntent)
                return@launch
            }
            val cipherView = (vaultRepository.getCipher(cipherId = cipherId) as? GetCipherResult.Success)
                ?.cipherView
            val option = systemRequest.credentialOptions
                .filterIsInstance<GetPublicKeyCredentialOption>()
                .firstOrNull()
            val result = if (cipherView == null || option == null) {
                Fido2CredentialAssertionResult.Error.InternalError
            } else {
                runCatching {
                    bitwardenCredentialManager.authenticateFido2Credential(
                        userId = userId,
                        callingAppInfo = systemRequest.callingAppInfo,
                        request = option,
                        selectedCipherView = cipherView,
                        origin = if (systemRequest.callingAppInfo.isOriginPopulated()) {
                            systemRequest.callingAppInfo.getAppOrigin()
                        } else {
                            null
                        },
                    )
                }.getOrElse {
                    Timber.e(it, "Passkey assertion failed")
                    Fido2CredentialAssertionResult.Error.InternalError
                }
            }
            Timber.d("Passkey assertion: result=$result")
            when (result) {
                is Fido2CredentialAssertionResult.Success -> {
                    PendingIntentHandler.setGetCredentialResponse(
                        resultIntent,
                        GetCredentialResponse(PublicKeyCredential(result.responseJson)),
                    )
                }
                else -> PendingIntentHandler.setGetCredentialException(
                    resultIntent,
                    GetCredentialCancellationException(),
                )
            }
            onResult(Activity.RESULT_OK, resultIntent)
        }
    }

    private fun buildNewPasskeyCipherView(
        name: String,
        uri: String,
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
            type = CipherType.LOGIN,
            identity = null,
            secureNote = null,
            login = LoginView(
                username = null,
                password = null,
                passwordRevisionDate = null,
                uris = listOf(LoginUriView(uri = uri, match = null, uriChecksum = null)),
                totp = null,
                autofillOnPageLoad = null,
                httpAuthenticationEnabled = null,
                fido2Credentials = null,
            ),
            card = null,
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

}
