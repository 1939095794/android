package com.x8bit.bitwarden.data.credentials.manager

import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.provider.BeginGetPasswordOption
import androidx.credentials.provider.BeginGetPublicKeyCredentialOption
import androidx.credentials.provider.CallingAppInfo
import androidx.credentials.provider.CredentialEntry
import androidx.credentials.provider.ProviderGetCredentialRequest
import com.bitwarden.core.data.manager.dispatcher.DispatcherManager
import com.bitwarden.core.data.util.asFailure
import com.bitwarden.core.data.util.asSuccess
import com.bitwarden.core.data.util.decodeFromStringOrNull
import com.bitwarden.fido.ClientData
import com.bitwarden.fido.Fido2CredentialAutofillView
import com.bitwarden.fido.Origin
import com.bitwarden.fido.UnverifiedAssetLink
import com.bitwarden.sdk.Fido2CredentialStore
import com.bitwarden.ui.platform.base.util.prefixHttpsIfNecessary
import com.bitwarden.ui.platform.base.util.prefixHttpsIfNecessaryOrNull
import com.bitwarden.ui.platform.base.util.toAndroidAppUriString
import com.bitwarden.vault.CipherListView
import com.bitwarden.vault.CipherView
import com.x8bit.bitwarden.data.autofill.util.isActiveWithCopyablePassword
import com.x8bit.bitwarden.data.autofill.util.isActiveWithFido2Credentials
import com.x8bit.bitwarden.data.autofill.util.login
import com.x8bit.bitwarden.data.credentials.builder.CredentialEntryBuilder
import com.x8bit.bitwarden.data.credentials.model.Fido2CredentialAssertionResult
import com.x8bit.bitwarden.data.credentials.model.Fido2RegisterCredentialResult
import com.x8bit.bitwarden.data.credentials.model.GetCredentialsRequest
import com.x8bit.bitwarden.data.credentials.model.PasskeyAssertionOptions
import com.x8bit.bitwarden.data.credentials.model.PasskeyAttestationOptions
import com.x8bit.bitwarden.data.credentials.model.UserVerificationRequirement
import com.x8bit.bitwarden.data.credentials.sanitizer.PasskeyAttestationOptionsSanitizer
import com.x8bit.bitwarden.data.platform.manager.ciphermatching.CipherMatchingManager
import com.x8bit.bitwarden.data.platform.util.getAppOrigin
import com.x8bit.bitwarden.data.platform.util.getAppSigningSignatureFingerprint
import com.x8bit.bitwarden.data.platform.util.getSignatureFingerprintAsHexString
import com.x8bit.bitwarden.data.vault.datasource.sdk.VaultSdkSource
import com.x8bit.bitwarden.data.vault.datasource.sdk.model.AuthenticateFido2CredentialRequest
import com.x8bit.bitwarden.data.vault.datasource.sdk.model.RegisterFido2CredentialRequest
import com.x8bit.bitwarden.data.vault.datasource.sdk.util.toAndroidAttestationResponse
import com.x8bit.bitwarden.data.vault.datasource.sdk.util.toAndroidFido2PublicKeyCredential
import com.x8bit.bitwarden.data.vault.repository.VaultRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.util.Base64
import java.nio.ByteBuffer
import java.util.UUID

private const val DAL_ROUTE = ".well-known/assetlinks.json"
private const val B64_PREFIX = "b64."

/**
 * Primary implementation of [BitwardenCredentialManager].
 */
@Suppress("TooManyFunctions", "LongParameterList")
class BitwardenCredentialManagerImpl(
    private val vaultSdkSource: VaultSdkSource,
    private val fido2CredentialStore: Fido2CredentialStore,
    private val credentialEntryBuilder: CredentialEntryBuilder,
    private val json: Json,
    private val vaultRepository: VaultRepository,
    private val cipherMatchingManager: CipherMatchingManager,
    private val passkeyAttestationOptionsSanitizer: PasskeyAttestationOptionsSanitizer,
    private val dispatcherManager: DispatcherManager,
) : BitwardenCredentialManager,
    Fido2CredentialStore by fido2CredentialStore {

    override var isUserVerified: Boolean = false

    override var authenticationAttempts: Int = 0

    override suspend fun registerFido2Credential(
        userId: String,
        callingAppInfo: CallingAppInfo,
        createPublicKeyCredentialRequest: CreatePublicKeyCredentialRequest,
        selectedCipherView: CipherView,
    ): Fido2RegisterCredentialResult {
        return if (callingAppInfo.isOriginPopulated()) {
            registerFido2CredentialForPrivilegedApp(
                userId = userId,
                callingAppInfo = callingAppInfo,
                createPublicKeyCredentialRequest = createPublicKeyCredentialRequest,
                selectedCipherView = selectedCipherView,
            )
        } else {
            registerFido2CredentialForUnprivilegedApp(
                userId = userId,
                callingAppInfo = callingAppInfo,
                createPublicKeyCredentialRequest = createPublicKeyCredentialRequest,
                selectedCipherView = selectedCipherView,
            )
        }
    }

    override fun getPasskeyAttestationOptionsOrNull(
        requestJson: String,
    ): PasskeyAttestationOptions? = json.decodeFromStringOrNull(requestJson)

    @Suppress("LongMethod")
    override suspend fun authenticateFido2Credential(
        userId: String,
        callingAppInfo: CallingAppInfo,
        request: GetPublicKeyCredentialOption,
        selectedCipherView: CipherView,
        origin: String?,
    ): Fido2CredentialAssertionResult {
        val clientData = request.clientDataHash
            ?.let { ClientData.DefaultWithCustomHash(hash = it) }
            ?: ClientData.DefaultWithExtraData(androidPackageName = callingAppInfo.getAppOrigin())

        val sdkOrigin = if (!origin.isNullOrEmpty()) {
            Origin.Web(origin)
        } else {
            val hostUrl = getOriginUrlFromAssertionOptionsOrNull(request.requestJson)
                ?: return Fido2CredentialAssertionResult.Error.MissingHostUrl
            Origin.Android(
                UnverifiedAssetLink(
                    packageName = callingAppInfo.packageName,
                    sha256CertFingerprint = callingAppInfo
                        .getSignatureFingerprintAsHexString()
                        .orEmpty(),
                    host = hostUrl,
                    assetLinkUrl = hostUrl.toDigitalAssetLinkUrl(),
                ),
            )
        }
        return vaultSdkSource
            .authenticateFido2Credential(
                request = AuthenticateFido2CredentialRequest(
                    userId = userId,
                    origin = sdkOrigin,
                    requestJson = """{"publicKey": ${request.requestJson}}""",
                    clientData = clientData,
                    selectedCipherView = selectedCipherView,
                    isUserVerificationSupported = true,
                ),
                fido2CredentialStore = this,
            )
            .map { it.toAndroidFido2PublicKeyCredential() }
            .mapCatching { json.encodeToString(it) }
            .fold(
                onSuccess = { Fido2CredentialAssertionResult.Success(it) },
                onFailure = {
                    Timber.e(it, "Failed to authenticate FIDO2 credential.")
                    Fido2CredentialAssertionResult.Error.InternalError
                },
            )
    }

    override fun hasAuthenticationAttemptsRemaining(): Boolean =
        authenticationAttempts < MAX_AUTHENTICATION_ATTEMPTS

    override fun getUserVerificationRequirement(
        request: ProviderGetCredentialRequest,
        fallbackRequirement: UserVerificationRequirement,
    ): UserVerificationRequirement = request
        .credentialOptions
        .filterIsInstance<GetPublicKeyCredentialOption>()
        .firstOrNull()
        ?.let { option ->
            getPasskeyAssertionOptionsOrNull(option.requestJson)
                ?.userVerification
        }
        ?: fallbackRequirement

    override fun getUserVerificationRequirement(
        request: CreatePublicKeyCredentialRequest,
        fallbackRequirement: UserVerificationRequirement,
    ): UserVerificationRequirement = getPasskeyAttestationOptionsOrNull(request.requestJson)
        ?.authenticatorSelection
        ?.userVerification
        ?: fallbackRequirement

    override suspend fun getCredentialEntries(
        getCredentialsRequest: GetCredentialsRequest,
    ): Result<List<CredentialEntry>> {
        // 快速路径：取状态流当前值，不等待；若解密列表尚未就绪则返回空列表。
        val cipherListViews = vaultRepository
            .decryptCipherListResultStateFlow
            .value
            .data
            ?.successes
            .orEmpty()
            .filter { it.isActiveWithFido2Credentials || it.isActiveWithCopyablePassword }
        if (cipherListViews.isEmpty()) return emptyList<CredentialEntry>().asSuccess()

        return withContext(dispatcherManager.io) {
            val passwordCredentialResult = getCredentialsRequest
                .callingAppInfo
                ?.packageName
                ?.let { packageName ->
                    getCredentialsRequest
                        .beginGetPasswordOptions
                        .toPasswordCredentialEntries(
                            userId = getCredentialsRequest.userId,
                            cipherListViews = cipherMatchingManager.filterCiphersForMatches(
                                cipherListViews = cipherListViews,
                                matchUri = packageName.toAndroidAppUriString(),
                            ),
                        )
                }
                .orEmpty()

            val passkeyCredentialResult = getCredentialsRequest
                .beginGetPublicKeyCredentialOptions
                .toPublicKeyCredentialEntries(
                    userId = getCredentialsRequest.userId,
                )
                .onFailure { Timber.e(it, "Failed to get FIDO 2 credential entries.") }

            if (passkeyCredentialResult.isFailure && passwordCredentialResult.isNotEmpty()) {
                Result.success(passwordCredentialResult)
            } else {
                passkeyCredentialResult.map { it + passwordCredentialResult }
            }
        }
    }

    private fun getPasskeyAssertionOptionsOrNull(
        requestJson: String,
    ): PasskeyAssertionOptions? = json.decodeFromStringOrNull(requestJson)

    private suspend fun List<BeginGetPublicKeyCredentialOption>.toPublicKeyCredentialEntries(
        userId: String,
    ): Result<List<CredentialEntry>> {
        if (this.isEmpty()) return emptyList<CredentialEntry>().asSuccess()
        val assertionOptions = this
            .mapNotNull { getPasskeyAssertionOptionsOrNull(it.requestJson) }
            .ifEmpty {
                return GetCredentialUnknownException(
                    "Passkey assertion options required.",
                )
                    .asFailure()
            }

        val relyingPartyIds = assertionOptions
            .mapNotNull { it.relyingPartyId }
            .toSet()
            .ifEmpty {
                return GetCredentialUnknownException("Relying party id required.").asFailure()
            }

        val allowedCredentials = assertionOptions
            .flatMap { option ->
                option
                    .allowCredentials
                    ?.map { it.id }
                    .orEmpty()
            }

        // 快速路径：直接用已解密的 CipherListView 元数据构造条目，跳过 Rust SDK 发现与
        // 逐条 getCipher 解密；按 rpId 与 allowCredentials 精确过滤，保证语义一致。
        val fastCipherListViews = vaultRepository
            .decryptCipherListResultStateFlow
            .value
            .data
            ?.successes
            .orEmpty()
        val discoveredCredentials = if (fastCipherListViews.isNotEmpty()) {
            fastCipherListViews
                .toDiscoveredFido2AutofillViews(relyingPartyIds)
                .filterAllowedCredentialsIfNecessary(allowedCredentials)
        } else {
            coroutineScope {
                relyingPartyIds
                    .map { relyingPartyId ->
                        async {
                            vaultSdkSource
                                .silentlyDiscoverCredentials(
                                    userId = userId,
                                    fido2CredentialStore = fido2CredentialStore,
                                    relyingPartyId = relyingPartyId,
                                    userHandle = null,
                                ).fold(
                                    onSuccess = { it },
                                    onFailure = {
                                        Timber.e(it, "Failed to discover credentials.")
                                        emptyList()
                                    },
                                )
                        }
                    }
                    .awaitAll()
                    .flatten()
            }
                .filterAllowedCredentialsIfNecessary(allowedCredentials)
        }

        return credentialEntryBuilder
            .buildPublicKeyCredentialEntries(
                userId = userId,
                fido2CredentialAutofillViews = discoveredCredentials,
                beginGetPublicKeyCredentialOptions = this,
                isUserVerified = isUserVerified,
            )
            .asSuccess()
    }

    /**
     * 快速路径：直接从已解密的 CipherListView 列表构造通行密钥条目所需数据，
     * 完全跳过 Rust SDK 的 silentlyDiscoverCredentials 与逐条 CipherView 解密。
     * 支持 allowCredentials 过滤：与 Rust SDK 的 findCredentials 一致，按 rpId 与 credentialId 匹配。
     */
    private fun List<CipherListView>.toDiscoveredFido2AutofillViews(
        relyingPartyIds: Set<String>,
    ): List<Fido2CredentialAutofillView> = this
        .filter { it.isActiveWithFido2Credentials }
        .flatMap { cipherListView ->
            val cipherId = cipherListView.id.orEmpty()
            cipherListView.login
                ?.fido2Credentials
                .orEmpty()
                .filter { it.rpId in relyingPartyIds }
                .mapNotNull { cred ->
                    val credId = cred.credentialId.toGuidBytesOrNull() ?: return@mapNotNull null
                    Fido2CredentialAutofillView(
                        credentialId = credId,
                        cipherId = cipherId,
                        rpId = cred.rpId,
                        userNameForUi = cred.userName.orEmpty(),
                        userHandle = cred.userHandle?.toGuidBytesOrNull() ?: byteArrayOf(),
                        hasCounter = cred.counter.toIntOrNull().orZero() > 0,
                    )
                }
        }

    private fun Int?.orZero(): Int = this ?: 0

    /**
     * Mirrors the Rust SDK string_to_guid_bytes: b64. prefixed values are URL-safe Base64,
     * all others are UUIDs encoded as 16 big-endian bytes.
     */
    private fun String.toGuidBytesOrNull(): ByteArray? = if (startsWith(B64_PREFIX)) {
        runCatching { java.util.Base64.getUrlDecoder().decode(removePrefix(B64_PREFIX)) }.getOrNull()
    } else {
        runCatching {
            UUID.fromString(this).let { uuid ->
                ByteBuffer
                    .allocate(16)
                    .putLong(uuid.mostSignificantBits)
                    .putLong(uuid.leastSignificantBits)
                    .array()
            }
        }.getOrNull()
    }
    private fun List<Fido2CredentialAutofillView>.filterAllowedCredentialsIfNecessary(
        allowedCredentialIds: List<String>,
    ): List<Fido2CredentialAutofillView> {
        if (allowedCredentialIds.isEmpty()) return this
        val allowedIdBytes = allowedCredentialIds.mapNotNull { it.toBase64UrlBytesOrNull() }
        return filter { view ->
            allowedIdBytes.any { it.contentEquals(view.credentialId) }
        }
    }

    /**
     * Decodes a WebAuthn allowCredentials id (standard or URL-safe Base64, padded or not)
     * into raw bytes for exact comparison with the locally stored credential id.
     */
    private fun String.toBase64UrlBytesOrNull(): ByteArray? = runCatching {
        val decoder = if (contains('-') || contains('_')) Base64.getUrlDecoder() else Base64.getDecoder()
        decoder.decode(this)
    }.getOrNull()

    private suspend fun registerFido2CredentialForUnprivilegedApp(
        userId: String,
        callingAppInfo: CallingAppInfo,
        createPublicKeyCredentialRequest: CreatePublicKeyCredentialRequest,
        selectedCipherView: CipherView,
    ): Fido2RegisterCredentialResult {
        val clientData = ClientData.DefaultWithExtraData(callingAppInfo.packageName)

        val host = getOriginUrlFromAttestationOptionsOrNull(
            requestJson = createPublicKeyCredentialRequest.requestJson,
        )
            ?: return Fido2RegisterCredentialResult.Error.MissingHostUrl

        val signatureFingerprint = callingAppInfo
            .getSignatureFingerprintAsHexString()
            .orEmpty()

        val sdkOrigin = Origin.Android(
            UnverifiedAssetLink(
                packageName = callingAppInfo.packageName,
                sha256CertFingerprint = signatureFingerprint,
                host = host,
                assetLinkUrl = host.toDigitalAssetLinkUrl(),
            ),
        )

        return registerFido2CredentialInternal(
            userId = userId,
            sdkOrigin = sdkOrigin,
            createPublicKeyCredentialRequest = createPublicKeyCredentialRequest,
            selectedCipherView = selectedCipherView,
            clientData = clientData,
            callingPackageName = callingAppInfo.packageName,
        )
    }

    private suspend fun registerFido2CredentialForPrivilegedApp(
        userId: String,
        callingAppInfo: CallingAppInfo,
        createPublicKeyCredentialRequest: CreatePublicKeyCredentialRequest,
        selectedCipherView: CipherView,
    ): Fido2RegisterCredentialResult {
        val clientData = callingAppInfo
            .getAppSigningSignatureFingerprint()
            ?.let { ClientData.DefaultWithCustomHash(hash = it) }
            ?: return Fido2RegisterCredentialResult.Error.InvalidAppSignature

        val requestedOrigin = this
            .getPasskeyAttestationOptionsOrNull(createPublicKeyCredentialRequest.requestJson)
            ?.relyingParty
            ?.id
            ?.prefixHttpsIfNecessary()

        // PM-35130: We use the requested relying party for the basis of the origin for privileged
        // apps to ensure that related-origin requests are processed successfully. In the future,
        // the SDK should handle this for us and we will be able to send in the real origin.
        val sdkOrigin = (requestedOrigin ?: createPublicKeyCredentialRequest.origin)
            ?.let { Origin.Web(it) }
            ?: return Fido2RegisterCredentialResult.Error.MissingHostUrl

        return registerFido2CredentialInternal(
            userId = userId,
            sdkOrigin = sdkOrigin,
            createPublicKeyCredentialRequest = createPublicKeyCredentialRequest,
            selectedCipherView = selectedCipherView,
            clientData = clientData,
            callingPackageName = callingAppInfo.packageName,
        )
    }

    private suspend fun registerFido2CredentialInternal(
        userId: String,
        sdkOrigin: Origin,
        createPublicKeyCredentialRequest: CreatePublicKeyCredentialRequest,
        selectedCipherView: CipherView,
        clientData: ClientData,
        callingPackageName: String,
    ): Fido2RegisterCredentialResult {
        val requestJson =
            getPasskeyAttestationOptionsOrNull(createPublicKeyCredentialRequest.requestJson)
                ?.let { passkeyAttestationOptionsSanitizer.sanitize(options = it) }
                ?.runCatching { json.encodeToString(this) }
                ?.fold(
                    onSuccess = { it },
                    onFailure = {
                        Timber.e(it, "Failed to sanitize passkey attestation options.")
                        null
                    },
                )
                ?: return Fido2RegisterCredentialResult.Error.InternalError

        return vaultSdkSource
            .registerFido2Credential(
                request = RegisterFido2CredentialRequest(
                    userId = userId,
                    origin = sdkOrigin,
                    requestJson = """{"publicKey": $requestJson}""",
                    clientData = clientData,
                    selectedCipherView = selectedCipherView,
                    // User verification is handled prior to engaging the SDK. We always respond
                    // `true` so that the SDK does not fail if the relying party requests UV.
                    isUserVerificationSupported = true,
                ),
                fido2CredentialStore = this,
            )
            .map {
                it.toAndroidAttestationResponse(callingPackageName = callingPackageName)
            }
            .mapCatching { json.encodeToString(it) }
            .fold(
                onSuccess = { Fido2RegisterCredentialResult.Success(it) },
                onFailure = {
                    Timber.e(it, "Failed to register FIDO2 credential.")
                    Fido2RegisterCredentialResult.Error.InternalError
                },
            )
    }

    private fun List<BeginGetPasswordOption>.toPasswordCredentialEntries(
        userId: String,
        cipherListViews: List<CipherListView>,
    ): List<CredentialEntry> {
        if (this.isEmpty()) return emptyList()

        return credentialEntryBuilder
            .buildPasswordCredentialEntries(
                userId = userId,
                cipherListViews = cipherListViews,
                beginGetPasswordCredentialOptions = this,
                isUserVerified = isUserVerified,
            )
    }

    private fun getOriginUrlFromAssertionOptionsOrNull(requestJson: String) =
        getPasskeyAssertionOptionsOrNull(requestJson)
            ?.relyingPartyId
            ?.prefixHttpsIfNecessaryOrNull()

    private fun getOriginUrlFromAttestationOptionsOrNull(requestJson: String) =
        getPasskeyAttestationOptionsOrNull(requestJson)
            ?.relyingParty
            ?.id
            ?.prefixHttpsIfNecessaryOrNull()

    private fun String.toDigitalAssetLinkUrl(): String =
        when {
            this.endsWith(DAL_ROUTE) -> this
            this.endsWith("/") -> "$this$DAL_ROUTE"
            else -> "$this/$DAL_ROUTE"
        }
}

private const val MAX_AUTHENTICATION_ATTEMPTS = 5
