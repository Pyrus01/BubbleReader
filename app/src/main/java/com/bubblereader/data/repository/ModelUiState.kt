package com.bubblereader.data.repository

data class ModelUiState(
    val activeSource: ModelSource = ModelSource.CLASSICAL_CV,
    val activeFileSizeBytes: Long = 0L,
    val hasBundledAsset: Boolean = false,
    val hasCustomModel: Boolean = false,
    val downloadState: ModelDownloadState = ModelDownloadState.Idle
) {
    val isYoloActive: Boolean
        get() = activeSource == ModelSource.CUSTOM_FILE || activeSource == ModelSource.BUNDLED_ASSET

    val statusPillText: String
        get() = if (isYoloActive) {
            "AI Model: YOLOv8 Active"
        } else {
            "AI Model: On-Device CV (Tap to Upgrade)"
        }
}
