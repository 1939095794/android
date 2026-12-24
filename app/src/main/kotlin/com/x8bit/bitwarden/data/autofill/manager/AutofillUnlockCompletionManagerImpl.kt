package com.x8bit.bitwarden.data.autofill.manager

import android.app.assist.AssistStructure
import android.service.autofill.FillResponse
import com.x8bit.bitwarden.data.autofill.builder.FillResponseBuilder
import com.x8bit.bitwarden.data.autofill.builder.FilledDataBuilder
import com.x8bit.bitwarden.data.autofill.builder.SaveInfoBuilder
import com.x8bit.bitwarden.data.autofill.model.AutofillAppInfo
import com.x8bit.bitwarden.data.autofill.model.AutofillRequest
import com.x8bit.bitwarden.data.autofill.parser.AutofillParser
import com.x8bit.bitwarden.data.autofill.util.isMatchingVaultItem
import com.x8bit.bitwarden.data.platform.manager.ciphermatching.CipherMatchingManager
import com.x8bit.bitwarden.data.vault.repository.VaultRepository

/**
 * Primary implementation of [AutofillUnlockCompletionManager]. Mirrors the already-unlocked path
 * of AutofillProcessorImpl.process() using the AssistStructure from the authentication intent.
 */
@Suppress("LongParameterList")
class AutofillUnlockCompletionManagerImpl(
    private val autofillParser: AutofillParser,
    private val filledDataBuilder: FilledDataBuilder,
    private val fillResponseBuilder: FillResponseBuilder,
    private val saveInfoBuilder: SaveInfoBuilder,
    private val vaultRepository: VaultRepository,
    private val cipherMatchingManager: CipherMatchingManager,
) : AutofillUnlockCompletionManager {
    override suspend fun buildUnlockedFillResponse(
        autofillAppInfo: AutofillAppInfo,
        assistStructure: AssistStructure,
    ): FillResponse? {
        val autofillRequest = autofillParser.parse(
            autofillAppInfo = autofillAppInfo,
            assistStructure = assistStructure,
        )
        if (autofillRequest !is AutofillRequest.Fillable) return null
        val filledData = filledDataBuilder.build(autofillRequest = autofillRequest)
        val saveInfo = saveInfoBuilder.buildAfterUnlock(
            autofillPartition = autofillRequest.partition,
            isUpdate = isMatchingVaultItem(
                request = autofillRequest,
                vaultRepository = vaultRepository,
                cipherMatchingManager = cipherMatchingManager,
            ),
        )
        return fillResponseBuilder.build(
            autofillAppInfo = autofillAppInfo,
            filledData = filledData,
            saveInfo = saveInfo,
        )
    }
}

