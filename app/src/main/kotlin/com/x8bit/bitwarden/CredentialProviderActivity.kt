package com.x8bit.bitwarden

import android.app.Activity
import android.app.ComponentCaller
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.provider.PendingIntentHandler
import com.bitwarden.annotation.OmitFromCoverage
import com.bitwarden.ui.platform.base.util.toAndroidAppUriString
import com.bitwarden.ui.platform.util.validate
import com.x8bit.bitwarden.data.credentials.BitwardenCredentialProviderService
import com.x8bit.bitwarden.data.credentials.manager.EXTRA_KEY_USER_ID
import com.x8bit.bitwarden.data.credentials.manager.UNLOCK_ACCOUNT_ACTION
import com.x8bit.bitwarden.EXTRA_PASSKEY_UNLOCK_ASSERTION_MODE
import com.x8bit.bitwarden.data.credentials.util.getCreateCredentialRequestOrNull
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import androidx.credentials.exceptions.GetCredentialCancellationException

/**
 * Transparent trampoline activity for handling credential provider operations.
 *
 * This activity is declared as `exported="false"` in the manifest to ensure only
 * our own PendingIntents can launch it. This protects against external apps attempting
 * to extract vault credentials by sending malicious intents via CredentialManager.
 *
 * Credential flows (FIDO2 passkeys, password credentials) are routed through this
 * activity when triggered by the Android CredentialManager framework via our
 * [BitwardenCredentialProviderService].
 *
 * 密码保存（CreatePassword）与自动填充解锁（UNLOCK_ACCOUNT）走独立的解锁小窗
 * （[AutofillSaveUnlockActivity]），不启动 [MainActivity]；其余流程仍由 MainActivity 处理。
 */
@OmitFromCoverage
@AndroidEntryPoint
class CredentialProviderActivity : ComponentActivity() {

    private val viewModel: CredentialProviderViewModel by viewModels()

    /**
     * Launcher for MainActivity that forwards the result back to Credential Manager.
     */
    private val mainActivityLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        // Forward result back to Credential Manager framework
        setResult(result.resultCode, result.data)
        finish()
    }

    /**
     * Launcher for the standalone unlock dialog used by CredentialManager password save.
     */
    private val saveUnlockLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        Timber.d("saveUnlock result: code=${result.resultCode}, hasData=${result.data != null}")
        // Forward result (CreatePasswordResponse / cancellation) back to Credential Manager.
        setResult(result.resultCode, result.data)
        finish()
    }

    /**
     * Launcher for the unlock-only standalone dialog used by the autofill unlock suggestion.
     */
    private val unlockOnlyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        Timber.d("unlockOnly result: code=${result.resultCode}, hasData=${result.data != null}")
        setResult(result.resultCode, result.data)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        intent = intent.validate()
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null) {
            if (!handleStandaloneIfNeeded(intent)) {
                // Process credential intent (sets pending request on CredentialProviderRequestManager)
                viewModel.processIntentSync(intent)
                launchMainActivityForResult()
            }
        }
        // On restoration (process death), result comes via mainActivityLauncher callback
    }

    private fun launchMainActivityForResult() {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            // Pending credential request is retrieved by MainViewModel from
            // CredentialProviderRequestManager, triggering appropriate navigation.
            // CredentialProviderCompletionManager handles setResult/finish.
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        mainActivityLauncher.launch(mainIntent)
    }

    override fun onNewIntent(intent: Intent) {
        val newIntent = intent.validate()
        super.onNewIntent(newIntent)
        if (!handleStandaloneIfNeeded(newIntent)) {
            viewModel.processIntentSync(newIntent)
            launchMainActivityForResult()
        }
    }

    override fun onNewIntent(intent: Intent, caller: ComponentCaller) {
        val newIntent = intent.validate()
        super.onNewIntent(newIntent, caller)
        if (!handleStandaloneIfNeeded(newIntent)) {
            viewModel.processIntentSync(newIntent)
            launchMainActivityForResult()
        }
    }

    private fun handleStandaloneIfNeeded(intent: Intent): Boolean =
        handlePasswordSaveIfNeeded(intent) ||
            handleCreatePasskeyIfNeeded(intent) ||
            handleGetPasskeyIfNeeded(intent) ||
            handleUnlockAccountIfNeeded(intent)

    /**
     * Passkey creation: use the compact unlock dialog instead of launching MainActivity.
     */
    private fun handleCreatePasskeyIfNeeded(intent: Intent): Boolean {
        if (intent.action != CREATE_PASSKEY_ACTION) return false
        val createRequest = intent.getCreateCredentialRequestOrNull()
        createRequest?.userId?.let { viewModel.switchAccountIfNeeded(it) }
        val passkeyIntent = Intent(this, AutofillSaveUnlockActivity::class.java).apply {
            putExtras(intent)
            putExtra(EXTRA_CREDENTIAL_MANAGER_MODE, true)
            putExtra(EXTRA_PASSKEY_CREATION_MODE, true)
        }
        saveUnlockLauncher.launch(passkeyIntent)
        return true
    }

    /**
     * Passkey get/assertion: use the compact unlock dialog instead of launching MainActivity.
     */
    private fun handleGetPasskeyIfNeeded(intent: Intent): Boolean {
        if (intent.action != GET_PASSKEY_ACTION) return false
        intent.getStringExtra(EXTRA_KEY_USER_ID)?.let { viewModel.switchAccountIfNeeded(it) }
        val passkeyIntent = Intent(this, AutofillSaveUnlockActivity::class.java).apply {
            putExtras(intent)
            putExtra(EXTRA_CREDENTIAL_MANAGER_MODE, true)
            putExtra(EXTRA_UNLOCK_ONLY_MODE, true)
            putExtra(EXTRA_PASSKEY_ASSERTION_MODE, true)
        }
        unlockOnlyLauncher.launch(passkeyIntent)
        return true
    }

    /**
     * Handles CredentialManager password creation (saving a password to the vault) with the
     * standalone unlock dialog floating over the caller app. Returns true when the intent was a
     * password-creation request and was consumed here (do NOT launch MainActivity).
     */
    private fun handlePasswordSaveIfNeeded(intent: Intent): Boolean {
        val isCreatePasswordAction = intent.action == CREATE_PASSWORD_ACTION
        val createRequest = intent.getCreateCredentialRequestOrNull()
        val passwordRequest = createRequest?.createPasswordCredentialRequest
        if (createRequest == null || passwordRequest == null) {
            if (!isCreatePasswordAction) return false
            // 密码保存请求解析异常：静默取消，绝不落到 MainActivity。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val resultIntent = Intent()
                PendingIntentHandler.setCreateCredentialException(
                    intent = resultIntent,
                    exception = CreateCredentialCancellationException(),
                )
                setResult(Activity.RESULT_OK, resultIntent)
            }
            finish()
            return true
        }
        // 切换系统保存提示里选中的账号（与 CredentialProviderViewModel 原逻辑一致）
        viewModel.switchAccountIfNeeded(createRequest.userId)
        val uri = createRequest.providerRequest.callingRequest.origin?.toString()
            ?.takeIf { it.isNotBlank() }
            ?: createRequest.callingAppInfo.packageName.toAndroidAppUriString()
        val saveIntent = Intent(this, AutofillSaveUnlockActivity::class.java).apply {
            // No NEW_TASK: the child must stay in this Activity's task so its result can be
            // delivered back through saveUnlockLauncher and forwarded to Credential Manager.
            putExtra(EXTRA_CREDENTIAL_MANAGER_MODE, true)
            putExtra(EXTRA_CREDENTIAL_USERNAME, passwordRequest.id)
            putExtra(EXTRA_CREDENTIAL_PASSWORD, passwordRequest.password)
            putExtra(EXTRA_CREDENTIAL_URI, uri)
        }
        saveUnlockLauncher.launch(saveIntent)
        return true
    }

    /**
     * Handles the "unlock" authentication action returned by
     * [com.x8bit.bitwarden.data.credentials.processor.CredentialProviderProcessorImpl] when the
     * vault is locked. Shows the standalone unlock dialog instead of opening MainActivity.
     */
    private fun handleUnlockAccountIfNeeded(intent: Intent): Boolean {
        if (intent.action != UNLOCK_ACCOUNT_ACTION) return false
        intent.getStringExtra(EXTRA_KEY_USER_ID)?.let { userId ->
            viewModel.switchAccountIfNeeded(userId)
        }
        Timber.d("Unlock account action for passkey: userId=${intent.getStringExtra(EXTRA_KEY_USER_ID)}")
        val unlockIntent = Intent(this, AutofillSaveUnlockActivity::class.java).apply {
            // No NEW_TASK: the child must stay in this Activity's task; otherwise the
            // ActivityResult callback returns immediately and our BeginGetCredentialResponse
            // never reaches Credential Manager.
            // 系统把原始 BeginGetCredentialRequest 等 extras 注入到 AuthenticationAction 的
            // PendingIntent 中；解锁小窗需要它来构建解锁后的 BeginGetCredentialResponse。
            putExtras(intent)
            putExtra(EXTRA_CREDENTIAL_MANAGER_MODE, true)
            putExtra(EXTRA_UNLOCK_ONLY_MODE, true)
            // 锁库态网页通行密钥：解锁后直接进入独立断言小窗，避免只回传条目列表
            // 导致网页 2FA 报「安全密钥验证未完成」。
            putExtra(EXTRA_PASSKEY_UNLOCK_ASSERTION_MODE, true)
        }
        unlockOnlyLauncher.launch(unlockIntent)
        return true
    }
}

private const val CREATE_PASSWORD_ACTION: String =
    "com.x8bit.bitwarden.credentials.ACTION_CREATE_PASSWORD"
private const val CREATE_PASSKEY_ACTION: String =
    "com.x8bit.bitwarden.credentials.ACTION_CREATE_PASSKEY"
private const val GET_PASSKEY_ACTION: String =
    "com.x8bit.bitwarden.credentials.ACTION_GET_PASSKEY"
