package com.bubblereader.data.repository

import java.io.File

sealed class ResolvedTfliteModel {
    data class FileModel(val file: File) : ResolvedTfliteModel()
    data class AssetModel(val assetName: String) : ResolvedTfliteModel()
}
