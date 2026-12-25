package com.x8bit.bitwarden.data.credentials.builder

import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import androidx.core.graphics.drawable.IconCompat
import androidx.credentials.provider.BeginGetPasswordOption
import androidx.credentials.provider.BeginGetPublicKeyCredentialOption
import androidx.credentials.provider.PasswordCredentialEntry
import androidx.credentials.provider.PublicKeyCredentialEntry
import com.bitwarden.fido.Fido2CredentialAutofillView
import com.bitwarden.core.util.isBuildVersionAtLeast
import com.bitwarden.core.util.isHyperOS
import com.bitwarden.ui.platform.resource.BitwardenDrawable
import com.bitwarden.ui.platform.resource.BitwardenString
import com.bitwarden.vault.CipherListView
import com.x8bit.bitwarden.data.auth.repository.AuthRepository
import com.x8bit.bitwarden.data.autofill.util.login
import com.x8bit.bitwarden.data.credentials.manager.CredentialManagerPendingIntentManager
import com.x8bit.bitwarden.data.credentials.util.setBiometricPromptDataIfSupported

/**
 * Primary implementation of [CredentialEntryBuilder].
 */
class CredentialEntryBuilderImpl(
    private val context: Context,
    private val pendingIntentManager: CredentialManagerPendingIntentManager,
    private val authRepository: AuthRepository,
) : CredentialEntryBuilder {

    // 同一次凭据弹窗会为多个条目重复构造 Icon 与判断 ROM 支持情况；缓存只读结果，
    // 但 Cipher 是 Android 一次性 CryptoObject，仍按条目各自新建，绝不复用实例。
    private val passkeyIcon: Icon by lazy { getCredentialEntryIcon(isPasskey = true) }
    private val passwordIcon: Icon by lazy { getCredentialEntryIcon() }
    private val biometricPromptDataSupported: Boolean by lazy {
        isBuildVersionAtLeast(Build.VERSION_CODES.VANILLA_ICE_CREAM) && !isHyperOS()
    }

    override fun buildPublicKeyCredentialEntries(
        userId: String,
        fido2CredentialAutofillViews: List<Fido2CredentialAutofillView>,
        beginGetPublicKeyCredentialOptions: List<BeginGetPublicKeyCredentialOption>,
        isUserVerified: Boolean,
    ): List<PublicKeyCredentialEntry> = beginGetPublicKeyCredentialOptions
        .flatMap { option ->
            fido2CredentialAutofillViews
                .toPublicKeyCredentialEntryList(
                    userId = userId,
                    option = option,
                    isUserVerified = isUserVerified,
                )
        }

    override fun buildLockedPublicKeyEntries(
        userId: String,
        accountName: CharSequence,
        beginGetPublicKeyCredentialOptions: List<BeginGetPublicKeyCredentialOption>,
    ): List<PublicKeyCredentialEntry> {
        val option = beginGetPublicKeyCredentialOptions.firstOrNull() ?: return emptyList()
        val username = accountName
            .toString()
            .takeIf { it.isNotBlank() }
            ?: DEFAULT_LOCKED_ACCOUNT_NAME
        return listOf(
            PublicKeyCredentialEntry
                .Builder(
                    context = context,
                    username = username,
                    pendingIntent = pendingIntentManager.createFido2UnlockPendingIntent(
                        userId = userId,
                    ),
                    beginGetPublicKeyCredentialOption = option,
                )
                .setDisplayName(LOCKED_ENTRY_DISPLAY_NAME)
                .setIcon(passkeyIcon)
                // Never let the system auto-submit a locked entry: the user must unlock first.
                .setAutoSelectAllowed(false)
                // No BiometricPromptData here: HyperOS is incompatible with it, and the
                // standalone dialog triggers its own biometric prompt after launch.
                .build(),
        )
    }

    override fun buildPasswordCredentialEntries(
        userId: String,
        cipherListViews: List<CipherListView>,
        beginGetPasswordCredentialOptions: List<BeginGetPasswordOption>,
        isUserVerified: Boolean,
    ): List<PasswordCredentialEntry> = beginGetPasswordCredentialOptions
        .flatMap { option ->
            cipherListViews
                .toPasswordCredentialEntryList(
                    userId = userId,
                    option = option,
                    isUserVerified = isUserVerified,
                )
        }

    private fun List<Fido2CredentialAutofillView>.toPublicKeyCredentialEntryList(
        userId: String,
        option: BeginGetPublicKeyCredentialOption,
        isUserVerified: Boolean,
    ): List<PublicKeyCredentialEntry> = this
        .map { fido2AutofillView ->
            PublicKeyCredentialEntry
                .Builder(
                    context = context,
                    username = fido2AutofillView.userNameForUi
                        ?: context.getString(BitwardenString.no_username),
                    pendingIntent = pendingIntentManager.createFido2GetCredentialPendingIntent(
                        userId = userId,
                        credentialId = fido2AutofillView.credentialId.toString(),
                        cipherId = fido2AutofillView.cipherId,
                        isUserVerified = isUserVerified,
                    ),
                    beginGetPublicKeyCredentialOption = option,
                )
                .setIcon(
                    passkeyIcon,
                )
                .also { builder ->
                    if (!isUserVerified && biometricPromptDataSupported) {
                        builder.setBiometricPromptDataIfSupported(
                            cipher = authRepository.getOrCreateCipher(userId),
                        )
                    }
                }
                .build()
        }

    private fun List<CipherListView>.toPasswordCredentialEntryList(
        userId: String,
        option: BeginGetPasswordOption,
        isUserVerified: Boolean,
    ): List<PasswordCredentialEntry> = this
        .map { cipherView ->
            PasswordCredentialEntry
                .Builder(
                    context = context,
                    username = cipherView.login?.username
                        ?: context.getString(BitwardenString.no_username),
                    pendingIntent = pendingIntentManager.createPasswordGetCredentialPendingIntent(
                        userId = userId,
                        cipherId = cipherView.id,
                        isUserVerified = isUserVerified,
                    ),
                    beginGetPasswordOption = option,
                )
                .setDisplayName(cipherView.name)
                .setAutoSelectAllowed(this.size == 1)
                .setIcon(passwordIcon)
                .apply {
                    if (!isUserVerified && biometricPromptDataSupported) {
                        setBiometricPromptDataIfSupported(
                            cipher = authRepository.getOrCreateCipher(userId),
                        )
                    }
                }
                .build()
        }

    // TODO: [PM-20176] Enable web icons in credential entries
    // Leave web icons disabled until CredentialManager TransactionTooLargeExceptions
    // are addressed. See https://issuetracker.google.com/issues/355141766 for details.
    private fun getCredentialEntryIcon(
        isPasskey: Boolean = false,
    ): Icon = IconCompat
        .createWithResource(
            context,
            when {
                isPasskey -> BitwardenDrawable.ic_bw_passkey
                else -> BitwardenDrawable.ic_globe
            },
        )
        .toIcon(context)

    private companion object {
        const val LOCKED_ENTRY_DISPLAY_NAME: String = "解锁 Bitwarden"
        const val DEFAULT_LOCKED_ACCOUNT_NAME: String = "Bitwarden"
    }
}