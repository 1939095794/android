package com.x8bit.bitwarden.data.platform.manager.update

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Immutable snapshot of the background APK download state.
 *
 * @property isDownloading whether a download is currently in progress.
 * @property progress latest reported progress, or `null` before the first bytes arrive.
 * @property result terminal result of the last download, or `null` if none finished yet.
 */
data class UpdateDownloadState(
    val isDownloading: Boolean = false,
    val progress: DownloadProgress? = null,
    val result: UpdateInstallResult? = null,
)

/**
 * Process-wide singleton that bridges the foreground download worker (and the in-process
 * [UpdateManager]) to the UI. State is exposed as a single [StateFlow] so the Settings screen can
 * observe progress, the downloading flag and the terminal result without holding a reference to
 * the Worker.
 */
@Singleton
class UpdateProgressManager @Inject constructor() {
    private val mutableStateFlow = MutableStateFlow(UpdateDownloadState())

    /** Current download state. */
    val stateFlow: StateFlow<UpdateDownloadState> = mutableStateFlow.asStateFlow()

    /** Marks a download as started, clearing any previous result. */
    fun markStarted() {
        mutableStateFlow.value = UpdateDownloadState(isDownloading = true)
    }

    /** Publishes a new [progress] snapshot while a download is running. */
    fun updateProgress(progress: DownloadProgress) {
        mutableStateFlow.update { state ->
            if (state.isDownloading) state.copy(progress = progress) else state
        }
    }

    /** Marks the download as finished with [result]. */
    fun markFinished(result: UpdateInstallResult) {
        mutableStateFlow.value = UpdateDownloadState(result = result)
    }

    /** Clears the terminal result once the UI has consumed it. */
    fun consumeResult() {
        mutableStateFlow.value = UpdateDownloadState()
    }
}
