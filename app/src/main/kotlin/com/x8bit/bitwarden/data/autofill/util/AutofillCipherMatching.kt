package com.x8bit.bitwarden.data.autofill.util

import com.bitwarden.vault.CipherListViewType
import com.x8bit.bitwarden.data.autofill.model.AutofillPartition
import com.x8bit.bitwarden.data.autofill.model.AutofillRequest
import com.x8bit.bitwarden.data.autofill.model.AutofillView
import com.x8bit.bitwarden.data.platform.manager.ciphermatching.CipherMatchingManager
import com.x8bit.bitwarden.data.platform.util.isActive
import com.x8bit.bitwarden.data.vault.repository.VaultRepository

/**
 * Returns true when the fill request matches an existing active login cipher, meaning the
 * upcoming save will update that item instead of creating a new one.
 */
internal suspend fun isMatchingVaultItem(
    request: AutofillRequest.Fillable,
    vaultRepository: VaultRepository,
    cipherMatchingManager: CipherMatchingManager,
): Boolean {
    val partition = request.partition as? AutofillPartition.Login ?: return false
    val uri = request.uri ?: return false
    val matchUri = if (uri.startsWith("http://") || uri.startsWith("https://") || uri.startsWith("androidapp://")) {
        uri
    } else {
        "https://$uri"
    }
    val username = partition.views
        .filterIsInstance<AutofillView.Login.Username>()
        .firstOrNull()
        ?.data
        ?.textValue

    val loginCiphers = vaultRepository
        .vaultDataStateFlow
        .value
        .data
        ?.decryptCipherListResult
        ?.successes
        ?.filter { it.type is CipherListViewType.Login && it.isActive }
        ?: return false

    return cipherMatchingManager
        .filterCiphersForMatches(cipherListViews = loginCiphers, matchUri = matchUri)
        .any { username == null || it.login?.username == username }
}
