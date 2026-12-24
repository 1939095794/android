package com.x8bit.bitwarden.data.autofill.builder

import android.content.Context
import android.service.autofill.FillRequest
import android.service.autofill.SaveInfo
import com.bitwarden.ui.platform.resource.BitwardenString
import com.x8bit.bitwarden.data.autofill.model.AutofillPartition
import com.x8bit.bitwarden.data.platform.repository.SettingsRepository
import timber.log.Timber

/**
 * The primary implementation of [SaveInfoBuilder].This is used for converting autofill data into
 * a save info.
 */
class SaveInfoBuilderImpl(
    val context: Context,
    val settingsRepository: SettingsRepository,
) : SaveInfoBuilder {

    override fun build(
        autofillPartition: AutofillPartition,
        fillRequest: FillRequest,
        packageName: String?,
        isUpdate: Boolean,
    ): SaveInfo? {
        Timber.d("Autofill request constructing SaveInfo -- ${fillRequest.id}")
        // Make sure that the save prompt is possible before reading other FillRequest fields.
        if (settingsRepository.isAutofillSavePromptDisabled ||
            !autofillPartition.canPerformSaveRequest
        ) {
            return null
        }
        // Docs state that password fields cannot be reliably saved
        // in Compat mode since they show as masked values.
        val isInCompatMode = (fillRequest.flags or
            FillRequest.FLAG_COMPATIBILITY_MODE_REQUEST) == fillRequest.flags
        Timber.d("Autofill request isInCompatMode=$isInCompatMode -- ${fillRequest.id}")
        return buildInternal(
            autofillPartition = autofillPartition,
            isInCompatMode = isInCompatMode,
            isUpdate = isUpdate,
        )
    }

    override fun buildAfterUnlock(
        autofillPartition: AutofillPartition,
        isUpdate: Boolean,
    ): SaveInfo? = buildInternal(
        autofillPartition = autofillPartition,
        // 解锁后重建的响应拿不到原始 FillRequest 的 flags，按非兼容模式处理。
        isInCompatMode = false,
        isUpdate = isUpdate,
    )

    private fun buildInternal(
        autofillPartition: AutofillPartition,
        isInCompatMode: Boolean,
        isUpdate: Boolean,
    ): SaveInfo? {
        // Make sure that the save prompt is possible.
        val canPerformSaveRequest = autofillPartition.canPerformSaveRequest
        if (settingsRepository.isAutofillSavePromptDisabled || !canPerformSaveRequest) return null

        // If login and compat mode, the password might be obfuscated,
        // in which case we should skip the save request.
        return if (autofillPartition is AutofillPartition.Login && isInCompatMode) {
            null
        } else {
            SaveInfo
                .Builder(
                    autofillPartition.saveType,
                    autofillPartition.requiredSaveIds.toTypedArray(),
                )
                .apply {
                    // setOptionalIds will throw an IllegalArgumentException if the array is empty
                    autofillPartition
                        .optionalSaveIds
                        .takeUnless { it.isEmpty() }
                        ?.let { setOptionalIds(it.toTypedArray()) }
                    if (isInCompatMode) setFlags(SaveInfo.FLAG_SAVE_ON_ALL_VIEWS_INVISIBLE)
                    if (isUpdate) {
                        setDescription(context.getString(BitwardenString.autofill_update_description))
                    }
                }
                .build()
        }
    }
}
