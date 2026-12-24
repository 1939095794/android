package com.x8bit.bitwarden

import android.app.Activity
import android.app.ComponentCaller
import android.os.Build
import android.content.Intent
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
import com.x8bit.bitwarden.data.credentials.util.getCreateCredentialRequestOrNull
import dagger.hilt.android.AndroidEntryPoint

/**
 * Transparent trampoline activity for handling credential provider operations.
 *
 * This activity is declared as `exported="false"` in the manifest to ensure only
 * our own PendingIntents can launch it. This protects against external apps attempting
 * to extract vault credentials by sending malicious intents via CredentialManager.
 *
 * All credential flows (FIDO2 passkeys, password credentials) are routed through this
 * activity when triggered by the Android CredentialManager framework via our
 * [BitwardenCredentialProviderService].
 *
 * ## Architecture
 *
 * This activity does not host any UI itself. It acts as a trampoline that:
 * 1. Receives the credential intent from the CredentialManager framework
 * 2. Sets the pending credential request via [CredentialProviderViewModel], which stores
 *    it in `CredentialProviderRequestManager` for secure relay to `MainViewModel`
 * 3. Launches [MainActivity] to handle the actual credential UI
 * 4. Forwards the result back to the CredentialManager framework
 *
 * This preserves the single-Activity architecture where all UI is hosted by MainActivity,
 * while still allowing the CredentialManager framework to receive results properly.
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
        // Forward result (CreatePasswordResponse / cancellation) back to Credential Manager.
        setResult(result.resultCode, result.data)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        intent = intent.validate()
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null) {
            // 密码保存（CredentialManager CreatePassword）走独立解锁小窗，绝不启动 MainActivity。
            if (!handlePasswordSaveIfNeeded(intent)) {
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
        if (!handlePasswordSaveIfNeeded(newIntent)) {
            viewModel.processIntentSync(newIntent)
            launchMainActivityForResult()
        }
    }

    override fun onNewIntent(intent: Intent, caller: ComponentCaller) {
        val newIntent = intent.validate()
        super.onNewIntent(newIntent, caller)
        if (!handlePasswordSaveIfNeeded(newIntent)) {
            viewModel.processIntentSync(newIntent)
            launchMainActivityForResult()
        }
    }

    /**
     * Handles CredentialManager password creation (saving a password to the vault) with the
     * standalone unlock dialog floating over the caller app. Returns true when the intent was a
     * password-creation request and was consumed here (do NOT launch MainActivity).
     */
    private fun handlePasswordSaveIfNeeded(intent: Intent): Boolean {
        val createRequest = intent.getCreateCredentialRequestOrNull() ?: return false
        if (createRequest.createPasswordCredentialRequest == null) return false
        // CredentialManager 的密码保存入口只做静默应答：真正的保存与解锁小窗由
        // AutofillService 的 onSaveRequest 路径（AutofillSaveUnlockActivity）统一负责，
        // 避免同时弹出两个界面或把 MainActivity 带到前台。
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
}
