package com.x8bit.bitwarden.ui.platform.feature.settings.systemcredentials

import com.bitwarden.ui.platform.base.BaseViewModel
import com.bitwarden.ui.platform.resource.BitwardenString
import com.bitwarden.ui.util.asText
import com.x8bit.bitwarden.data.platform.manager.clipboard.BitwardenClipboardManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/**
 * The ADB command shown to the user to register Bitwarden as a system credential provider.
 *
 * Some OEM skins (notably Xiaomi HyperOS) maintain a separate secure setting
 * `credential_service_primary` which decides who participates in passkey *creation*. Bitwarden can
 * read passkeys without being listed there, but it is skipped during creation unless added. The
 * command appends Bitwarden idempotently so repeated runs never duplicate the entry.
 */
private const val ADB_COMMAND_ENABLE: String =
    "adb shell 'P=com.x8bit.bitwarden.dev/com.x8bit.bitwarden.Autofill.CredentialProviderService; " +
        "V=\$(settings get secure credential_service_primary); " +
        "case \":\$V:\" in *\":\$P:\"*) echo ALREADY_ENABLED;; " +
        "*) settings put secure credential_service_primary \"\$V:\$P\" && echo ADDED;; esac'"

/** Restores the original Xiaomi provider list, removing Bitwarden again. */
private const val ADB_COMMAND_RESET: String =
    "adb shell 'settings put secure credential_service_primary " +
        "\"com.google.android.gms/com.google.android.gms.auth.api.credentials.credman.service." +
        "PasswordAndPasskeyService:" +
        "com.miui.passwords/com.miui.passwords.credential.provider.XiaomiCredentialProviderService:" +
        "com.miui.contentcatcher/com.miui.credential.provider.XiaomiCredentialProviderService\"'"

/**
 * 黑域（Brevent）"执行指令"版本：黑域服务以 shell 身份运行指令（相当于 `sh <command>`），
 * 因此去掉 `adb shell '...'` 外壳，直接给出可在手机端粘贴执行的纯 shell 脚本。
 * 与电脑版逻辑完全一致（幂等追加），无需 USB 连接电脑。
 */
private const val HEIYU_COMMAND_ENABLE: String =
    "P=com.x8bit.bitwarden.dev/com.x8bit.bitwarden.Autofill.CredentialProviderService; " +
        "V=\$(settings get secure credential_service_primary); " +
        "case \":\$V:\" in *\":\$P:\"*) echo ALREADY_ENABLED;; " +
        "*) settings put secure credential_service_primary \"\$V:\$P\" && echo ADDED;; esac"

/** 黑域版：还原原始凭据提供方列表。 */
private const val HEIYU_COMMAND_RESET: String =
    "settings put secure credential_service_primary " +
        "\"com.google.android.gms/com.google.android.gms.auth.api.credentials.credman.service." +
        "PasswordAndPasskeyService:" +
        "com.miui.passwords/com.miui.passwords.credential.provider.XiaomiCredentialProviderService:" +
        "com.miui.contentcatcher/com.miui.credential.provider.XiaomiCredentialProviderService\""

/**
 * Models the ADB commands the user can copy from the system credentials screen.
 */
enum class SystemCredentialsCommand(
    val command: String,
) {
    ENABLE(command = ADB_COMMAND_ENABLE),
    RESET(command = ADB_COMMAND_RESET),
    ENABLE_HEIYU(command = HEIYU_COMMAND_ENABLE),
    RESET_HEIYU(command = HEIYU_COMMAND_RESET),
}

/**
 * View model for the system credentials help screen.
 */
@HiltViewModel
class SystemCredentialsViewModel @Inject constructor(
    private val clipboardManager: BitwardenClipboardManager,
) : BaseViewModel<Unit, SystemCredentialsEvent, SystemCredentialsAction>(
    initialState = Unit,
) {
    override fun handleAction(action: SystemCredentialsAction): Unit = when (action) {
        SystemCredentialsAction.BackClick -> sendEvent(SystemCredentialsEvent.NavigateBack)

        is SystemCredentialsAction.CopyClick -> {
            clipboardManager.setText(
                text = action.command.command,
                isSensitive = false,
                toastDescriptorOverride = BitwardenString.copy.asText(),
            )
        }
    }
}

/**
 * Models events for the system credentials help screen.
 */
sealed class SystemCredentialsEvent {
    /**
     * Navigates back from the screen.
     */
    data object NavigateBack : SystemCredentialsEvent()
}

/**
 * Models actions for the system credentials help screen.
 */
sealed class SystemCredentialsAction {
    /**
     * The user clicked the back button.
     */
    data object BackClick : SystemCredentialsAction()

    /**
     * The user clicked a command row to copy it.
     */
    data class CopyClick(
        val command: SystemCredentialsCommand,
    ) : SystemCredentialsAction()
}
