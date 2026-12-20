package com.bubblereader.detection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.bubblereader.data.repository.ResolvedTfliteModel
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.roundToInt

class TfliteBubbleDetector private constructor(
    private val modelBuffer: MappedByteBuffer,
    private var interpreter: Interpreter,
    private var gpuDelegate: GpuDelegate?,
    @Volatile private var usingGpu: Boolean,
) : BubbleDetector {

    private val inputSize: Int
    private val inputDataType: DataType
    private val inputQuantScale: Float
    private val inputQuantZeroPoint: Int
    private val outputShape: IntArray
    private val outputDim1: Int
    private val outputDim2: Int
    private val outputDataType: DataType
    private val outputQuantScale: Float
    private val outputQuantZeroPoint: Int

    private val letterboxBitmap: Bitmap
    private val letterboxCanvas: Canvas
    private val letterboxPaint: Paint
    private val pixelBuffer: IntArray
    private val inputByteBuffer: ByteBuffer

    private val outputElementCount: Int
    private val outputByteBuffer: ByteBuffer
    private val outputFloatArray: FloatArray

    @Volatile
    private var closed = false

    init {
        val inTensor = interpreter.getInputTensor(0)
        val inShape = inTensor.shape()
        require(inShape.size == 4 && inShape[1] > 0 && inShape[1] == inShape[2] && inShape[3] == 3) {
            "Expected 4D square NHWC input tensor [N, S, S, 3], got ${inShape.contentToString()}"
        }
        inputSize = inShape[1]
        inputDataType = inTensor.dataType()
        require(
            inputDataType == DataType.FLOAT32 ||
                inputDataType == DataType.UINT8 ||
                inputDataType == DataType.INT8,
        ) {
            "Unsupported TFLite input tensor data type: $inputDataType"
        }
        val inQuant = inTensor.quantizationParams()
        inputQuantScale = inQuant.scale
        inputQuantZeroPoint = inQuant.zeroPoint

        val outTensor = interpreter.getOutputTensor(0)
        outputShape = outTensor.shape()
        require(outputShape.size == 2 || outputShape.size == 3) {
            "Expected rank 2 or 3 output tensor, got ${outputShape.contentToString()}"
        }
        outputDim1 = if (outputShape.size == 2) outputShape[0] else outputShape[1]
        outputDim2 = if (outputShape.size == 2) outputShape[1] else outputShape[2]
        require(outputDim1 > 0 && outputDim2 > 0) {
            "Invalid output tensor dimensions: ${outputShape.contentToString()}"
        }
        outputDataType = outTensor.dataType()
        require(
            outputDataType == DataType.FLOAT32 ||
                outputDataType == DataType.UINT8 ||
                outputDataType == DataType.INT8,
        ) {
            "Unsupported TFLite output tensor data type: $outputDataType"
        }
        val outQuant = outTensor.quantizationParams()
        outputQuantScale = outQuant.scale
        outputQuantZeroPoint = outQuant.zeroPoint

        val totalOutputElements = outputShape.fold(1L) { acc, dim ->
            require(dim > 0) { "Invalid TFLite output tensor shape: ${outputShape.contentToString()}" }
            Math.multiplyExact(acc, dim.toLong())
        }
        val outputByteSize = Math.multiplyExact(totalOutputElements, outputDataType.byteSize().toLong())
        require(outputByteSize <= Int.MAX_VALUE) {
            "TFLite output tensor too large: $outputByteSize bytes"
        }
        outputElementCount = totalOutputElements.toInt()

        inputByteBuffer = allocateInputBuffer(inputSize, inputDataType)
        outputByteBuffer = ByteBuffer.allocateDirect(outputByteSize.toInt()).order(ByteOrder.nativeOrder())
        outputFloatArray = FloatArray(outputElementCount)
        pixelBuffer = IntArray(Math.multiplyExact(inputSize, inputSize))
        letterboxBitmap = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        letterboxCanvas = Canvas(letterboxBitmap)
        letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    }

    override val engineName: String
        get() = if (usingGpu) "YOLOv8 TFLite (GPU)" else "YOLOv8 TFLite (XNNPACK CPU)"

    @Synchronized
    override fun detect(bitmap: Bitmap): List<DetectedBubble> {
        if (closed || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return emptyList()
        }

        val spec = LetterboxTransform.compute(bitmap.width, bitmap.height, inputSize)
        letterboxCanvas.drawColor(LETTERBOX_GRAY_COLOR)
        val dstRect = RectF(
            spec.padX,
            spec.padY,
            spec.padX + spec.scaledWidth,
            spec.padY + spec.scaledHeight,
        )
        letterboxCanvas.drawBitmap(bitmap, null, dstRect, letterboxPaint)
        letterboxBitmap.getPixels(pixelBuffer, 0, inputSize, 0, 0, inputSize, inputSize)
        fillInputBuffer(
            pixels = pixelBuffer,
            buffer = inputByteBuffer,
            dataType = inputDataType,
            quantScale = inputQuantScale,
            quantZeroPoint = inputQuantZeroPoint,
        )

        runWithFallback(outputByteBuffer)
        decodeOutputBuffer()

        return YoloOutputParser.parse(outputFloatArray, outputDim1, outputDim2, spec)
    }

    private fun decodeOutputBuffer() {
        outputByteBuffer.rewind()
        when (outputDataType) {
            DataType.FLOAT32 -> {
                outputByteBuffer.asFloatBuffer().get(outputFloatArray)
            }
            DataType.UINT8 -> {
                val scale = outputQuantScale
                val zp = outputQuantZeroPoint
                if (scale > 0f && scale.isFinite()) {
                    for (i in 0 until outputElementCount) {
                        val unsigned = outputByteBuffer.get(i).toInt() and 0xFF
                        outputFloatArray[i] = (unsigned - zp) * scale
                    }
                } else {
                    for (i in 0 until outputElementCount) {
                        outputFloatArray[i] = (outputByteBuffer.get(i).toInt() and 0xFF).toFloat()
                    }
                }
            }
            DataType.INT8 -> {
                val scale = outputQuantScale
                val zp = outputQuantZeroPoint
                if (scale > 0f && scale.isFinite()) {
                    for (i in 0 until outputElementCount) {
                        val signed = outputByteBuffer.get(i).toInt()
                        outputFloatArray[i] = (signed - zp) * scale
                    }
                } else {
                    for (i in 0 until outputElementCount) {
                        outputFloatArray[i] = outputByteBuffer.get(i).toInt().toFloat()
                    }
                }
            }
            else -> {
                throw IllegalArgumentException("Unsupported TFLite output tensor data type: $outputDataType")
            }
        }
    }

    private fun runWithFallback(outBuffer: ByteBuffer) {
        try {
            inputByteBuffer.rewind()
            outBuffer.clear()
            interpreter.run(inputByteBuffer, outBuffer)
        } catch (t: Throwable) {
            if (usingGpu) {
                fallbackToCpu()
                inputByteBuffer.rewind()
                outBuffer.clear()
                interpreter.run(inputByteBuffer, outBuffer)
            } else {
                throw t
            }
        }
    }

    private fun fallbackToCpu() {
        runCatching { interpreter.close() }
        runCatching { gpuDelegate?.close() }
        gpuDelegate = null
        usingGpu = false
        modelBuffer.rewind()
        try {
            interpreter = createCpuInterpreter(modelBuffer)
        } catch (t: Throwable) {
            closed = true
            throw t
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        runCatching { interpreter.close() }
        runCatching { gpuDelegate?.close() }
        gpuDelegate = null
        if (!letterboxBitmap.isRecycled) {
            letterboxBitmap.recycle()
        }
    }

    companion object {
        private val LETTERBOX_GRAY_COLOR = Color.rgb(114, 114, 114)
        private const val CPU_THREADS = 4

        fun create(context: Context, modelSource: ResolvedTfliteModel): TfliteBubbleDetector {
            val mappedBuffer = when (modelSource) {
                is ResolvedTfliteModel.FileModel -> mapFile(modelSource.file)
                is ResolvedTfliteModel.AssetModel -> mapAsset(context, modelSource.assetName)
            }

            var delegate: GpuDelegate? = null
            var usingGpu = false
            var gpuInterpreter: Interpreter? = null

            try {
                CompatibilityList().use { compat ->
                    if (compat.isDelegateSupportedOnThisDevice) {
                        val createdDelegate = GpuDelegate(compat.bestOptionsForThisDevice)
                        delegate = createdDelegate
                        val options = Interpreter.Options().apply {
                            addDelegate(createdDelegate)
                            setNumThreads(CPU_THREADS)
                        }
                        gpuInterpreter = Interpreter(mappedBuffer, options)
                        usingGpu = true
                    }
                }
            } catch (_: Throwable) {
                runCatching { gpuInterpreter?.close() }
                runCatching { delegate?.close() }
                gpuInterpreter = null
                delegate = null
                usingGpu = false
                mappedBuffer.rewind()
            }

            val activeInterpreter = gpuInterpreter ?: createCpuInterpreter(mappedBuffer)

            return try {
                TfliteBubbleDetector(mappedBuffer, activeInterpreter, delegate, usingGpu)
            } catch (t: Throwable) {
                runCatching { activeInterpreter.close() }
                runCatching { delegate?.close() }
                throw t
            }
        }

        private fun createCpuInterpreter(buffer: MappedByteBuffer): Interpreter {
            val options = Interpreter.Options().apply {
                setNumThreads(CPU_THREADS)
                setUseXNNPACK(true)
            }
            return Interpreter(buffer, options)
        }

        private fun mapFile(file: File): MappedByteBuffer {
            return FileInputStream(file).use { fis ->
                val channel = fis.channel
                channel.map(FileChannel.MapMode.READ_ONLY, 0L, channel.size())
            }
        }

        private fun mapAsset(context: Context, assetName: String): MappedByteBuffer {
            return try {
                context.assets.openFd(assetName).use { afd ->
                    FileInputStream(afd.fileDescriptor).use { fis ->
                        fis.channel.map(
                            FileChannel.MapMode.READ_ONLY,
                            afd.startOffset,
                            afd.declaredLength,
                        )
                    }
                }
            } catch (_: Throwable) {
                val cached = File(context.cacheDir, "mapped_${assetName.replace('/', '_')}")
                context.assets.open(assetName).use { input ->
                    FileOutputStream(cached).use { output ->
                        input.copyTo(output, bufferSize = 32768)
                    }
                }
                mapFile(cached)
            }
        }

        private fun allocateInputBuffer(inputSize: Int, dataType: DataType): ByteBuffer {
            val totalBytes = Math.multiplyExact(
                Math.multiplyExact(inputSize.toLong(), inputSize.toLong()),
                Math.multiplyExact(3L, dataType.byteSize().toLong()),
            )
            require(totalBytes <= Int.MAX_VALUE) {
                "TFLite input tensor too large: $totalBytes bytes"
            }
            return ByteBuffer.allocateDirect(totalBytes.toInt())
                .order(ByteOrder.nativeOrder())
        }

        private fun fillInputBuffer(
            pixels: IntArray,
            buffer: ByteBuffer,
            dataType: DataType,
            quantScale: Float,
            quantZeroPoint: Int,
        ) {
            buffer.clear()
            when (dataType) {
                DataType.FLOAT32 -> {
                    for (pixel in pixels) {
                        buffer.putFloat(((pixel ushr 16) and 0xFF) / 255f)
                        buffer.putFloat(((pixel ushr 8) and 0xFF) / 255f)
                        buffer.putFloat((pixel and 0xFF) / 255f)
                    }
                }
                DataType.UINT8 -> {
                    if (quantScale > 0f && quantScale.isFinite()) {
                        val lut = ByteArray(256) { c ->
                            (((c / 255f) / quantScale) + quantZeroPoint)
                                .roundToInt()
                                .coerceIn(0, 255)
                                .toByte()
                        }
                        for (pixel in pixels) {
                            buffer.put(lut[(pixel ushr 16) and 0xFF])
                            buffer.put(lut[(pixel ushr 8) and 0xFF])
                            buffer.put(lut[pixel and 0xFF])
                        }
                    } else {
                        for (pixel in pixels) {
                            buffer.put(((pixel ushr 16) and 0xFF).toByte())
                            buffer.put(((pixel ushr 8) and 0xFF).toByte())
                            buffer.put((pixel and 0xFF).toByte())
                        }
                    }
                }
                DataType.INT8 -> {
                    if (quantScale > 0f && quantScale.isFinite()) {
                        val lut = ByteArray(256) { c ->
                            (((c / 255f) / quantScale) + quantZeroPoint)
                                .roundToInt()
                                .coerceIn(-128, 127)
                                .toByte()
                        }
                        for (pixel in pixels) {
                            buffer.put(lut[(pixel ushr 16) and 0xFF])
                            buffer.put(lut[(pixel ushr 8) and 0xFF])
                            buffer.put(lut[pixel and 0xFF])
                        }
                    } else {
                        for (pixel in pixels) {
                            buffer.put((((pixel ushr 16) and 0xFF) - 128).toByte())
                            buffer.put((((pixel ushr 8) and 0xFF) - 128).toByte())
                            buffer.put(((pixel and 0xFF) - 128).toByte())
                        }
                    }
                }
                else -> {
                    throw IllegalArgumentException("Unsupported TFLite input tensor data type: $dataType")
                }
            }
            buffer.rewind()
        }
    }
}
