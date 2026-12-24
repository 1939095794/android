package com.x8bit.bitwarden.data.autofill.manager

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.bitwarden.annotation.OmitFromCoverage
import com.bitwarden.ui.platform.base.util.toHostOrPathOrNull
import com.bitwarden.vault.CardView
import com.bitwarden.vault.CipherListViewType
import com.bitwarden.vault.CipherRepromptType
import com.bitwarden.vault.CipherType
import com.bitwarden.vault.CipherView
import com.bitwarden.vault.LoginUriView
import com.bitwarden.vault.LoginView
import com.bitwarden.vault.PasswordHistoryView
import com.x8bit.bitwarden.data.autofill.model.AutofillSaveItem
import com.x8bit.bitwarden.data.autofill.util.login
import com.x8bit.bitwarden.data.platform.manager.ciphermatching.CipherMatchingManager
import com.x8bit.bitwarden.data.platform.util.isActive
import com.x8bit.bitwarden.data.vault.manager.model.GetCipherResult
import com.x8bit.bitwarden.data.vault.repository.VaultRepository
import com.x8bit.bitwarden.data.vault.repository.model.CreateCipherResult
import com.x8bit.bitwarden.data.vault.repository.model.UpdateCipherResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Saves credentials captured by the autofill service without opening the vault UI.
 * The work runs in an application-scoped coroutine so that it survives the calling
 * Activity or service being destroyed (for example after the unlock dialog closes).
 */
@Singleton
@OmitFromCoverage
class AutofillSaveManager @Inject constructor(
    private val vaultRepository: VaultRepository,
    private val cipherMatchingManager: CipherMatchingManager,
) {
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clock: Clock = Clock.systemDefaultZone()

    /**
     * Launch the save of [autofillSaveItem]. The save runs independently of the caller,
     * and [onComplete] is invoked on the main dispatcher when it finishes.
     */
    fun saveInBackground(
        context: Context,
        autofillSaveItem: AutofillSaveItem,
        onComplete: (Boolean) -> Unit = {},
    ) {
        val applicationContext = context.applicationContext
        scope.launch {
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
                showSaveErrorNotification(applicationContext)
            }
            onComplete(succeeded)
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
     * Notify the user that they must sign in to Bitwarden before a saved entry can be stored.
     * Used when there is no active account so the save flow never has to launch the app.
     */
    @SuppressLint("MissingPermission")
    fun showSignInRequiredNotification(context: Context) {
        val notificationManager = NotificationManagerCompat.from(context)
        val channelId = SIGN_IN_REQUIRED_CHANNEL_ID
        notificationManager.createNotificationChannel(
            NotificationChannelCompat
                .Builder(channelId, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("自动填充保存")
                .build(),
        )
        if (!notificationManager.areNotificationsEnabled()) return
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Bitwarden 自动填充")
            .setContentText("请先打开 Bitwarden 登录后重试保存此账号")
            .setAutoCancel(true)
            .build()
        notificationManager.notify(SIGN_IN_REQUIRED_NOTIFICATION_ID, notification)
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
private const val SIGN_IN_REQUIRED_CHANNEL_ID: String = "autofill_save_sign_in_required_channel"
private const val SIGN_IN_REQUIRED_NOTIFICATION_ID: Int = 2_6072_024