package com.x8bit.bitwarden.data.vault.datasource.webdav

import com.bitwarden.core.data.util.asFailure
import com.bitwarden.core.data.util.asSuccess
import com.bitwarden.core.data.util.flatMap
import com.bitwarden.network.model.FolderJsonRequest
import com.bitwarden.network.model.SyncResponseJson
import com.bitwarden.network.model.UpdateFolderResponseJson
import com.bitwarden.network.service.FolderService
import java.io.IOException
import java.time.Clock
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A [FolderService] that stores folders in the [WebDavVaultDocument] kept on the user's WebDAV
 * server.
 */
@Singleton
class WebDavFolderService @Inject constructor(
    private val clock: Clock,
    private val store: WebDavVaultStore,
) : FolderService {

    override suspend fun createFolder(body: FolderJsonRequest): Result<SyncResponseJson.Folder> {
        val folder = SyncResponseJson.Folder(
            revisionDate = clock.instant(),
            name = body.name,
            id = UUID.randomUUID().toString(),
        )
        return store
            .modify { document -> document.copy(folders = document.folders + folder) }
            .map { folder }
    }

    override suspend fun updateFolder(
        folderId: String,
        body: FolderJsonRequest,
    ): Result<UpdateFolderResponseJson> = store
        .modify { document ->
            document.copy(
                folders = document.folders.map { folder ->
                    if (folder.id == folderId) {
                        folder.copy(name = body.name, revisionDate = clock.instant())
                    } else {
                        folder
                    }
                },
            )
        }
        .map { document ->
            document.folders
                .firstOrNull { it.id == folderId }
                ?.let { UpdateFolderResponseJson.Success(folder = it) }
                ?: UpdateFolderResponseJson.Invalid(
                    message = "The folder does not exist on the WebDAV server.",
                    validationErrors = null,
                )
        }

    override suspend fun deleteFolder(folderId: String): Result<Unit> = store
        .modify { document ->
            document.copy(folders = document.folders.filterNot { it.id == folderId })
        }
        .map { Unit }

    override suspend fun getFolder(folderId: String): Result<SyncResponseJson.Folder> = store
        .read()
        .flatMap { document ->
            document.folders
                .firstOrNull { it.id == folderId }
                ?.asSuccess()
                ?: IOException("The folder does not exist on the WebDAV server.").asFailure()
        }
}
