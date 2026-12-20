package com.bubblereader.data.repository

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class ModelRepository(context: Context) {

    private val appContext: Context = context.applicationContext
    private val modelsDir: File = File(appContext.filesDir, "models")
    val customModelFile: File = File(modelsDir, MODEL_FILENAME)

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(ModelUiState())
    val uiState: StateFlow<ModelUiState> = _uiState.asStateFlow()

    init {
        refreshState()
    }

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
        ioScope.launch {
            modelOpMutex.withLock {
                val computed = computeUiState(_uiState.value.downloadState)
                _uiState.update { current ->
                    computed.copy(downloadState = current.downloadState)
                }
            }
        }
    }

    fun clearStatusMessage() {
        _uiState.update { current ->
            if (current.downloadState is ModelDownloadState.Error ||
                current.downloadState is ModelDownloadState.Success
            ) {
                current.copy(downloadState = ModelDownloadState.Idle)
            } else {
                current
            }
        }
    }

    suspend fun importModelFromUri(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        modelOpMutex.withLock {
            _uiState.value = computeUiState(
                ModelDownloadState.Downloading(
                    progress = null,
                    downloadedBytes = 0L,
                    totalBytes = -1L
                )
            )
            var tmpFile: File? = null
            try {
                ensureModelsDir()
                val tempFile = File.createTempFile("bubble_detector_", ".tmp", modelsDir)
                tmpFile = tempFile
                val inputStream = appContext.contentResolver.openInputStream(uri)
                    ?: throw IOException("Unable to open selected file")

                var copiedBytes = 0L
                val buffer = ByteArray(32768)
                inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            copiedBytes += read
                            if (copiedBytes > MAX_MODEL_BYTES) {
                                throw IOException(
                                    "Selected file exceeds the maximum allowed size (${MAX_MODEL_BYTES / (1024L * 1024L)} MB)."
                                )
                            }
                            output.write(buffer, 0, read)
                        }
                        output.fd.sync()
                    }
                }

                currentCoroutineContext().ensureActive()
                validateTfliteModelFile(tempFile)
                replaceCustomModelAtomically(tempFile)
                _uiState.value = computeUiState(
                    ModelDownloadState.Success("Custom YOLOv8 TFLite model imported.")
                )
                Result.success(Unit)
            } catch (ce: CancellationException) {
                tmpFile?.delete()
                _uiState.value = computeUiState(ModelDownloadState.Idle)
                throw ce
            } catch (t: Throwable) {
                tmpFile?.delete()
                val msg = t.message ?: "Failed to import model file."
                _uiState.value = computeUiState(ModelDownloadState.Error(msg))
                Result.failure(t)
            }
        }
    }

    suspend fun downloadModelFromUrl(rawUrl: String): Result<Unit> = withContext(Dispatchers.IO) {
        modelOpMutex.withLock {
            val trimmedUrl = rawUrl.trim()
            if (!trimmedUrl.startsWith("https://", ignoreCase = true)) {
                val msg = "URL must start with https://"
                _uiState.value = computeUiState(ModelDownloadState.Error(msg))
                return@withLock Result.failure(IllegalArgumentException(msg))
            }
            val parsedUrl = runCatching { URL(trimmedUrl) }.getOrNull()
            if (parsedUrl == null ||
                !parsedUrl.protocol.equals("https", ignoreCase = true) ||
                parsedUrl.host.isNullOrBlank()
            ) {
                val msg = "Please enter a valid https:// URL."
                _uiState.value = computeUiState(ModelDownloadState.Error(msg))
                return@withLock Result.failure(IllegalArgumentException(msg))
            }

            var tmpFile: File? = null
            var connection: HttpURLConnection? = null
            _uiState.value = computeUiState(
                ModelDownloadState.Downloading(
                    progress = null,
                    downloadedBytes = 0L,
                    totalBytes = -1L
                )
            )

            try {
                ensureModelsDir()
                val tempFile = File.createTempFile("bubble_detector_", ".tmp", modelsDir)
                tmpFile = tempFile
                val conn = openFollowingHttpsRedirects(trimmedUrl)
                connection = conn
                val responseCode = conn.responseCode
                if (responseCode !in 200..299) {
                    throw IOException("Server returned HTTP $responseCode")
                }

                val totalBytes = conn.contentLengthLong
                if (totalBytes > MAX_MODEL_BYTES) {
                    throw IOException(
                        "Model file exceeds the maximum allowed size (${MAX_MODEL_BYTES / (1024L * 1024L)} MB)."
                    )
                }

                var downloadedBytes = 0L
                val buffer = ByteArray(32768)
                var lastEmitMs = 0L

                conn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            downloadedBytes += read
                            if (downloadedBytes > MAX_MODEL_BYTES) {
                                throw IOException(
                                    "Model file exceeds the maximum allowed size (${MAX_MODEL_BYTES / (1024L * 1024L)} MB)."
                                )
                            }
                            output.write(buffer, 0, read)
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 80L) {
                                lastEmitMs = now
                                val progress = if (totalBytes > 0L) {
                                    (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                } else {
                                    null
                                }
                                _uiState.update { current ->
                                    current.copy(
                                        downloadState = ModelDownloadState.Downloading(
                                            progress = progress,
                                            downloadedBytes = downloadedBytes,
                                            totalBytes = totalBytes
                                        )
                                    )
                                }
                            }
                        }
                        output.fd.sync()
                    }
                }

                if (totalBytes > 0L && downloadedBytes != totalBytes) {
                    throw IOException(
                        "Download incomplete ($downloadedBytes of $totalBytes bytes received)."
                    )
                }

                currentCoroutineContext().ensureActive()
                validateTfliteModelFile(tempFile)
                replaceCustomModelAtomically(tempFile)
                _uiState.value = computeUiState(
                    ModelDownloadState.Success("Model downloaded and activated.")
                )
                Result.success(Unit)
            } catch (ce: CancellationException) {
                tmpFile?.delete()
                _uiState.value = computeUiState(ModelDownloadState.Idle)
                throw ce
            } catch (t: Throwable) {
                tmpFile?.delete()
                val message = t.message ?: "Model download failed."
                _uiState.value = computeUiState(ModelDownloadState.Error(message))
                Result.failure(t)
            } finally {
                connection?.disconnect()
            }
        }
    }

    suspend fun deleteCustomModel(): Boolean = withContext(Dispatchers.IO) {
        modelOpMutex.withLock {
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
    }

    private fun ensureModelsDir() {
        if (!modelsDir.exists() && !modelsDir.mkdirs() && !modelsDir.isDirectory) {
            throw IOException("Unable to create models directory: ${modelsDir.absolutePath}")
        }
    }

    private fun replaceCustomModelAtomically(tmpFile: File) {
        ensureModelsDir()
        val sourcePath = tmpFile.toPath()
        val targetPath = customModelFile.toPath()
        try {
            Files.move(
                sourcePath,
                targetPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Fall through to standard replace move on filesystems without atomic move support
        } catch (_: UnsupportedOperationException) {
            // Fall through to standard replace move
        }
        try {
            Files.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            return
        } catch (moveError: IOException) {
            if (!tmpFile.renameTo(customModelFile)) {
                throw IOException("Failed to atomically replace custom model file.", moveError)
            }
        }
    }

    private fun openFollowingHttpsRedirects(startUrl: String): HttpURLConnection {
        var currentUrl = startUrl
        for (hop in 0..MAX_REDIRECTS) {
            val url = URL(currentUrl)
            if (!url.protocol.equals("https", ignoreCase = true) || url.host.isNullOrBlank()) {
                throw SecurityException("Redirected to non-HTTPS URL: $currentUrl")
            }
            val conn = (url.openConnection() as? HttpURLConnection)
                ?: throw IOException("Unsupported URL connection for $currentUrl")
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "BubbleReader-Android/1.0")
            val code = try {
                conn.responseCode
            } catch (t: Throwable) {
                runCatching { conn.disconnect() }
                throw t
            }
            if (code in REDIRECT_STATUS_CODES) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (hop == MAX_REDIRECTS) {
                    throw IOException("Too many redirects while downloading model")
                }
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
                readFully(stream, header) && hasTfliteMagic(header)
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
                readFully(fis, header) && hasTfliteMagic(header)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun validateTfliteModelFile(file: File) {
        if (!isValidTfliteFile(file)) {
            throw IllegalArgumentException(
                "File is not a valid TensorFlow Lite (.tflite) model."
            )
        }
        val options = Interpreter.Options().apply {
            setNumThreads(1)
            setUseXNNPACK(false)
        }
        var interpreter: Interpreter? = null
        try {
            interpreter = Interpreter(file, options)
            if (interpreter.inputTensorCount < 1 || interpreter.outputTensorCount < 1) {
                throw IllegalArgumentException(
                    "Model must have at least one input and one output tensor."
                )
            }
            val inputShape = interpreter.getInputTensor(0).shape()
            val isSquareNhwc = inputShape.size == 4 &&
                inputShape[0] == 1 &&
                inputShape[1] > 0 &&
                inputShape[1] == inputShape[2] &&
                inputShape[3] == 3
            if (!isSquareNhwc) {
                throw IllegalArgumentException(
                    "Unsupported model input shape ${inputShape.contentToString()}; expected [1, size, size, 3]."
                )
            }
            val outputShape = interpreter.getOutputTensor(0).shape()
            if (outputShape.size < 2 || outputShape.any { it <= 0 }) {
                throw IllegalArgumentException(
                    "Unsupported model output shape ${outputShape.contentToString()}; expected rank >= 2."
                )
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (t: Throwable) {
            throw IllegalArgumentException(
                "Model file failed TensorFlow Lite validation: ${t.message ?: t::class.java.simpleName}",
                t
            )
        } finally {
            runCatching { interpreter?.close() }
        }
    }

    private fun readFully(stream: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = stream.read(buffer, offset, buffer.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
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
        private const val MAX_MODEL_BYTES = 256L * 1024L * 1024L
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val modelOpMutex = Mutex()
    }
}
