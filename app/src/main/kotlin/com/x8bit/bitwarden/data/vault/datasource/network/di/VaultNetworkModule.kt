package com.x8bit.bitwarden.data.vault.datasource.network.di

import com.bitwarden.network.BitwardenServiceClient
import com.bitwarden.network.service.CiphersService
import com.bitwarden.network.service.DownloadService
import com.bitwarden.network.service.FolderService
import com.bitwarden.network.service.SendsService
import com.bitwarden.network.service.SyncService
import com.x8bit.bitwarden.data.vault.datasource.webdav.WebDavCiphersService
import com.x8bit.bitwarden.data.vault.datasource.webdav.WebDavFolderService
import com.x8bit.bitwarden.data.vault.datasource.webdav.WebDavSyncService
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Provides network dependencies in the vault package.
 *
 * The ciphers, folders, and sync services are backed by the user's WebDAV server instead of a
 * Bitwarden server.
 */
@Module
@InstallIn(SingletonComponent::class)
object VaultNetworkModule {

    @Provides
    @Singleton
    fun provideCiphersService(
        webDavCiphersService: WebDavCiphersService,
    ): CiphersService = webDavCiphersService

    @Provides
    @Singleton
    fun providesFolderService(
        webDavFolderService: WebDavFolderService,
    ): FolderService = webDavFolderService

    @Provides
    @Singleton
    fun provideSendsService(
        bitwardenServiceClient: BitwardenServiceClient,
    ): SendsService = bitwardenServiceClient.sendsService

    @Provides
    @Singleton
    fun provideSyncService(
        webDavSyncService: WebDavSyncService,
    ): SyncService = webDavSyncService

    @Provides
    @Singleton
    fun provideDownloadService(
        bitwardenServiceClient: BitwardenServiceClient,
    ): DownloadService = bitwardenServiceClient.downloadService
}
