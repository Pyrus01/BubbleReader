package com.bubblereader.worker

import android.net.Uri

data class PendingComicImport(
    val uri: Uri,
    val suggestedTitle: String,
    val format: String,
)
