package com.x8bit.bitwarden

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.credentials.CreatePasswordResponse
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.provider.PendingIntentHandler
import androidx.lifecycle.lifecycleScope
import com.bitwarden.annotation.OmitFromCoverage
import com.bitwarden.core.data.repository.model.DataState
import com.bitwarden.ui.platform.manager.biometrics.model.BiometricsConfig
import com.bitwarden.ui.platform.manager.biometrics.BiometricsManager
import com.bitwarden.ui.platform.resource.BitwardenString
import com.bitwarden.ui.platform.theme.BitwardenTheme
import com.x8bit.bitwarden.data.auth.repository.AuthRepository
import com.x8bit.bitwarden.data.autofill.manager.AutofillCompletionManager
import com.x8bit.bitwarden.data.autofill.manager.AutofillSaveManager
import com.x8bit.bitwarden.data.autofill.model.AutofillCipher
import com.x8bit.bitwarden.data.autofill.model.AutofillPartition
import com.x8bit.bitwarden.data.autofill.model.AutofillRequest
import com.x8bit.bitwarden.data.autofill.parser.AutofillParser
import com.x8bit.bitwarden.data.autofill.provider.AutofillCipherProvider
import com.x8bit.bitwarden.data.autofill.util.getAutofillAssistStructureOrNull
import com.x8bit.bitwarden.data.autofill.util.toAutofillAppInfo
import com.x8bit.bitwarden.data.vault.manager.model.GetCipherResult
import com.x8bit.bitwarden.data.autofill.util.getAutofillSaveItemOrNull
import com.x8bit.bitwarden.data.vault.manager.VaultLockManager
import com.x8bit.bitwarden.data.vault.repository.VaultRepository
import com.x8bit.bitwarden.data.vault.repository.model.VaultUnlockResult
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Standalone unlock dialog for saving an autofill entry while the vault is locked.
 *
 * Instead of launching the full app UI and asking the user to edit the item there,
 * this activity shows a small unlock prompt on top of the app that requested the save.
 * After a successful unlock the entry is saved directly in the background and the
 * vault is locked again.
 */
@OmitFromCoverage
@AndroidEntryPoint
class AutofillSaveUnlockActivity : AppCompatActivity() {
    @Inject
    lateinit var vaultRepository: VaultRepository

    @Inject
    lateinit var authRepository: AuthRepository

    @Inject
    lateinit var autofillSaveManager: AutofillSaveManager

    @Inject
    lateinit var vaultLockManager: VaultLockManager

    @Inject
    lateinit var autofillParser: AutofillParser

    @Inject
    lateinit var autofillCipherProvider: AutofillCipherProvider

    @Inject
    lateinit var autofillCompletionManager: AutofillCompletionManager

    private var saveItem: com.x8bit.bitwarden.data.autofill.model.AutofillSaveItem? = null
    private var canUseBiometrics: Boolean = false

    private val passwordState = mutableStateOf("")
    private val errorState = mutableStateOf<String?>(null)
    private val busyState = mutableStateOf(false)

    /** 解锁后匹配到的多个候选项（解锁模式）。 */
    private val candidatesState = mutableStateOf<List<AutofillCipher>>(emptyList())

    /** 是否显示主密码输入表单；有指纹时初始为 false（自动弹指纹），无指纹直接显示主密码。 */
    private val usePasswordInputState = mutableStateOf(false)

    /** 是否已经自动弹出过指纹验证，避免重复触发。 */
    private var autoBiometricTriggered = false

    /** 由 CredentialProviderActivity 以 startActivityForResult 启动的 CredentialManager 保存模式。 */
    private var credentialManagerMode: Boolean = false

    /** 仅解锁模式：供自动填充解锁建议使用，解锁后直接返回，不回锁、不保存。 */
    private var unlockOnlyMode: Boolean = false

    /** 是否已经把结果通过 setResult 回传（防止重复）。 */
    private var resultDelivered: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        credentialManagerMode = intent.getBooleanExtra(EXTRA_CREDENTIAL_MANAGER_MODE, false)
        unlockOnlyMode = intent.getBooleanExtra(EXTRA_UNLOCK_ONLY_MODE, false)
        // 返回键/手势取消：CredentialManager 模式也要回传取消结果（而非仅 finish）
        onBackPressedDispatcher.addCallback(this) { deliverCancelAndFinish() }
        val unlockedUserId = authRepository.userStateFlow.value?.activeUserId
        val alreadyUnlocked = unlockedUserId != null && vaultLockManager.isVaultUnlocked(unlockedUserId)
        if (unlockOnlyMode) {
            // 自动填充「解锁」建议：已解锁时直接继续完成填充，不弹窗、不保存任何东西。
            if (alreadyUnlocked) {
                completeAutofillAfterUnlock()
                return
            }
        } else {
            val item: com.x8bit.bitwarden.data.autofill.model.AutofillSaveItem? =
                if (credentialManagerMode) {
                    intent.getStringExtra(EXTRA_CREDENTIAL_PASSWORD)?.let { password ->
                        com.x8bit.bitwarden.data.autofill.model.AutofillSaveItem.Login(
                            username = intent.getStringExtra(EXTRA_CREDENTIAL_USERNAME),
                            password = password,
                            uri = intent.getStringExtra(EXTRA_CREDENTIAL_URI),
                        )
                    }
                } else {
                    intent.getAutofillSaveItemOrNull()
                }
            if (item == null) {
                deliverCancelAndFinish()
                return
            }
            saveItem = item
            // 密码库已解锁时无需再弹窗：直接后台保存并回传结果（与 APP 共用同一解锁会话）。
            if (alreadyUnlocked) {
                saveAfterUnlock()
                return
            }
        }
        val account = authRepository.userStateFlow.value?.activeAccount
        canUseBiometrics = account?.isBiometricsEnabled == true &&
            authRepository.getOrCreateCipher(account.userId) != null
        // 有指纹时优先自动弹指纹；没有指纹就直接显示主密码输入。
        usePasswordInputState.value = !canUseBiometrics
        setContent {
            BitwardenTheme {
                UnlockSaveDialog(
                    canUseBiometrics = canUseBiometrics,
                    busyState = busyState,
                    errorState = errorState,
                    passwordState = passwordState,
                    onUnlockWithMasterPassword = ::unlockWithMasterPassword,
                    onUnlockWithBiometrics = ::unlockWithBiometrics,
                    onCancel = { deliverCancelAndFinish() },
                    unlockOnly = unlockOnlyMode,
                    candidates = candidatesState.value,
                    onCandidateSelected = ::completeWithCipher,
                    usePasswordInput = usePasswordInputState.value,
                    onUseMasterPassword = { usePasswordInputState.value = true },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        promptBiometricsIfNeeded()
    }

    /** 有指纹时自动弹一次系统指纹验证；取消/失败后回退主密码输入。 */
    private fun promptBiometricsIfNeeded() {
        if (!canUseBiometrics || autoBiometricTriggered || usePasswordInputState.value ||
            candidatesState.value.isNotEmpty() || busyState.value || isFinishing
        ) return
        autoBiometricTriggered = true
        unlockWithBiometrics()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 解锁模式依赖原始 Intent 中的 EXTRA_ASSIST_STRUCTURE 生成回填 Dataset，不能被覆盖。
        if (unlockOnlyMode) return
        setIntent(intent)
        // 同一次保存被 Autofill 与 CredentialManager 两条路径同时触发时，只保留一个弹窗实例；
        // 若第二次来自 CredentialManager，则升级为 CM 模式，保存完成后回传 CreatePasswordResponse。
        if (intent.getBooleanExtra(EXTRA_CREDENTIAL_MANAGER_MODE, false)) {
            credentialManagerMode = true
        }
    }

    private fun unlockWithMasterPassword() {
        val password = passwordState.value
        if (password.isEmpty() || busyState.value) return
        errorState.value = null
        busyState.value = true
        lifecycleScope.launch {
            val result = vaultRepository.unlockVaultWithMasterPassword(password)
            handleUnlockResult(result)
        }
    }

    private fun unlockWithBiometrics() {
        if (busyState.value) return
        val account = authRepository.userStateFlow.value?.activeAccount ?: return
        val cipher = authRepository.getOrCreateCipher(account.userId) ?: return
        errorState.value = null
        val biometricsManager = BiometricsManager.create(
            activity = this,
            config = BiometricsConfig(
                promptTitleRes = BitwardenString.bitwarden,
                biometricsPromptDescriptionRes = BitwardenString.biometrics_direction,
                isDeviceCredentialAllowedForBiometrics = false,
            ),
        )
        biometricsManager.promptBiometrics(
            onSuccess = { unlockedCipher ->
                busyState.value = true
                lifecycleScope.launch {
                    val result = vaultRepository.unlockVaultWithBiometrics(unlockedCipher)
                    handleUnlockResult(result)
                }
            },
            onCancel = { usePasswordInputState.value = true },
            onLockOut = {
                errorState.value = "生物识别已锁定，请使用主密码"
                usePasswordInputState.value = true
            },
            onError = {
                errorState.value = "生物识别失败，请使用主密码"
                usePasswordInputState.value = true
            },
            cipher = cipher,
        )
    }

    private fun handleUnlockResult(result: VaultUnlockResult) {
        if (result is VaultUnlockResult.Success) {
            if (unlockOnlyMode) {
                completeAutofillAfterUnlock()
            } else {
                saveAfterUnlock()
            }
        } else {
            busyState.value = false
            errorState.value = "主密码不正确，请重试"
        }
    }

    /**
     * 仅解锁模式下解锁成功后继续完成 Autofill：
     * - 有 AssistStructure（经典 Autofill 数据集点击）：匹配凭据并回填；多个候选时在卡片内选择。
     * - 无 AssistStructure（CredentialManager UNLOCK_ACCOUNT）：仅返回解锁成功，系统重查凭据。
     */
    private fun completeAutofillAfterUnlock() {
        lifecycleScope.launch {
            val assistStructure = intent.getAutofillAssistStructureOrNull()
            if (assistStructure == null) {
                setResult(Activity.RESULT_OK)
                finish()
                return@launch
            }
            busyState.value = true
            val keepAlive = launch { vaultRepository.vaultDataStateFlow.collect { } }
            withTimeoutOrNull(WAIT_FOR_DECRYPT_TIMEOUT_MS) {
                vaultRepository.decryptCipherListResultStateFlow.first { it is DataState.Loaded }
            }
            val autofillRequest = autofillParser.parse(
                autofillAppInfo = this@AutofillSaveUnlockActivity.toAutofillAppInfo(),
                assistStructure = assistStructure,
            )
            if (autofillRequest !is AutofillRequest.Fillable) {
                keepAlive.cancel()
                busyState.value = false
                setResult(Activity.RESULT_CANCELED)
                finish()
                return@launch
            }
            val candidates: List<AutofillCipher> = when (autofillRequest.partition) {
                is AutofillPartition.Login -> autofillRequest.uri
                    ?.let { autofillCipherProvider.getLoginAutofillCiphers(uri = it) }
                    .orEmpty()
                is AutofillPartition.Card -> autofillCipherProvider.getCardAutofillCiphers()
                is AutofillPartition.Identity -> autofillCipherProvider.getIdentityAutofillCiphers()
            }
            keepAlive.cancel()
            busyState.value = false
            when {
                candidates.isEmpty() -> {
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                }
                candidates.size == 1 -> completeWithCipher(candidates.first())
                else -> candidatesState.value = candidates
            }
        }
    }

    /** 用一个匹配到的凭据完成自动填充（构建 Dataset 并回传给系统）。 */
    private fun completeWithCipher(cipher: AutofillCipher) {
        val cipherId = cipher.cipherId ?: run {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        busyState.value = true
        lifecycleScope.launch {
            val cipherView = (vaultRepository.getCipher(cipherId = cipherId.toString()) as? GetCipherResult.Success)?.cipherView
            if (cipherView == null) {
                busyState.value = false
                setResult(Activity.RESULT_CANCELED)
                finish()
                return@launch
            }
            autofillCompletionManager.completeAutofill(
                activity = this@AutofillSaveUnlockActivity,
                cipherView = cipherView,
            )
        }
    }

    private fun saveAfterUnlock() {
        val item = saveItem ?: run {
            busyState.value = false
            finish()
            return
        }
        lifecycleScope.launch {
            // Keep a subscriber alive so the vault re-decrypts its ciphers after unlocking.
            val keepAlive = launch {
                vaultRepository.vaultDataStateFlow.collect { }
            }
            withTimeoutOrNull(WAIT_FOR_DECRYPT_TIMEOUT_MS) {
                vaultRepository.decryptCipherListResultStateFlow.first { it is DataState.Loaded }
            }
            autofillSaveManager.saveInBackground(
                context = applicationContext,
                autofillSaveItem = item,
            ) { succeeded ->
                runOnUiThread {
                    keepAlive.cancel()
                    // 不再立即回锁：保持与 APP 共享的解锁会话，交给 VaultLockManager 的
                    // APP 会话超时设置（VaultTimeout）在后台自动上锁。
                    busyState.value = false
                    deliverSaveResult(succeeded)
                    finish()
                }
            }
        }
    }
    /** 用户取消/返回：CredentialManager 模式要回传取消异常。 */
    private fun deliverCancelAndFinish() {
        if (credentialManagerMode && !resultDelivered) {
            resultDelivered = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val resultIntent = Intent()
                PendingIntentHandler.setCreateCredentialException(
                    intent = resultIntent,
                    exception = CreateCredentialCancellationException(),
                )
                setResult(Activity.RESULT_OK, resultIntent)
            }
        }
        finish()
    }

    /** 保存完成：CredentialManager 模式要回传 CreatePasswordResponse 或错误异常。 */
    private fun deliverSaveResult(succeeded: Boolean) {
        if (!credentialManagerMode || resultDelivered) return
        resultDelivered = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val resultIntent = Intent()
            if (succeeded) {
                PendingIntentHandler.setCreateCredentialResponse(
                    intent = resultIntent,
                    response = CreatePasswordResponse(),
                )
            } else {
                PendingIntentHandler.setCreateCredentialException(
                    intent = resultIntent,
                    exception = CreateCredentialUnknownException(),
                )
            }
            setResult(Activity.RESULT_OK, resultIntent)
        }
    }
}

/** 供 CredentialProviderActivity 传入的 extras。 */
const val EXTRA_CREDENTIAL_MANAGER_MODE: String = "credential_manager_mode"
const val EXTRA_CREDENTIAL_USERNAME: String = "credential_manager_username"
const val EXTRA_CREDENTIAL_PASSWORD: String = "credential_manager_password"
const val EXTRA_CREDENTIAL_URI: String = "credential_manager_uri"
const val EXTRA_UNLOCK_ONLY_MODE: String = "unlock_only_mode"

private const val WAIT_FOR_DECRYPT_TIMEOUT_MS: Long = 5_000L

@Composable
private fun UnlockSaveDialog(
    canUseBiometrics: Boolean,
    busyState: androidx.compose.runtime.MutableState<Boolean>,
    errorState: androidx.compose.runtime.MutableState<String?>,
    passwordState: androidx.compose.runtime.MutableState<String>,
    onUnlockWithMasterPassword: () -> Unit,
    onUnlockWithBiometrics: () -> Unit,
    onCancel: () -> Unit,
    unlockOnly: Boolean = false,
    candidates: List<AutofillCipher> = emptyList(),
    onCandidateSelected: (AutofillCipher) -> Unit = {},
    usePasswordInput: Boolean = true,
    onUseMasterPassword: () -> Unit = {},
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Card(shape = RoundedCornerShape(24.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (candidates.isNotEmpty()) {
                    Text(
                        text = "选择要填充的账号",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    candidates.forEach { candidate ->
                        OutlinedButton(
                            onClick = { onCandidateSelected(candidate) },
                            enabled = !busyState.value,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(text = candidate.name)
                                if (candidate.subtitle.isNotBlank()) {
                                    Text(
                                        text = candidate.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text("取消")
                    }
                } else {
                    Text(
                        text = if (unlockOnly) "解锁 Bitwarden" else "保存到 Bitwarden",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (!usePasswordInput) {
                        // 指纹优先：立即自动弹系统指纹，界面保持极简。
                        Text(
                            text = "请使用指纹解锁",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(
                            onClick = onUseMasterPassword,
                            enabled = !busyState.value,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("使用主密码")
                        }
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.align(Alignment.End),
                        ) {
                            Text("取消")
                        }
                    } else {
                        OutlinedTextField(
                            value = passwordState.value,
                            onValueChange = {
                                passwordState.value = it
                                errorState.value = null
                            },
                            label = { Text("主密码") },
                            singleLine = true,
                            enabled = !busyState.value,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { onUnlockWithMasterPassword() }),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        errorState.value?.let { message ->
                            Text(
                                text = message,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Button(
                            onClick = onUnlockWithMasterPassword,
                            enabled = !busyState.value && passwordState.value.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                when {
                                    busyState.value && unlockOnly -> "正在解锁…"
                                    busyState.value -> "正在解锁并保存…"
                                    unlockOnly -> "解锁"
                                    else -> "解锁并保存"
                                },
                            )
                        }
                        if (canUseBiometrics) {
                            TextButton(
                                onClick = onUnlockWithBiometrics,
                                enabled = !busyState.value,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("使用指纹解锁")
                            }
                        }
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.align(Alignment.End),
                        ) {
                            Text("取消")
                        }
                    }
                }
            }
        }
    }
}
