package com.x8bit.bitwarden.data.credentials.manager

import android.app.Activity
import android.content.Intent
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.provider.BeginGetCredentialRequest
import androidx.credentials.provider.CallingAppInfo
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.provider.BeginGetCustomCredentialOption
import androidx.credentials.provider.BeginGetPublicKeyCredentialOption
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.provider.ProviderCreateCredentialRequest
import androidx.credentials.provider.ProviderGetCredentialRequest
import com.bitwarden.core.data.manager.dispatcher.DispatcherManager
import com.bitwarden.vault.CipherListView
import com.bitwarden.vault.CipherListViewType
import com.bitwarden.vault.CipherRepromptType
import com.bitwarden.core.data.repository.model.DataState
import com.x8bit.bitwarden.data.autofill.util.isActiveWithFido2Credentials
import com.x8bit.bitwarden.data.autofill.util.login
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.bitwarden.vault.CipherType
import com.bitwarden.vault.CipherView
import com.bitwarden.vault.LoginUriView
import com.bitwarden.vault.LoginView
import com.x8bit.bitwarden.data.auth.repository.AuthRepository
import com.x8bit.bitwarden.data.platform.util.getAppOrigin
import com.x8bit.bitwarden.data.platform.util.toUriOrNull
import com.x8bit.bitwarden.data.credentials.model.Fido2CredentialAssertionResult
import com.x8bit.bitwarden.data.credentials.model.ValidateOriginResult
import com.x8bit.bitwarden.data.credentials.parser.RelyingPartyParser
import com.x8bit.bitwarden.data.credentials.model.Fido2RegisterCredentialResult
import com.x8bit.bitwarden.data.credentials.util.getCreatePasskeyCredentialRequestOrNull
import com.x8bit.bitwarden.data.vault.manager.model.GetCipherResult
import com.x8bit.bitwarden.data.vault.repository.VaultRepository
import com.x8bit.bitwarden.data.platform.manager.ciphermatching.CipherMatchingManager
import com.bitwarden.ui.platform.base.util.toAndroidAppUriString
import com.x8bit.bitwarden.data.credentials.model.PasskeyAttestationOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.time.Clock
import java.util.Base64
import java.util.UUID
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
    private val originManager: OriginManager,
    private val relyingPartyParser: RelyingPartyParser,
    private val clock: Clock,
    private val cipherMatchingManager: CipherMatchingManager,
    private val json: Json,
    dispatcherManager: DispatcherManager,
) {
    private val ioScope = CoroutineScope(dispatcherManager.io)

    fun completePasskeyCreation(
        intent: Intent,
        onSelectCipherForCreation: ((List<CipherListView>, String, (CipherListView?) -> Unit) -> Unit)? = null,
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
            val attestationOptions = runCatching {
                json.decodeFromString<PasskeyAttestationOptions>(createRequest.requestJson)
            }.getOrNull()
            // Match upstream CreateCredentialRequestExtensions: prefer the RP name and origin,
            // then fall back to androidapp://<package> (never a raw apk-key-hash string).
            val appUri = callingAppInfo.packageName.toAndroidAppUriString()
            val rpUri = createRequest.origin
                ?.toUriOrNull()
                ?.toString()
                ?.takeUnless { it.startsWith("android:apk-key-hash:") }
                ?: appUri
            val entryName = attestationOptions?.relyingParty?.name?.takeIf { it.isNotBlank() }
                ?: callingAppInfo.packageName
            val username = attestationOptions?.user?.name?.takeIf { it.isNotBlank() }
            val candidates = findMatchingCiphersForCreation(appUri, rpUri)
            Timber.d(
                "Passkey creation: callingApp=" + callingAppInfo.packageName + ", " +
                    "rpUri=" + rpUri + ", entryName=" + entryName + ", " +
                    "matchingCiphers=" + candidates.size,
            )
            if (onSelectCipherForCreation != null && candidates.isNotEmpty()) {
                onSelectCipherForCreation(candidates, entryName) { selected ->
                    ioScope.launch {
                        val cipherView = selected?.let {
                            (vaultRepository.getCipher(cipherId = it.id.orEmpty()) as? GetCipherResult.Success)?.cipherView
                        } ?: buildNewPasskeyCipherView(
                            name = entryName,
                            uri = rpUri,
                            username = username,
                        )
                        registerPasskey(
                            userId = userId,
                            callingAppInfo = callingAppInfo,
                            createRequest = createRequest,
                            cipherView = cipherView,
                            resultIntent = resultIntent,
                            onResult = onResult,
                        )
                    }
                }
                return@launch
            }
            val cipherView = buildNewPasskeyCipherView(
                name = entryName,
                uri = rpUri,
                username = username,
            )
            registerPasskey(
                userId = userId,
                callingAppInfo = callingAppInfo,
                createRequest = createRequest,
                cipherView = cipherView,
                resultIntent = resultIntent,
                onResult = onResult,
            )
        }
    }

    private fun registerPasskey(
        userId: String,
        callingAppInfo: CallingAppInfo,
        createRequest: CreatePublicKeyCredentialRequest,
        cipherView: CipherView,
        resultIntent: Intent,
        onResult: (Int, Intent?) -> Unit,
    ) {
        ioScope.launch {
            // User verification was already performed by the standalone unlock dialog (or the
            // system biometric prompt); mirror the upstream CredentialProviderViewModel so the
            // SDK does not fail a UV-required attestation request.
            bitwardenCredentialManager.isUserVerified = true
            Timber.d(
                "Passkey creation: callingApp=" + callingAppInfo.packageName + ", " +
                    "requestJsonLen=" + createRequest.requestJson.length,
            )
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
            bitwardenCredentialManager.isUserVerified = false
            Timber.d("Passkey creation: register result=$result")
            when (result) {
                is Fido2RegisterCredentialResult.Success -> {
                    // The SDK already persisted the new passkey cipher via
                    // Fido2CredentialStoreImpl.saveCredential() during registration. Creating it
                    // again here duplicates the vault entry and can fail the pending intent.
                    PendingIntentHandler.setCreateCredentialResponse(
                        resultIntent,
                        CreatePublicKeyCredentialResponse(result.responseJson),
                    )
                }
                else -> PendingIntentHandler.setCreateCredentialException(
                    resultIntent,
                    CreateCredentialCancellationException(),
                )
            }
            onResult(Activity.RESULT_OK, resultIntent)
        }
    }

    private suspend fun findMatchingCiphersForCreation(
        appUri: String,
        rpUri: String,
    ): List<CipherListView> {
        val loadedState = withTimeoutOrNull(WAIT_FOR_DECRYPT_TIMEOUT_MS) {
            vaultRepository.decryptCipherListResultStateFlow.first { it is DataState.Loaded }
        }
        val ciphers = loadedState?.data?.successes.orEmpty()
            .filter { it.login != null && it.id != null }
        val matched = cipherMatchingManager.filterCiphersForMatches(ciphers, appUri)
            .plus(cipherMatchingManager.filterCiphersForMatches(ciphers, rpUri))
            .plus(
                ciphers.filter { cipher ->
                    cipher.login?.uris.orEmpty().any { uri ->
                        val value = uri.uri.orEmpty()
                        value.equals(appUri, ignoreCase = true) ||
                            value.equals(rpUri, ignoreCase = true)
                    }
                },
            )
            .distinctBy { it.id }
        Timber.d("Passkey creation candidates: appUri=$appUri, rpUri=$rpUri, count=${matched.size}")
        return matched
    }

    fun completePasskeyAssertion(
        intent: Intent,
        onResult: (Int, Intent?) -> Unit,
    ) {
        ioScope.launch {
            val systemRequest = runCatching {
                PendingIntentHandler.retrieveProviderGetCredentialRequest(intent)
            }.getOrNull()
            val beginRequest = runCatching {
                PendingIntentHandler.retrieveBeginGetCredentialRequest(intent)
            }.getOrNull()
            val userId = authRepository.userStateFlow.value?.activeUserId
            val explicitCipherId = intent.getStringExtra(EXTRA_KEY_CIPHER_ID)
            val resultIntent = Intent()
            Timber.d("Passkey assertion: providerRequest=${systemRequest != null}, beginRequest=${beginRequest != null}, user=$userId, explicitCipherId=$explicitCipherId")
            if ((systemRequest == null && beginRequest == null) || userId == null) {
                Timber.w("Passkey assertion: missing system request or active user")
                PendingIntentHandler.setGetCredentialException(
                    resultIntent,
                    GetCredentialCancellationException(),
                )
                onResult(Activity.RESULT_OK, resultIntent)
                return@launch
            }
            val beginOption = beginRequest?.beginGetCredentialOptions
                ?.filterIsInstance<BeginGetPublicKeyCredentialOption>()
                ?.firstOrNull()
            val customOption = beginRequest?.beginGetCredentialOptions
                ?.filterIsInstance<BeginGetCustomCredentialOption>()
                ?.firstOrNull {
                    it.type == "android.credentials.TYPE_PUBLIC_KEY_CREDENTIAL" ||
                        it.type == "androidx.credentials.TYPE_PUBLIC_KEY_CREDENTIAL"
                }
            val option = systemRequest?.credentialOptions
                ?.filterIsInstance<GetPublicKeyCredentialOption>()
                ?.firstOrNull()
                ?: beginOption?.let {
                    GetPublicKeyCredentialOption(
                        requestJson = it.requestJson,
                        clientDataHash = it.clientDataHash,
                    )
                }
                ?: customOption?.candidateQueryData?.getString(
                    "androidx.credentials.BUNDLE_KEY_REQUEST_JSON",
                )?.let { requestJson ->
                    GetPublicKeyCredentialOption(
                        requestJson = requestJson,
                        clientDataHash = customOption.candidateQueryData.getByteArray(
                            "androidx.credentials.BUNDLE_KEY_CLIENT_DATA_HASH",
                        ),
                    )
                }
            val callingAppInfo = systemRequest?.callingAppInfo ?: beginRequest?.callingAppInfo
            Timber.d(
                "Passkey assertion: optionPresent=${option != null}, " +
                    "callingAppInfoPresent=${callingAppInfo != null}",
            )
            // Locked-vault unlock path: no cipherId in the intent, so find the matching passkey
            // cipher from the decrypted list using allowCredentials / rpId.
            val cipherId = explicitCipherId ?: option?.let { findMatchingCipherId(it) }
            Timber.d("Passkey assertion: matched cipherId=$cipherId")
            val cipherView = cipherId?.let {
                (vaultRepository.getCipher(cipherId = it) as? GetCipherResult.Success)?.cipherView
            }
            val result = if (cipherView == null || option == null || callingAppInfo == null) {
                Fido2CredentialAssertionResult.Error.InternalError
            } else {
                runCatching {
                    val relyingPartyId = relyingPartyParser.parse(option)
                        ?: return@runCatching Fido2CredentialAssertionResult.Error.MissingHostUrl
                    val effectiveCallingAppInfo = callingAppInfo
                    val originResult = originManager.validateOrigin(
                        relyingPartyId = relyingPartyId,
                        callingAppInfo = effectiveCallingAppInfo,
                    )
                    val origin = (originResult as? ValidateOriginResult.Success)?.origin
                        ?: return@runCatching Fido2CredentialAssertionResult.Error.InternalError
                    bitwardenCredentialManager.authenticateFido2Credential(
                        userId = userId,
                        callingAppInfo = effectiveCallingAppInfo,
                        request = option,
                        selectedCipherView = cipherView,
                        origin = origin,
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
        username: String? = null,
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
                username = username,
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

    /**
     * Finds the cipher holding the passkey requested by [option] after the vault is decrypted.
     * Mirrors BitwardenCredentialManagerImpl: match allowCredentials ids first, then rpId.
     *
     * The decrypted list is read directly from the [DataState.Loaded] value returned by
     * [VaultRepository.decryptCipherListResultStateFlow]. Do not read it from
     * [VaultRepository.vaultDataStateFlow] without collecting: that flow is a WhileSubscribed
     * StateFlow and its value stays stale (Loading) when nothing is subscribed (e.g. when the
     * compact unlock sheet is the only UI).
     */
    private suspend fun findMatchingCipherId(
        option: GetPublicKeyCredentialOption,
    ): String? {
        val loadedState = withTimeoutOrNull(WAIT_FOR_DECRYPT_TIMEOUT_MS) {
            vaultRepository.decryptCipherListResultStateFlow.first { it is DataState.Loaded }
        }
        val cipherListViews = loadedState?.data?.successes.orEmpty()
        Timber.d("Passkey match: decryptState=${loadedState?.javaClass?.simpleName}, ciphers=${cipherListViews.size}")
        if (cipherListViews.isEmpty()) return null
        val relyingPartyIds = setOfNotNull(relyingPartyParser.parse(option)?.lowercase())
        val allowedIds = runCatching {
            json.parseToJsonElement(option.requestJson).jsonObject["allowCredentials"]?.jsonArray
                ?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }
        }.getOrDefault(emptyList()).orEmpty()
        return selectMatchingCipherId(
            cipherListViews = cipherListViews,
            relyingPartyIds = relyingPartyIds,
            allowedCredentialIds = allowedIds,
        )
    }
}

/**
 * Returns the id of the first active cipher holding a passkey that matches [relyingPartyIds]
 * and [allowedCredentialIds] (when the latter is non-empty).
 * Mirror of BitwardenCredentialManagerImpl's unlocked matching so that the locked-vault unlock
 * path selects the same passkey the system selector would have shown.
 */
internal fun selectMatchingCipherId(
    cipherListViews: List<CipherListView>,
    relyingPartyIds: Set<String>,
    allowedCredentialIds: List<String>,
): String? {
    val allowedIdBytes = allowedCredentialIds.takeIf { it.isNotEmpty() }
        ?.mapNotNull { it.toBase64UrlBytesOrNull() }
    val matchingCipherIds = cipherListViews
        .filter { it.isActiveWithFido2Credentials }
        .flatMap { cipherListView ->
            cipherListView.login?.fido2Credentials.orEmpty()
                .filter { cred -> relyingPartyIds.isEmpty() || cred.rpId.lowercase() in relyingPartyIds }
                .filter { cred ->
                    val credId = cred.credentialId.toGuidBytesOrNull() ?: return@filter false
                    allowedIdBytes == null || allowedIdBytes.any { it.contentEquals(credId) }
                }
                .map { cipherListView.id.orEmpty() }
        }
    return matchingCipherIds.firstOrNull { it.isNotEmpty() }
}

private fun String.toGuidBytesOrNull(): ByteArray? = if (startsWith("b64.")) {
    runCatching { Base64.getUrlDecoder().decode(removePrefix("b64.")) }.getOrNull()
} else {
    runCatching {
        UUID.fromString(this).let { uuid ->
            ByteBuffer.allocate(16).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
        }
    }.getOrNull()
}

private fun String.toBase64UrlBytesOrNull(): ByteArray? = runCatching {
    val decoder = if (contains('-') || contains('_')) Base64.getUrlDecoder() else Base64.getDecoder()
    decoder.decode(this)
}.getOrNull()

private const val WAIT_FOR_DECRYPT_TIMEOUT_MS: Long = 10_000L