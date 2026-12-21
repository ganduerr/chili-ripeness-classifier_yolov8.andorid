package com.skripsi.yolov8tflite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import com.skripsi.yolov8tflite.MetaData.extractNamesFromLabelFile
import com.skripsi.yolov8tflite.MetaData.extractNamesFromMetadata
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.support.common.FileUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

class Detector(
    private val context: Context,
    private val modelPath: String,
    private val labelPath: String?,
    private val detectorListener: DetectorListener,
    private val message: (String) -> Unit
) {

    private var interpreter: Interpreter
    private var labels = mutableListOf<String>()

    private var tensorWidth = 0
    private var tensorHeight = 0
    private var numChannel = 0
    private var numElements = 0

    // Info format tensor otomatis dari metadata model (mendukung FLOAT32, INT8 murni, dan UINT8)
    private var inputDataType: DataType = DataType.FLOAT32
    private var outputDataType: DataType = DataType.FLOAT32
    private var isInputNchw = true
    private var isOutputTransposed = false
    private var isQuantizedModel = false

    // Lookup table untuk kuantisasi input & dekuantisasi output yang sangat cepat (tanpa operasi float berulang)
    private val inputQuantLut = ByteArray(256)
    private val outputDequantLut = FloatArray(256)

    // Buffer dipakai ulang di setiap frame (hindari alokasi besar per frame -> GC dan jank)
    private var inputBitmap: Bitmap? = null
    private var inputCanvas: Canvas? = null
    private var inputRect = Rect()
    private val resizePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var pixels = IntArray(0)

    private var imageBuffer: ByteBuffer? = null
    private var imageFloats: FloatBuffer? = null
    private var inputFloatArray = FloatArray(0)
    private var inputByteArray = ByteArray(0)

    private var outputBuffer: ByteBuffer? = null
    private var outputFloats: FloatBuffer? = null
    private var outputByteArray = ByteArray(0)
    private var outputArray = FloatArray(0)

    private fun buildOptions(useGpu: Boolean): Interpreter.Options {
        return Interpreter.Options().apply {
            if (useGpu) {
                val compatList = CompatibilityList()
                if (compatList.isDelegateSupportedOnThisDevice) {
                    addDelegate(GpuDelegate(compatList.bestOptionsForThisDevice))
                    Log.d("YOLO_DEBUG", "Delegate: GPU (GpuDelegate)")
                    return@apply
                }
            }
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            setNumThreads(threads)
            useXNNPACK = true
            Log.d("YOLO_DEBUG", "Delegate: CPU + XNNPACK (threads=$threads)")
        }
    }

    init {
        // CPU + XNNPACK aman dan optimal untuk model INT8 murni, INT8 dynamic, maupun FLOAT32
        val options = buildOptions(useGpu = false)

        val model = FileUtil.loadMappedFile(context, modelPath)
        interpreter = Interpreter(model, options)

        val inputTensor = interpreter.getInputTensor(0)
        val outputTensor = interpreter.getOutputTensor(0)
        val inputShape = inputTensor.shape()
        val outputShape = outputTensor.shape()

        inputDataType = inputTensor.dataType()
        outputDataType = outputTensor.dataType()
        isQuantizedModel = inputDataType != DataType.FLOAT32 || outputDataType != DataType.FLOAT32

        val inQuant = inputTensor.quantizationParams()
        val outQuant = outputTensor.quantizationParams()

        Log.d(
            "YOLO_DEBUG",
            "Model: $modelPath | Input: $inputDataType ${inputShape.contentToString()} " +
                    "(scale=${inQuant.scale}, zp=${inQuant.zeroPoint}) | " +
                    "Output: $outputDataType ${outputShape.contentToString()} " +
                    "(scale=${outQuant.scale}, zp=${outQuant.zeroPoint})"
        )

        if (!isSupportedDataType(inputDataType) || !isSupportedDataType(outputDataType)) {
            message("Tipe tensor model tidak didukung (in=$inputDataType, out=$outputDataType)")
        }

        // Bangun LUT kuantisasi input untuk INT8 / UINT8
        if (inputDataType == DataType.INT8 || inputDataType == DataType.UINT8) {
            val scale = inQuant.scale
            val zp = inQuant.zeroPoint
            for (v in 0..255) {
                val normalized = v / 255f
                val q = if (scale > 0f) {
                    (normalized / scale).roundToInt() + zp
                } else {
                    if (inputDataType == DataType.INT8) v - 128 else v
                }
                inputQuantLut[v] = when (inputDataType) {
                    DataType.INT8 -> q.coerceIn(-128, 127).toByte()
                    DataType.UINT8 -> q.coerceIn(0, 255).toByte()
                    else -> 0
                }
            }
        }

        // Bangun LUT dekuantisasi output untuk INT8 / UINT8
        if (outputDataType == DataType.INT8 || outputDataType == DataType.UINT8) {
            val scale = outQuant.scale
            val zp = outQuant.zeroPoint
            for (i in 0..255) {
                val raw = if (outputDataType == DataType.INT8) i - 128 else i
                outputDequantLut[i] = if (scale > 0f) {
                    (raw - zp) * scale
                } else {
                    raw.toFloat()
                }
            }
        }

        labels.addAll(extractNamesFromMetadata(model))
        if (labels.isEmpty()) {
            if (labelPath == null) {
                message("Model not contains metadata, provide LABELS_PATH in Constants.kt")
                labels.addAll(MetaData.TEMP_CLASSES)
            } else {
                labels.addAll(extractNamesFromLabelFile(context, labelPath))
            }
        }
        Log.d("YOLO_DEBUG", "Labels loaded: $labels")

        // Deteksi otomatis layout NCHW [1, 3, H, W] vs NHWC [1, H, W, 3]
        if (inputShape.size == 4) {
            isInputNchw = inputShape[1] == 3
            if (isInputNchw) {
                tensorHeight = inputShape[2]
                tensorWidth = inputShape[3]
            } else {
                tensorHeight = inputShape[1]
                tensorWidth = inputShape[2]
            }
        }

        // Deteksi otomatis output [1, C, N] (standar Ultralytics) vs [1, N, C]
        if (outputShape.size == 3) {
            isOutputTransposed = outputShape[1] > outputShape[2]
            if (isOutputTransposed) {
                numElements = outputShape[1]
                numChannel = outputShape[2]
            } else {
                numChannel = outputShape[1]
                numElements = outputShape[2]
            }
        }

        Log.d(
            "YOLO_DEBUG",
            "Layout: ${if (isInputNchw) "NCHW" else "NHWC"} (${tensorWidth}x${tensorHeight}), " +
                    "OutputTransposed=$isOutputTransposed, channels=$numChannel, elements=$numElements"
        )

        if (tensorWidth > 0 && tensorHeight > 0 && numChannel > 0 && numElements > 0) {
            inputBitmap = Bitmap.createBitmap(tensorWidth, tensorHeight, Bitmap.Config.ARGB_8888)
            inputCanvas = Canvas(inputBitmap!!)
            inputRect = Rect(0, 0, tensorWidth, tensorHeight)
            pixels = IntArray(tensorWidth * tensorHeight)

            val inputElementCount = 3 * tensorWidth * tensorHeight
            imageBuffer = ByteBuffer.allocateDirect(inputElementCount * inputDataType.byteSize())
                .order(ByteOrder.nativeOrder())
            if (inputDataType == DataType.FLOAT32) {
                imageFloats = imageBuffer!!.asFloatBuffer()
                inputFloatArray = FloatArray(inputElementCount)
            } else {
                inputByteArray = ByteArray(inputElementCount)
            }

            val outputElementCount = numChannel * numElements
            outputBuffer = ByteBuffer.allocateDirect(outputElementCount * outputDataType.byteSize())
                .order(ByteOrder.nativeOrder())
            outputArray = FloatArray(outputElementCount)
            if (outputDataType == DataType.FLOAT32) {
                outputFloats = outputBuffer!!.asFloatBuffer()
            } else {
                outputByteArray = ByteArray(outputElementCount)
            }
        }

        if (numChannel - 4 != labels.size) {
            message("Jumlah kelas model (${numChannel - 4}) tidak sama dengan jumlah label (${labels.size})")
        }
    }

    private fun isSupportedDataType(type: DataType): Boolean {
        return type == DataType.FLOAT32 || type == DataType.INT8 || type == DataType.UINT8
    }

    fun restart(isGpu: Boolean) {
        interpreter.close()

        val model = FileUtil.loadMappedFile(context, modelPath)
        // Model INT8/UINT8 murni tetap dijalankan di CPU + XNNPACK agar stabil
        interpreter = Interpreter(model, buildOptions(useGpu = isGpu && !isQuantizedModel))
    }

    fun close() {
        interpreter.close()
    }

    fun detect(frame: Bitmap) {
        if (tensorWidth == 0
            || tensorHeight == 0
            || numChannel == 0
            || numElements == 0) {
            return
        }

        val bmp = inputBitmap ?: return
        val canvas = inputCanvas ?: return
        val inBuf = imageBuffer ?: return
        val outBuf = outputBuffer ?: return

        val totalStart = SystemClock.uptimeMillis()

        // Resize (bilinear) ke ukuran input model langsung ke bitmap yang dipakai ulang
        canvas.drawBitmap(frame, null, inputRect, resizePaint)
        bmp.getPixels(pixels, 0, tensorWidth, 0, 0, tensorWidth, tensorHeight)

        // Isi input buffer sesuai tipe tensor (FLOAT32 / INT8 / UINT8) dan layout (NCHW / NHWC)
        val plane = tensorWidth * tensorHeight
        when (inputDataType) {
            DataType.FLOAT32 -> {
                val floats = inputFloatArray
                if (isInputNchw) {
                    val gOffset = plane
                    val bOffset = 2 * plane
                    for (i in 0 until plane) {
                        val p = pixels[i]
                        floats[i] = ((p shr 16) and 0xFF) / 255f
                        floats[gOffset + i] = ((p shr 8) and 0xFF) / 255f
                        floats[bOffset + i] = (p and 0xFF) / 255f
                    }
                } else {
                    var idx = 0
                    for (i in 0 until plane) {
                        val p = pixels[i]
                        floats[idx++] = ((p shr 16) and 0xFF) / 255f
                        floats[idx++] = ((p shr 8) and 0xFF) / 255f
                        floats[idx++] = (p and 0xFF) / 255f
                    }
                }
                val inFloats = imageFloats ?: return
                inFloats.rewind()
                inFloats.put(floats)
            }

            DataType.INT8, DataType.UINT8 -> {
                val bytes = inputByteArray
                val lut = inputQuantLut
                if (isInputNchw) {
                    val gOffset = plane
                    val bOffset = 2 * plane
                    for (i in 0 until plane) {
                        val p = pixels[i]
                        bytes[i] = lut[(p shr 16) and 0xFF]
                        bytes[gOffset + i] = lut[(p shr 8) and 0xFF]
                        bytes[bOffset + i] = lut[p and 0xFF]
                    }
                } else {
                    var idx = 0
                    for (i in 0 until plane) {
                        val p = pixels[i]
                        bytes[idx++] = lut[(p shr 16) and 0xFF]
                        bytes[idx++] = lut[(p shr 8) and 0xFF]
                        bytes[idx++] = lut[p and 0xFF]
                    }
                }
                inBuf.rewind()
                inBuf.put(bytes)
            }

            else -> return
        }
        val preprocessMs = SystemClock.uptimeMillis() - totalStart

        val inferStart = SystemClock.uptimeMillis()
        inBuf.rewind()
        outBuf.rewind()
        interpreter.run(inBuf, outBuf)

        // Baca & dekuantisasi output jika model menggunakan output INT8 / UINT8
        when (outputDataType) {
            DataType.FLOAT32 -> {
                val outFloats = outputFloats ?: return
                outFloats.rewind()
                outFloats.get(outputArray)
            }

            DataType.INT8 -> {
                outBuf.rewind()
                outBuf.get(outputByteArray)
                val lut = outputDequantLut
                for (i in outputByteArray.indices) {
                    outputArray[i] = lut[outputByteArray[i].toInt() + 128]
                }
            }

            DataType.UINT8 -> {
                outBuf.rewind()
                outBuf.get(outputByteArray)
                val lut = outputDequantLut
                for (i in outputByteArray.indices) {
                    outputArray[i] = lut[outputByteArray[i].toInt() and 0xFF]
                }
            }

            else -> return
        }
        val inferMs = SystemClock.uptimeMillis() - inferStart

        val postStart = SystemClock.uptimeMillis()
        val bestBoxes = bestBox(outputArray)
        val postMs = SystemClock.uptimeMillis() - postStart
        val inferenceTime = SystemClock.uptimeMillis() - totalStart

        if (bestBoxes == null) {
            Log.d(
                "YOLO_DEBUG",
                "Terdeteksi 0 box | preprocess=${preprocessMs}ms, run=${inferMs}ms, post=${postMs}ms, total=${inferenceTime}ms"
            )
            detectorListener.onEmptyDetect()
            return
        }

        // Analisis HSV pada frame yang sama (Gray World + CLAHE dihitung 1x per frame agar cepat).
        // Kelas Cacat tidak diproses (hanya dihitung di jumlah dan komposisi persen).
        val hsvStart = SystemClock.uptimeMillis()
        val hasNonCacat = bestBoxes.any { !it.clsName.equals(CLASS_CACAT, ignoreCase = true) }
        val hsvFrame = if (hasNonCacat) preprocessForHsv(frame) else null
        val boxesWithRipeness = bestBoxes.map { box ->
            if (box.clsName.equals(CLASS_CACAT, ignoreCase = true) || hsvFrame == null) box
            else box.copy(ripeness = calculateRipenessScore(hsvFrame, box))
        }
        Log.d(
            "YOLO_DEBUG",
            "Terdeteksi ${boxesWithRipeness.size} box | preprocess=${preprocessMs}ms, run=${inferMs}ms, post=${postMs}ms, total=${inferenceTime}ms, HSV=${SystemClock.uptimeMillis() - hsvStart}ms"
        )
        detectorListener.onDetect(boxesWithRipeness, inferenceTime)
    }

    private fun bestBox(array: FloatArray): List<BoundingBox>? {
        val boundingBoxes = mutableListOf<BoundingBox>()
        var globalMaxConf = 0f

        for (c in 0 until numElements) {
            var maxConf = CONFIDENCE_THRESHOLD
            var maxIdx = -1

            if (!isOutputTransposed) {
                var j = 4
                var arrayIdx = c + numElements * j
                while (j < numChannel) {
                    val score = array[arrayIdx]
                    if (score > globalMaxConf) globalMaxConf = score
                    if (score > maxConf) {
                        maxConf = score
                        maxIdx = j - 4
                    }
                    j++
                    arrayIdx += numElements
                }
            } else {
                val baseIdx = c * numChannel
                for (j in 4 until numChannel) {
                    val score = array[baseIdx + j]
                    if (score > globalMaxConf) globalMaxConf = score
                    if (score > maxConf) {
                        maxConf = score
                        maxIdx = j - 4
                    }
                }
            }

            if (maxConf > CONFIDENCE_THRESHOLD && maxIdx >= 0 && maxIdx < labels.size) {
                val clsName = labels[maxIdx]
                var cx: Float
                var cy: Float
                var w: Float
                var h: Float
                if (!isOutputTransposed) {
                    cx = array[c]
                    cy = array[c + numElements]
                    w = array[c + numElements * 2]
                    h = array[c + numElements * 3]
                } else {
                    val baseIdx = c * numChannel
                    cx = array[baseIdx]
                    cy = array[baseIdx + 1]
                    w = array[baseIdx + 2]
                    h = array[baseIdx + 3]
                }

                // Normalisasi otomatis jika model mengembalikan koordinat piksel [0..640] bukan [0..1]
                if (cx > 1.5f || cy > 1.5f || w > 1.5f || h > 1.5f) {
                    cx /= tensorWidth.toFloat()
                    cy /= tensorHeight.toFloat()
                    w /= tensorWidth.toFloat()
                    h /= tensorHeight.toFloat()
                }

                // Potong (clamp) ke tepi frame, jangan dibuang: cabai di pinggir tetap terhitung
                val x1 = (cx - w / 2F).coerceIn(0F, 1F)
                val y1 = (cy - h / 2F).coerceIn(0F, 1F)
                val x2 = (cx + w / 2F).coerceIn(0F, 1F)
                val y2 = (cy + h / 2F).coerceIn(0F, 1F)
                val bw = x2 - x1
                val bh = y2 - y1
                if (bw <= 0F || bh <= 0F) continue
                if (bw * bh > MAX_BOX_AREA) continue
                if (clsName.equals(CLASS_CACAT, ignoreCase = true) && maxConf < CONFIDENCE_CACAT) continue

                boundingBoxes.add(
                    BoundingBox(
                        x1 = x1, y1 = y1, x2 = x2, y2 = y2,
                        cx = (x1 + x2) / 2F, cy = (y1 + y2) / 2F, w = bw, h = bh,
                        cnf = maxConf, cls = maxIdx, clsName = clsName
                    )
                )
            }
        }

        if (boundingBoxes.isEmpty()) {
            Log.d("YOLO_DEBUG", "Confidence tertinggi ditemukan: $globalMaxConf")
            return null
        }
        return applyNMS(boundingBoxes)
    }

    private fun applyNMS(boxes: List<BoundingBox>): MutableList<BoundingBox> {
        val sortedBoxes = boxes.sortedByDescending { it.cnf }.toMutableList()
        val selectedBoxes = mutableListOf<BoundingBox>()

        while (sortedBoxes.isNotEmpty()) {
            val first = sortedBoxes.first()
            selectedBoxes.add(first)
            sortedBoxes.remove(first)

            val iterator = sortedBoxes.iterator()
            while (iterator.hasNext()) {
                val nextBox = iterator.next()
                val iou = calculateIoU(first, nextBox)
                if (iou >= IOU_THRESHOLD) {
                    iterator.remove()
                }
            }
        }

        return selectedBoxes
    }

    private fun calculateIoU(box1: BoundingBox, box2: BoundingBox): Float {
        val x1 = maxOf(box1.x1, box2.x1)
        val y1 = maxOf(box1.y1, box2.y1)
        val x2 = minOf(box1.x2, box2.x2)
        val y2 = minOf(box1.y2, box2.y2)
        val intersectionArea = maxOf(0F, x2 - x1) * maxOf(0F, y2 - y1)
        val box1Area = box1.w * box1.h
        val box2Area = box2.w * box2.h
        return intersectionArea / (box1Area + box2Area - intersectionArea)
    }

    interface DetectorListener {
        fun onEmptyDetect()
        fun onDetect(boundingBoxes: List<BoundingBox>, inferenceTime: Long)
    }

    companion object {
        // Sama dengan pengaturan evaluasi/parity check (conf 0.25); naikkan jika terlalu banyak false positive
        private const val CONFIDENCE_THRESHOLD = 0.4F
        private const val IOU_THRESHOLD = 0.5F
        private const val CLASS_CACAT = "Cacat"
        private const val MAX_BOX_AREA = 0.5F      // maksimal 50% luas frame
        private const val CONFIDENCE_CACAT = 0.4F  // Cacat harus lebih yakin
    }
}