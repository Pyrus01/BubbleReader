package com.bubblereader.data.repository

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class ModelRepository(context: Context) {

    private val appContext: Context = context.applicationContext
    private val modelsDir: File = File(appContext.filesDir, "models").apply { mkdirs() }
    val customModelFile: File = File(modelsDir, MODEL_FILENAME)

    private val _uiState = MutableStateFlow(computeUiState())
    val uiState: StateFlow<ModelUiState> = _uiState.asStateFlow()

    fun resolveActiveTfliteModel(): ResolvedTfliteModel? {
        if (isValidTfliteFile(customModelFile)) {
            return ResolvedTfliteModel.FileModel(customModelFile)
        }
        if (hasValidBundledAsset()) {
            return ResolvedTfliteModel.AssetModel(MODEL_FILENAME)
        }
        return null
    }

    fun activeModelSignature(): String {
        return when (val resolved = resolveActiveTfliteModel()) {
            is ResolvedTfliteModel.FileModel -> {
                "file:${resolved.file.absolutePath}:${resolved.file.length()}:${resolved.file.lastModified()}"
            }
            is ResolvedTfliteModel.AssetModel -> "asset:${resolved.assetName}"
            null -> "cv"
        }
    }

    fun refreshState() {
        val current = _uiState.value
        _uiState.value = computeUiState(current.downloadState)
    }

    fun clearStatusMessage() {
        val current = _uiState.value
        if (current.downloadState is ModelDownloadState.Error ||
            current.downloadState is ModelDownloadState.Success
        ) {
            _uiState.value = current.copy(downloadState = ModelDownloadState.Idle)
        }
    }

    suspend fun importModelFromUri(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        val tmpFile = File(modelsDir, "bubble_detector.tflite.import.tmp")
        try {
            val inputStream = appContext.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(IOException("Unable to open selected file"))
            inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    input.copyTo(output, bufferSize = 32768)
                    output.fd.sync()
                }
            }
            if (!isValidTfliteFile(tmpFile)) {
                tmpFile.delete()
                _uiState.value = computeUiState(
                    ModelDownloadState.Error("Selected file is not a valid TensorFlow Lite (.tflite) model.")
                )
                return@withContext Result.failure(
                    IllegalArgumentException("Selected file is not a valid TensorFlow Lite (.tflite) model.")
                )
            }
            replaceCustomModelAtomically(tmpFile)
            _uiState.value = computeUiState(
                ModelDownloadState.Success("Custom YOLOv8 TFLite model imported.")
            )
            Result.success(Unit)
        } catch (t: Throwable) {
            tmpFile.delete()
            val msg = t.message ?: "Failed to import model file."
            _uiState.value = computeUiState(ModelDownloadState.Error(msg))
            Result.failure(t)
        }
    }

    suspend fun downloadModelFromUrl(rawUrl: String): Result<Unit> = withContext(Dispatchers.IO) {
        val trimmedUrl = rawUrl.trim()
        if (!trimmedUrl.startsWith("https://", ignoreCase = true)) {
            _uiState.value = computeUiState(ModelDownloadState.Error("URL must start with https://"))
            return@withContext Result.failure(IllegalArgumentException("URL must start with https://"))
        }

        val tmpFile = File(modelsDir, "bubble_detector.tflite.download.tmp")
        var connection: HttpURLConnection? = null
        _uiState.value = computeUiState(
            ModelDownloadState.Downloading(
                progress = null,
                downloadedBytes = 0L,
                totalBytes = -1L
            )
        )

        try {
            connection = openFollowingHttpsRedirects(trimmedUrl)
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw IOException("Server returned HTTP $responseCode")
            }

            val totalBytes = connection.contentLengthLong
            var downloadedBytes = 0L
            val buffer = ByteArray(32768)
            var lastEmitMs = 0L

            connection.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 80L) {
                            lastEmitMs = now
                            val progress = if (totalBytes > 0L) {
                                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                            } else {
                                null
                            }
                            _uiState.value = computeUiState(
                                ModelDownloadState.Downloading(
                                    progress = progress,
                                    downloadedBytes = downloadedBytes,
                                    totalBytes = totalBytes
                                )
                            )
                        }
                    }
                    output.fd.sync()
                }
            }

            if (!isValidTfliteFile(tmpFile)) {
                tmpFile.delete()
                throw IllegalArgumentException(
                    "Downloaded file is not a valid TensorFlow Lite (.tflite) flatbuffer."
                )
            }

            replaceCustomModelAtomically(tmpFile)
            _uiState.value = computeUiState(
                ModelDownloadState.Success("Model downloaded and activated.")
            )
            Result.success(Unit)
        } catch (t: Throwable) {
            tmpFile.delete()
            val message = t.message ?: "Model download failed."
            _uiState.value = computeUiState(ModelDownloadState.Error(message))
            Result.failure(t)
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun deleteCustomModel(): Boolean = withContext(Dispatchers.IO) {
        val deleted = if (customModelFile.exists()) customModelFile.delete() else false
        _uiState.value = computeUiState(
            if (deleted) {
                ModelDownloadState.Success("Custom model removed.")
            } else {
                ModelDownloadState.Idle
            }
        )
        deleted
    }

    private fun replaceCustomModelAtomically(tmpFile: File) {
        if (customModelFile.exists()) {
            customModelFile.delete()
        }
        if (!tmpFile.renameTo(customModelFile)) {
            tmpFile.copyTo(customModelFile, overwrite = true)
            tmpFile.delete()
        }
    }

    private fun openFollowingHttpsRedirects(startUrl: String): HttpURLConnection {
        var currentUrl = startUrl
        repeat(MAX_REDIRECTS) {
            val url = URL(currentUrl)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Redirected to non-HTTPS URL: $currentUrl")
            }
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "BubbleReader-Android/1.0")
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect ($code) missing Location header")
                }
                currentUrl = URL(url, location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects while downloading model")
    }

    private fun computeUiState(downloadState: ModelDownloadState = ModelDownloadState.Idle): ModelUiState {
        val hasCustom = isValidTfliteFile(customModelFile)
        val hasAsset = hasValidBundledAsset()
        val source = when {
            hasCustom -> ModelSource.CUSTOM_FILE
            hasAsset -> ModelSource.BUNDLED_ASSET
            else -> ModelSource.CLASSICAL_CV
        }
        val sizeBytes = when (source) {
            ModelSource.CUSTOM_FILE -> customModelFile.length()
            ModelSource.BUNDLED_ASSET -> getBundledAssetSize()
            ModelSource.CLASSICAL_CV -> 0L
        }
        return ModelUiState(
            activeSource = source,
            activeFileSizeBytes = sizeBytes,
            hasBundledAsset = hasAsset,
            hasCustomModel = hasCustom,
            downloadState = downloadState
        )
    }

    private fun hasValidBundledAsset(): Boolean {
        return try {
            appContext.assets.open(MODEL_FILENAME).use { stream ->
                val header = ByteArray(8)
                val read = stream.read(header)
                read == 8 && hasTfliteMagic(header)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun getBundledAssetSize(): Long {
        return try {
            appContext.assets.openFd(MODEL_FILENAME).use { afd ->
                afd.length
            }
        } catch (_: Throwable) {
            try {
                appContext.assets.open(MODEL_FILENAME).use { stream ->
                    stream.available().toLong()
                }
            } catch (_: Throwable) {
                0L
            }
        }
    }

    private fun isValidTfliteFile(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 16L) {
            return false
        }
        return try {
            FileInputStream(file).use { fis ->
                val header = ByteArray(8)
                val read = fis.read(header)
                read == 8 && hasTfliteMagic(header)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasTfliteMagic(header: ByteArray): Boolean {
        return header.size >= 8 &&
            header[4] == 'T'.code.toByte() &&
            header[5] == 'F'.code.toByte() &&
            header[6] == 'L'.code.toByte() &&
            header[7] == '3'.code.toByte()
    }

    companion object {
        const val MODEL_FILENAME = "bubble_detector.tflite"
        const val DEFAULT_DOWNLOAD_URL = ""
        private const val MAX_REDIRECTS = 6
    }
}
