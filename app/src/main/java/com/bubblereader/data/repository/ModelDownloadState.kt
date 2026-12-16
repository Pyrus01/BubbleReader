package com.bubblereader.data.repository

sealed interface ModelDownloadState {
    data object Idle : ModelDownloadState

    data class Downloading(
        val progress: Float?,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : ModelDownloadState

    data class Error(val message: String) : ModelDownloadState

    data class Success(val message: String) : ModelDownloadState
}
