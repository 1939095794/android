package com.x8bit.bitwarden

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.credentials.CredentialManager
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import com.bitwarden.annotation.OmitFromCoverage
import com.bitwarden.data.manager.flightrecorder.FlightRecorderManager
import com.x8bit.bitwarden.data.auth.manager.AuthRequestNotificationManager
import com.x8bit.bitwarden.data.credentials.processor.CredentialProviderProcessor
import com.x8bit.bitwarden.data.autofill.manager.FillAssistManager
import com.x8bit.bitwarden.data.platform.datasource.disk.legacy.DiskSourceMigrationLogger
import com.x8bit.bitwarden.data.platform.manager.LogsManager
import com.x8bit.bitwarden.data.platform.manager.event.OrganizationEventManager
import com.x8bit.bitwarden.data.platform.manager.network.NetworkConfigManager
import com.x8bit.bitwarden.data.platform.manager.restriction.RestrictionManager
import com.x8bit.bitwarden.data.platform.manager.update.UpdateCheckWorker
import com.x8bit.bitwarden.data.platform.manager.update.UpdateManager
import com.x8bit.bitwarden.data.platform.repository.EnvironmentRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import timber.log.Timber
import javax.inject.Inject

/**
 * Custom application class.
 */
@OmitFromCoverage
@HiltAndroidApp
class BitwardenApplication : Application(), SingletonImageLoader.Factory {
    // Inject classes here that must be triggered on startup but are not otherwise consumed by
    // other callers.
    @Inject
    lateinit var flightRecorder: FlightRecorderManager

    @Inject
    lateinit var logsManager: LogsManager

    @Inject
    lateinit var diskSourceMigrationLogger: DiskSourceMigrationLogger

    @Inject
    lateinit var fillAssistManager: FillAssistManager

    @Inject
    lateinit var networkConfigManager: NetworkConfigManager

    @Inject
    lateinit var authRequestNotificationManager: AuthRequestNotificationManager

    @Inject
    lateinit var organizationEventManager: OrganizationEventManager

    @Inject
    lateinit var restrictionManager: RestrictionManager

    @Inject
    lateinit var environmentRepository: EnvironmentRepository

    @Inject
    lateinit var imageLoader: Lazy<ImageLoader>

    /** WebDAV 自动更新：供无构造函数注入的 WorkManager Worker 使用。 */
    @Inject
    lateinit var updateManager: UpdateManager

    /** 凭据提供方服务依赖预热：系统首次拉起通行密钥弹窗时避免冷启动 Hilt 全图注入卡顿。 */
    @Inject
    lateinit var credentialProviderProcessor: Lazy<CredentialProviderProcessor>

    override fun onCreate() {
        super.onCreate()
        // These must be initialized in order to ensure that the restrictionManager does not
        // override the environmentRepository values.
        restrictionManager.initialize()
        environmentRepository.initialize()
        // WebDAV 改造版：首次启动引导用户把 Bitwarden 启用为系统凭据提供方，
        // 让 passkey 出现在系统选择器里（Android 12+ 禁止第三方 app 自行写 credential_service，
        // 只能由用户在系统设置里手动开启，这里只负责跳转引导，且仅提示一次）。
        // UI 性能优化：这两项都延迟到首帧之后执行——isEnabledCredentialProviderService 是同步
        // binder 调用、WorkManager enqueue 首次会触发 androidx.startup 初始化，放在 onCreate
        // 主线程会拖慢冷启动。post 到主线程消息队列，Activity 首帧绘制完成后再跑。
        Handler(Looper.getMainLooper()).post {
            promptCredentialProviderSetupIfNeeded()
            // WebDAV 自动更新：每 24h 检查一次 GitHub Release（失败静默，不影响启动）。
            UpdateCheckWorker.enqueue(this)
            // 后台预热 CredentialProviderService 的 Hilt 依赖图，避免首次调用通行密钥时冷启动延迟。
            preloadCredentialProviderDependencies()
        }
    }

    private fun preloadCredentialProviderDependencies() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        CoroutineScope(Dispatchers.Default).launch {
            try {
                credentialProviderProcessor.get()
            } catch (e: Exception) {
                Timber.w(e, "Failed to preload credential provider dependencies")
            }
        }
    }

    /**
     * WebDAV 改造版：引导用户把 Bitwarden 启用为系统凭据提供方（passkey 选择器用）。
     *
     * Android 12+ 起 credential_service 是 @hide 受保护设置项，第三方 app 无法自行读写，
     * 唯一合规路径是用户在系统"凭据提供方"设置页手动开启。因此在首次启动时：
     * 1) 用公开的 CredentialManager API 检测本应用凭据服务是否已启用；
     * 2) 未启用则跳到系统凭据提供方设置页，让用户一键开启；
     * 3) 用 SharedPreferences 记录已引导过，避免每次启动都跳设置页打扰用户。
     * 任何异常都静默跳过，绝不影响应用启动。
     */
    private fun promptCredentialProviderSetupIfNeeded() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                Timber.d("Credential provider settings need Android 14+; skip prompt")
                return
            }

            val prefs = getSharedPreferences(CREDENTIAL_SETUP_PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_CREDENTIAL_SETUP_PROMPTED, false)) {
                Timber.d("Credential provider setup already prompted; skip")
                return
            }

            // 已启用则不打扰用户，只记下标记。
            if (isBitwardenCredentialProviderEnabled()) {
                Timber.d("Already enabled as credential provider; skip prompt")
                prefs.edit().putBoolean(KEY_CREDENTIAL_SETUP_PROMPTED, true).apply()
                return
            }

            // 未启用：跳到系统凭据提供方设置页，让用户手动开启 Bitwarden。
            CredentialManager.create(this).createSettingsPendingIntent().send()
            prefs.edit().putBoolean(KEY_CREDENTIAL_SETUP_PROMPTED, true).apply()
            Timber.d("Opened credential provider settings to prompt manual enablement")
        } catch (e: Exception) {
            // 部分 ROM 无该设置页或权限受限时绝不能让 app 启动崩溃。
            Timber.w(e, "Failed to prompt credential provider setup")
        }
    }

    /**
     * 通过 framework 公开 API 判断本应用的凭据提供方服务是否已为当前用户启用。
     */
    private fun isBitwardenCredentialProviderEnabled(): Boolean {
        val component = ComponentName(this, CREDENTIAL_PROVIDER_SERVICE_CLASS)
        val frameworkManager = getSystemService(android.credentials.CredentialManager::class.java)
        return frameworkManager?.isEnabledCredentialProviderService(component) == true
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Timber.w("onLowMemory")
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = imageLoader.get()

    companion object {
        private const val CREDENTIAL_SETUP_PREFS = "credential_setup"
        private const val KEY_CREDENTIAL_SETUP_PROMPTED = "setup_prompted"
        private const val CREDENTIAL_PROVIDER_SERVICE_CLASS =
            "com.x8bit.bitwarden.Autofill.CredentialProviderService"
    }
}
