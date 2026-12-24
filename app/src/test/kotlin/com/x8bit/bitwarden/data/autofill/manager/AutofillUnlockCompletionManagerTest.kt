package com.x8bit.bitwarden.data.autofill.manager

import android.app.assist.AssistStructure
import android.service.autofill.FillResponse
import android.service.autofill.SaveInfo
import com.x8bit.bitwarden.data.autofill.builder.FillResponseBuilder
import com.x8bit.bitwarden.data.autofill.builder.FilledDataBuilder
import com.x8bit.bitwarden.data.autofill.builder.SaveInfoBuilder
import com.x8bit.bitwarden.data.autofill.model.AutofillAppInfo
import com.x8bit.bitwarden.data.autofill.model.AutofillPartition
import com.x8bit.bitwarden.data.autofill.model.AutofillRequest
import com.x8bit.bitwarden.data.autofill.model.FilledData
import com.x8bit.bitwarden.data.autofill.parser.AutofillParser
import com.x8bit.bitwarden.data.platform.manager.ciphermatching.CipherMatchingManager
import com.x8bit.bitwarden.data.vault.repository.VaultRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class AutofillUnlockCompletionManagerTest {
    private val autofillParser: AutofillParser = mockk()
    private val filledDataBuilder: FilledDataBuilder = mockk()
    private val fillResponseBuilder: FillResponseBuilder = mockk()
    private val saveInfoBuilder: SaveInfoBuilder = mockk()
    private val vaultRepository: VaultRepository = mockk()
    private val cipherMatchingManager: CipherMatchingManager = mockk()

    private val manager = AutofillUnlockCompletionManagerImpl(
        autofillParser = autofillParser,
        filledDataBuilder = filledDataBuilder,
        fillResponseBuilder = fillResponseBuilder,
        saveInfoBuilder = saveInfoBuilder,
        vaultRepository = vaultRepository,
        cipherMatchingManager = cipherMatchingManager,
    )
    private val autofillAppInfo: AutofillAppInfo = mockk()
    private val assistStructure: AssistStructure = mockk()

    @Test
    fun `buildUnlockedFillResponse should return null when request is unfillable`() = runTest {
        every {
            autofillParser.parse(
                autofillAppInfo = autofillAppInfo,
                assistStructure = assistStructure,
            )
        } returns AutofillRequest.Unfillable
        val actual = manager.buildUnlockedFillResponse(
            autofillAppInfo = autofillAppInfo,
            assistStructure = assistStructure,
        )
        assertNull(actual)
        coVerify(exactly = 0) { filledDataBuilder.build(any()) }
    }

    @Test
    fun `buildUnlockedFillResponse should build response from filled data and save info`() = runTest {
        val request = AutofillRequest.Fillable(
            ignoreAutofillIds = emptyList(),
            inlinePresentationSpecs = null,
            maxInlineSuggestionsCount = 5,
            packageName = "com.test",
            partition = AutofillPartition.Card(views = emptyList()),
            uri = null,
        )
        val filledData: FilledData = mockk()
        val saveInfo: SaveInfo = mockk()
        val response: FillResponse = mockk()
        every {
            autofillParser.parse(
                autofillAppInfo = autofillAppInfo,
                assistStructure = assistStructure,
            )
        } returns request
        coEvery { filledDataBuilder.build(autofillRequest = request) } returns filledData
        every {
            saveInfoBuilder.buildAfterUnlock(autofillPartition = request.partition, isUpdate = false)
        } returns saveInfo
        every {
            fillResponseBuilder.build(
                autofillAppInfo = autofillAppInfo,
                filledData = filledData,
                saveInfo = saveInfo,
            )
        } returns response
        val actual = manager.buildUnlockedFillResponse(
            autofillAppInfo = autofillAppInfo,
            assistStructure = assistStructure,
        )
        assertSame(response, actual)
        verify(exactly = 1) {
            saveInfoBuilder.buildAfterUnlock(autofillPartition = request.partition, isUpdate = false)
            fillResponseBuilder.build(
                autofillAppInfo = autofillAppInfo,
                filledData = filledData,
                saveInfo = saveInfo,
            )
        }
    }
}
