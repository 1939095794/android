package com.bitwarden.network.service

import com.bitwarden.network.api.DigitalAssetLinkApi
import com.bitwarden.network.model.DigitalAssetLinkCheckResponseJson
import com.bitwarden.network.util.toResult
import timber.log.Timber

/** 单端点 DAL 请求超时毫秒数。 */
private const val DAL_TIMEOUT_MS = 8_000L

/**
 * Primary implementation of [DigitalAssetLinkService].
 *
 * DAL 服务器多端点故障切换：按顺序尝试各端点，网络层失败/超时切下一个；
 * HTTP 200（含 linked:false）视为有效响应直接返回，不视为服务故障。
 */
internal class DigitalAssetLinkServiceImpl(
    private val digitalAssetLinkApis: List<DigitalAssetLinkApi>,
) : DigitalAssetLinkService {

    override suspend fun checkDigitalAssetLinksRelations(
        sourceWebSite: String,
        targetPackageName: String,
        targetCertificateFingerprint: String,
        relations: List<String>,
    ): Result<DigitalAssetLinkCheckResponseJson> {
        var lastResult: Result<DigitalAssetLinkCheckResponseJson>? = null
        digitalAssetLinkApis.forEachIndexed { index, api ->
            val result = kotlinx.coroutines.withTimeoutOrNull(DAL_TIMEOUT_MS) {
                api.checkDigitalAssetLinksRelations(
                    sourceWebSite = sourceWebSite,
                    targetPackageName = targetPackageName,
                    targetCertificateFingerprint = targetCertificateFingerprint,
                    relations = relations,
                ).toResult()
            }
            if (result != null && result.isSuccess) {
                if (index > 0) {
                    Timber.d("DAL check succeeded via endpoint #%d", index)
                }
                return result
            }
            val failureMessage = result?.exceptionOrNull()?.message ?: "timeout"
            Timber.d("DAL endpoint #%d failed: %s", index, failureMessage)
            lastResult = result ?: lastResult
        }
        return lastResult ?: Result.failure(IllegalStateException("All DAL endpoints unavailable"))
    }
}