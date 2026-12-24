package com.x8bit.bitwarden.data.autofill.manager

import android.app.assist.AssistStructure
import android.service.autofill.FillResponse
import com.x8bit.bitwarden.data.autofill.model.AutofillAppInfo

/**
 * A manager for completing the autofill flow after the user unlocked the vault from a
 * standalone unlock dialog.
 */
interface AutofillUnlockCompletionManager {

    /**
     * Rebuilds a [FillResponse] for the original [assistStructure] now that the vault is unlocked.
     *
     * Returning this response to the Autofill framework as the authentication result makes the
     * framework replace the previous (locked) response and refresh the suggestions shown to the
     * user without requiring a page refresh. Returns null when a response cannot be built.
     */
    suspend fun buildUnlockedFillResponse(
        autofillAppInfo: AutofillAppInfo,
        assistStructure: AssistStructure,
    ): FillResponse?
}

