package com.x8bit.bitwarden

import android.app.Application
import android.content.pm.PackageManager
import android.provider.Settings
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import com.bitwarden.annotation.OmitFromCoverage
import com.bitwarden.data.manager.flightrecorder.FlightRecorderManager
import com.x8bit.bitwarden.data.auth.manager.AuthRequestNotificationManager
import com.x8bit.bitwarden.data.autofill.manager.FillAssistManager
import com.x8bit.bitwarden.data.platform.datasource.disk.legacy.DiskSourceMigrationLogger
import com.x8bit.bitwarden.data.platform.manager.LogsManager
import com.x8bit.bitwarden.data.platform.manager.event.OrganizationEventManager
import com.x8bit.bitwarden.data.platform.manager.network.NetworkConfigManager
import com.x8bit.bitwarden.data.platform.manager.restriction.RestrictionManager
import com.x8bit.bitwarden.data.platform.repository.EnvironmentRepository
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

    override fun onCreate() {
        super.onCreate()
        // These must be initialized in order to ensure that the restrictionManager does not
        // override the environmentRepository values.
        restrictionManager.initialize()
        environmentRepository.initialize()
        // WebDAV 改造版：首次启动时把自己注册为系统凭据提供方，让 passkey 出现在系统选择器里。
        ensureCredentialProviderRegistered()
    }

    /**
     * WebDAV 改造版：把本应用注册为系统凭据提供方（passkey 选择器用）。
     *
     * 部分国产 ROM（如 HyperOS）的"密码和账号"设置页只改 autofill 首选服务，
     * 不会把 Bitwarden 加入 passkey 凭据提供方白名单（Settings.Secure.credential_service），
     * 导致网站注册/使用 passkey 时选择器里没有 Bitwarden。这里在启动时幂等地把自己
     * 追加进该白名单：已在列表则跳过，不在则追加，保留系统原有条目。
     *
     * 需要 WRITE_SECURE_SETTINGS 权限（protectionLevel 含 development，
     * debuggable 的 .dev 构建声明后由系统自动授予）。无权限、无该设置项或任何异常时
     * 静默跳过，绝不影响应用启动。
     */
    private fun ensureCredentialProviderRegistered() {
        try {
            if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Timber.d("WRITE_SECURE_SETTINGS not granted; skip credential provider registration")
                return
            }

            val component = "$packageName/$CREDENTIAL_PROVIDER_SERVICE_CLASS"
            val current = Settings.Secure.getString(contentResolver, CREDENTIAL_SERVICE_KEY)
            if (current?.split(':')?.contains(component) == true) {
                Timber.d("Already registered as credential provider: $component")
                return
            }

            val updated =
                if (current.isNullOrBlank()) {
                    component
                } else {
                    "$current:$component"
                }
            Settings.Secure.putString(contentResolver, CREDENTIAL_SERVICE_KEY, updated)
            Timber.d("Registered as credential provider: $component")
        } catch (e: Exception) {
            // 系统定制差异、权限被撤销等情况下绝不能让 app 启动崩溃。
            Timber.w(e, "Failed to register as credential provider")
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Timber.w("onLowMemory")
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = imageLoader.get()

    companion object {
        private const val CREDENTIAL_SERVICE_KEY = "credential_service"
        private const val CREDENTIAL_PROVIDER_SERVICE_CLASS =
            "com.x8bit.bitwarden.Autofill.CredentialProviderService"
    }
}
