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
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

class TfliteBubbleDetector private constructor(
    private val modelBuffer: MappedByteBuffer,
    private var interpreter: Interpreter,
    private var gpuDelegate: GpuDelegate?,
    private var usingGpu: Boolean,
) : BubbleDetector {

    private val inputSize: Int
    private val inputDataType: DataType
    private val outputShape: IntArray
    private val outputDataType: DataType

    private val letterboxBitmap: Bitmap
    private val letterboxCanvas: Canvas
    private val letterboxPaint: Paint
    private val pixelBuffer: IntArray
    private val inputByteBuffer: ByteBuffer

    private val outputElementCount: Int
    private val outputFloatByteBuffer: ByteBuffer?
    private val outputFloatArray: FloatArray?

    init {
        val inTensor = interpreter.getInputTensor(0)
        val inShape = inTensor.shape()
        inputSize = if (inShape.size >= 3 && inShape[1] > 0) inShape[1] else LetterboxTransform.DEFAULT_MODEL_SIZE
        inputDataType = inTensor.dataType()

        val outTensor = interpreter.getOutputTensor(0)
        outputShape = outTensor.shape()
        outputDataType = outTensor.dataType()

        letterboxBitmap = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        letterboxCanvas = Canvas(letterboxBitmap)
        letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        pixelBuffer = IntArray(inputSize * inputSize)
        inputByteBuffer = allocateInputBuffer(inputSize, inputDataType)

        outputElementCount = outputShape.fold(1) { acc, dim -> acc * dim.coerceAtLeast(1) }
        outputFloatByteBuffer = if (outputDataType == DataType.FLOAT32) {
            ByteBuffer.allocateDirect(outputElementCount * 4).order(ByteOrder.nativeOrder())
        } else {
            null
        }
        outputFloatArray = if (outputDataType == DataType.FLOAT32) FloatArray(outputElementCount) else null
    }

    override val engineName: String
        get() = if (usingGpu) "YOLOv8 TFLite (GPU)" else "YOLOv8 TFLite (XNNPACK CPU)"

    @Synchronized
    override fun detect(bitmap: Bitmap): List<DetectedBubble> {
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
        fillInputBuffer(pixelBuffer, inputByteBuffer, inputDataType)

        val flatOutput = if (outputFloatByteBuffer != null && outputFloatArray != null) {
            runWithFallback(outputFloatByteBuffer)
            outputFloatByteBuffer.rewind()
            outputFloatByteBuffer.asFloatBuffer().get(outputFloatArray)
            outputFloatArray
        } else {
            val tensorBuffer = TensorBuffer.createFixedSize(outputShape, outputDataType)
            runWithFallback(tensorBuffer.buffer)
            tensorBuffer.floatArray
        }

        val dim1 = outputShape.getOrElse(1) { 0 }
        val dim2 = outputShape.getOrElse(2) { 0 }
        return YoloOutputParser.parse(flatOutput, dim1, dim2, spec)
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
        interpreter = createCpuInterpreter(modelBuffer)
    }

    override fun close() {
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
            val interpreter = try {
                val compat = CompatibilityList()
                if (compat.isDelegateSupportedOnThisDevice) {
                    val gpuDelegate = GpuDelegate(compat.bestOptionsForThisDevice)
                    delegate = gpuDelegate
                    val options = Interpreter.Options().apply {
                        addDelegate(gpuDelegate)
                        setNumThreads(CPU_THREADS)
                    }
                    usingGpu = true
                    Interpreter(mappedBuffer, options)
                } else {
                    createCpuInterpreter(mappedBuffer)
                }
            } catch (_: Throwable) {
                runCatching { delegate?.close() }
                mappedBuffer.rewind()
                delegate = null
                usingGpu = false
                createCpuInterpreter(mappedBuffer)
            }

            return TfliteBubbleDetector(mappedBuffer, interpreter, delegate, usingGpu)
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
                val cached = File(context.cacheDir, "mapped_$assetName")
                context.assets.open(assetName).use { input ->
                    FileOutputStream(cached).use { output ->
                        input.copyTo(output, bufferSize = 32768)
                    }
                }
                mapFile(cached)
            }
        }

        private fun allocateInputBuffer(inputSize: Int, dataType: DataType): ByteBuffer {
            val elementBytes = when (dataType) {
                DataType.UINT8, DataType.INT8 -> 1
                else -> 4
            }
            return ByteBuffer.allocateDirect(inputSize * inputSize * 3 * elementBytes)
                .order(ByteOrder.nativeOrder())
        }

        private fun fillInputBuffer(pixels: IntArray, buffer: ByteBuffer, dataType: DataType) {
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
                    for (pixel in pixels) {
                        buffer.put(((pixel ushr 16) and 0xFF).toByte())
                        buffer.put(((pixel ushr 8) and 0xFF).toByte())
                        buffer.put((pixel and 0xFF).toByte())
                    }
                }
                DataType.INT8 -> {
                    for (pixel in pixels) {
                        buffer.put((((pixel ushr 16) and 0xFF) - 128).toByte())
                        buffer.put((((pixel ushr 8) and 0xFF) - 128).toByte())
                        buffer.put(((pixel and 0xFF) - 128).toByte())
                    }
                }
                else -> {
                    for (pixel in pixels) {
                        buffer.putFloat(((pixel ushr 16) and 0xFF) / 255f)
                        buffer.putFloat(((pixel ushr 8) and 0xFF) / 255f)
                        buffer.putFloat((pixel and 0xFF) / 255f)
                    }
                }
            }
            buffer.rewind()
        }
    }
}
