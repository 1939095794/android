package com.x8bit.bitwarden.ui.platform.feature.settings.systemcredentials

import com.bitwarden.ui.platform.base.BaseViewModel
import com.bitwarden.ui.platform.resource.BitwardenString
import com.bitwarden.ui.util.asText
import com.x8bit.bitwarden.data.platform.manager.clipboard.BitwardenClipboardManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/**
 * The shell script (body) that registers Bitwarden as a system credential provider on OEM skins
 * such as Xiaomi HyperOS.
 *
 * Two secure settings matter for passkey creation:
 *  - `credential_service` — the enabled-provider list. This is what actually decides which
 *    providers appear in the system passkey selector. Bitwarden MUST be here.
 *  - `credential_service_primary` — the preferred provider for creation. Set to Bitwarden alone.
 *
 * Older versions of this command only touched `credential_service_primary`, so Bitwarden was never
 * in the enabled list and never showed up in the passkey selector. This version writes BOTH,
 * appends Bitwarden to the enabled list idempotently, and backs up both original values to
 * dedicated keys so [ADB_COMMAND_RESET] / [HEIYU_COMMAND_RESET] can restore them exactly.
 *
 * `${E:+$E:}` avoids a leading colon / "null:" when the original value is empty or absent.
 */
private const val REGISTER_SCRIPT: String =
    "E=\$(settings get secure credential_service); " +
        "if [ \"\$E\" = null ]; then E=\"\"; fi; " +
        "R=\$(settings get secure credential_service_primary); " +
        "P=com.x8bit.bitwarden.dev/com.x8bit.bitwarden.Autofill.CredentialProviderService; " +
        "settings put secure bitwarden_cred_restore_service \"\$E\"; " +
        "settings put secure bitwarden_cred_restore_primary \"\$R\"; " +
        "case \":\$E:\" in *\":\$P:\"*) ;; " +
        "*) settings put secure credential_service \"\${E:+\$E:}\$P\";; esac; " +
        "settings put secure credential_service_primary \"\$P\"; " +
        "echo DONE"

/** Resets both settings from the backups taken by [REGISTER_SCRIPT]. */
private const val RESET_SCRIPT: String =
    "settings put secure credential_service " +
        "\"\$(settings get secure bitwarden_cred_restore_service)\"; " +
        "settings put secure credential_service_primary " +
        "\"\$(settings get secure bitwarden_cred_restore_primary)\"; " +
        "echo RESET"

/** ADB version: wrapped in `adb shell '...'` for running from a computer. */
private const val ADB_COMMAND_ENABLE: String = "adb shell '$REGISTER_SCRIPT'"
private const val ADB_COMMAND_RESET: String = "adb shell '$RESET_SCRIPT'"

/**
 * 黑域（Brevent）"执行指令"版本：黑域服务以 shell 身份运行指令（相当于 `sh <command>`），
 * 因此去掉 `adb shell '...'` 外壳，直接给出可在手机端粘贴执行的纯 shell 脚本。
 * 逻辑与电脑版完全一致：同时写 credential_service 与 credential_service_primary、自动备份原值。
 */
private const val HEIYU_COMMAND_ENABLE: String = REGISTER_SCRIPT
private const val HEIYU_COMMAND_RESET: String = RESET_SCRIPT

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
