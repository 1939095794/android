package com.x8bit.bitwarden.data.vault.datasource.webdav

import com.bitwarden.core.data.util.asFailure
import com.bitwarden.core.data.util.asSuccess
import com.bitwarden.core.data.util.flatMap
import com.bitwarden.network.model.ArchiveCipherResponseJson
import com.bitwarden.network.model.AttachmentInfo
import com.bitwarden.network.model.AttachmentJsonRequest
import com.bitwarden.network.model.AttachmentJsonResponse
import com.bitwarden.network.model.BulkShareCiphersJsonRequest
import com.bitwarden.network.model.CipherJsonRequest
import com.bitwarden.network.model.CipherMiniResponseJson
import com.bitwarden.network.model.CreateCipherInOrganizationJsonRequest
import com.bitwarden.network.model.CreateCipherResponseJson
import com.bitwarden.network.model.GetCipherResponse
import com.bitwarden.network.model.ImportCiphersJsonRequest
import com.bitwarden.network.model.ImportCiphersResponseJson
import com.bitwarden.network.model.ShareCipherJsonRequest
import com.bitwarden.network.model.SyncResponseJson
import com.bitwarden.network.model.UnarchiveCipherResponseJson
import com.bitwarden.network.model.UpdateCipherCollectionsJsonRequest
import com.bitwarden.network.model.UpdateCipherCollectionsResponseJson
import com.bitwarden.network.model.UpdateCipherResponseJson
import com.bitwarden.network.service.CiphersService
import java.io.File
import java.io.IOException
import java.time.Clock
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A [CiphersService] that stores every cipher in the [WebDavVaultDocument] kept on the user's
 * WebDAV server instead of talking to a Bitwarden server.
 *
 * Attachments and organization sharing are not supported by this backend and fail with an
 * [UnsupportedOperationException].
 */
@Suppress("TooManyFunctions", "LongMethod", "DEPRECATION")
@Singleton
class WebDavCiphersService @Inject constructor(
    private val clock: Clock,
    private val store: WebDavVaultStore,
) : CiphersService {

    override suspend fun archiveCipher(cipherId: String): Result<ArchiveCipherResponseJson> =
        mutateCipher(cipherId = cipherId) { cipher ->
            cipher.copy(archivedDate = clock.instant())
        }
            .map { cipher -> ArchiveCipherResponseJson.Success(cipher = cipher) }

    override suspend fun unarchiveCipher(cipherId: String): Result<UnarchiveCipherResponseJson> =
        mutateCipher(cipherId = cipherId) { cipher ->
            cipher.copy(archivedDate = null)
        }
            .map { cipher -> UnarchiveCipherResponseJson.Success(cipher = cipher) }

    override suspend fun createCipher(body: CipherJsonRequest): Result<CreateCipherResponseJson> {
        val cipher = body.toCipher(id = UUID.randomUUID().toString(), existing = null)
        return store
            .modify { document -> document.copy(ciphers = document.ciphers + cipher) }
            .map { CreateCipherResponseJson.Success(cipher = cipher) }
    }

    override suspend fun createCipherInOrganization(
        body: CreateCipherInOrganizationJsonRequest,
    ): Result<CreateCipherResponseJson> {
        val cipher = body.cipher.toCipher(
            id = UUID.randomUUID().toString(),
            existing = null,
            collectionIds = body.collectionIds,
        )
        return store
            .modify { document -> document.copy(ciphers = document.ciphers + cipher) }
            .map { CreateCipherResponseJson.Success(cipher = cipher) }
    }

    override suspend fun uploadAttachment(
        attachment: AttachmentJsonResponse.Success,
        encryptedFile: File,
    ): Result<SyncResponseJson.Cipher> = unsupported()

    override suspend fun createAttachment(
        cipherId: String,
        body: AttachmentJsonRequest,
    ): Result<AttachmentJsonResponse> = unsupported()

    override suspend fun updateCipher(
        cipherId: String,
        body: CipherJsonRequest,
    ): Result<UpdateCipherResponseJson> = store
        .modify { document ->
            document.copy(
                ciphers = document.ciphers.map { existing ->
                    if (existing.id == cipherId) {
                        body.toCipher(id = cipherId, existing = existing)
                    } else {
                        existing
                    }
                },
            )
        }
        .map { document ->
            document.ciphers
                .firstOrNull { it.id == cipherId }
                ?.let { UpdateCipherResponseJson.Success(cipher = it) }
                ?: UpdateCipherResponseJson.Invalid(
                    message = "The cipher does not exist on the WebDAV server.",
                    validationErrors = null,
                )
        }

    override suspend fun shareCipher(
        cipherId: String,
        body: ShareCipherJsonRequest,
    ): Result<SyncResponseJson.Cipher> = mutateCipher(cipherId = cipherId) { cipher ->
        cipher.copy(collectionIds = body.collectionIds)
    }

    override suspend fun bulkShareCiphers(
        body: BulkShareCiphersJsonRequest,
    ): Result<CipherMiniResponseJson> = unsupported()

    override suspend fun shareAttachment(
        cipherId: String,
        attachment: AttachmentInfo,
        organizationId: String,
        encryptedFile: File,
    ): Result<Unit> = unsupported()

    override suspend fun updateCipherCollections(
        cipherId: String,
        body: UpdateCipherCollectionsJsonRequest,
    ): Result<UpdateCipherCollectionsResponseJson> =
        mutateCipher(cipherId = cipherId) { cipher ->
            cipher.copy(collectionIds = body.collectionIds)
        }
            .map { cipher -> UpdateCipherCollectionsResponseJson(cipher = cipher) }

    override suspend fun hardDeleteCipher(cipherId: String): Result<Unit> = store
        .modify { document ->
            document.copy(ciphers = document.ciphers.filterNot { it.id == cipherId })
        }
        .map { Unit }

    override suspend fun softDeleteCipher(cipherId: String): Result<Unit> =
        mutateCipher(cipherId = cipherId) { cipher ->
            cipher.copy(deletedDate = clock.instant())
        }
            .map { Unit }

    override suspend fun deleteCipherAttachment(
        cipherId: String,
        attachmentId: String,
    ): Result<Unit> = unsupported()

    override suspend fun restoreCipher(cipherId: String): Result<SyncResponseJson.Cipher> =
        mutateCipher(cipherId = cipherId) { cipher -> cipher.copy(deletedDate = null) }

    override suspend fun getCipher(cipherId: String): Result<GetCipherResponse> = store
        .read()
        .map { document ->
            document.ciphers
                .firstOrNull { it.id == cipherId }
                ?.let { cipher -> GetCipherResponse.Success(cipher = cipher) }
                ?: GetCipherResponse.NotFound(
                    throwable = IOException("The cipher does not exist on the WebDAV server."),
                )
        }

    override suspend fun getCipherAttachment(
        cipherId: String,
        attachmentId: String,
    ): Result<SyncResponseJson.Cipher.Attachment> = unsupported()

    override suspend fun hasUnassignedCiphers(): Result<Boolean> = false.asSuccess()

    override suspend fun importCiphers(
        request: ImportCiphersJsonRequest,
    ): Result<ImportCiphersResponseJson> {
        val folderIds = request.folders.map { UUID.randomUUID().toString() }
        val folders = request.folders.mapIndexed { index, folder ->
            SyncResponseJson.Folder(
                revisionDate = clock.instant(),
                name = folder.name,
                id = folderIds[index],
            )
        }
        val foldersByCipherIndex = request.folderRelationships.associate { it.key to it.value }
        val ciphers = request.ciphers.mapIndexed { index, cipherRequest ->
            val folderId = foldersByCipherIndex[index]?.let { folderIds.getOrNull(it) }
            cipherRequest
                .copy(folderId = folderId)
                .toCipher(id = UUID.randomUUID().toString(), existing = null)
        }
        return store
            .modify { document ->
                document.copy(
                    folders = document.folders + folders,
                    ciphers = document.ciphers + ciphers,
                )
            }
            .map { ImportCiphersResponseJson.Success }
    }

    private suspend fun mutateCipher(
        cipherId: String,
        transform: (SyncResponseJson.Cipher) -> SyncResponseJson.Cipher,
    ): Result<SyncResponseJson.Cipher> = store
        .modify { document ->
            document.copy(
                ciphers = document.ciphers.map { cipher ->
                    if (cipher.id == cipherId) {
                        transform(cipher)
                    } else {
                        cipher
                    }
                },
            )
        }
        .flatMap { document ->
            document.ciphers
                .firstOrNull { it.id == cipherId }
                ?.asSuccess()
                ?: IOException("The cipher does not exist on the WebDAV server.").asFailure()
        }

    private fun CipherJsonRequest.toCipher(
        id: String,
        existing: SyncResponseJson.Cipher?,
        collectionIds: List<String>? = existing?.collectionIds,
    ): SyncResponseJson.Cipher {
        val now = clock.instant()
        return SyncResponseJson.Cipher(
            notes = notes,
            attachments = toAttachments(existing = existing),
            shouldOrganizationUseTotp = false,
            reprompt = reprompt,
            shouldEdit = true,
            passwordHistory = passwordHistory,
            permissions = existing?.permissions,
            revisionDate = now,
            type = type,
            creationDate = existing?.creationDate ?: now,
            folderId = folderId,
            organizationId = organizationId,
            deletedDate = existing?.deletedDate,
            collectionIds = collectionIds,
            name = name,
            id = id,
            fields = fields,
            shouldViewPassword = true,
            isFavorite = isFavorite,
            key = key,
            encryptedFor = encryptedFor,
            archivedDate = archivedDate,
            data = data,
            login = login,
            card = card,
            bankAccount = bankAccount,
            identity = identity,
            driversLicense = driversLicense,
            passport = passport,
            secureNote = secureNote,
            sshKey = sshKey,
        )
    }

    private fun CipherJsonRequest.toAttachments(
        existing: SyncResponseJson.Cipher?,
    ): List<SyncResponseJson.Cipher.Attachment>? = existing?.attachments
        ?: attachments?.map { (attachmentId, attachment) ->
            SyncResponseJson.Cipher.Attachment(
                fileName = attachment.fileName,
                size = 0,
                sizeName = attachment.fileSize,
                id = attachmentId,
                url = null,
                key = attachment.key,
            )
        }

    private fun <T> unsupported(): Result<T> = UnsupportedOperationException(
        "Attachments and organization sharing are not supported by the WebDAV vault backend.",
    )
        .asFailure()
}
