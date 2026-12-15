package com.skripsi.yolov8tflite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import com.skripsi.yolov8tflite.MetaData.extractNamesFromLabelFile
import com.skripsi.yolov8tflite.MetaData.extractNamesFromMetadata
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.support.common.FileUtil
import org.tensorflow.lite.support.common.ops.CastOp
import org.tensorflow.lite.support.common.ops.NormalizeOp
import org.tensorflow.lite.support.image.ImageProcessor
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.util.Log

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

    // Buffer dipakai ulang di setiap frame (hindari alokasi besar per frame -> GC dan jank)
    private var inputBitmap: Bitmap? = null
    private var inputCanvas: Canvas? = null
    private var inputRect = Rect()
    private val resizePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var pixels = IntArray(0)
    private var imageBuffer: ByteBuffer? = null
    private var imageFloats: java.nio.FloatBuffer? = null
    private var outputBuffer: ByteBuffer? = null
    private var outputFloats: java.nio.FloatBuffer? = null
    private var outputArray = FloatArray(0)

    private val imageProcessor = ImageProcessor.Builder()
        .add(NormalizeOp(INPUT_MEAN, INPUT_STANDARD_DEVIATION))
        .add(CastOp(INPUT_IMAGE_TYPE))
        .build()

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
        // Model INT8 dynamic (w8a32) lebih optimal di CPU + XNNPACK daripada GPU delegate
        val options = buildOptions(useGpu = false)

        val model = FileUtil.loadMappedFile(context, modelPath)
        interpreter = Interpreter(model, options)

        val inputTensor = interpreter.getInputTensor(0)
        val outputTensor = interpreter.getOutputTensor(0)
        val inputShape = inputTensor?.shape()
        val outputShape = outputTensor?.shape()
        Log.d(
            "YOLO_DEBUG",
            "Model: $modelPath | Input: ${inputTensor?.dataType()} ${inputShape?.contentToString()} | " +
                "Output: ${outputTensor?.dataType()} ${outputShape?.contentToString()}"
        )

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
        if (inputShape != null) {
            tensorWidth = inputShape[1]
            tensorHeight = inputShape[2]

            // If in case input shape is in format of [1, 3, ..., ...]
            if (inputShape[1] == 3) {
                tensorWidth = inputShape[2]
                tensorHeight = inputShape[3]
            }
        }

        if (outputShape != null) {
            numChannel = outputShape[1]
            numElements = outputShape[2]
        }

        if (tensorWidth > 0 && tensorHeight > 0 && numChannel > 0 && numElements > 0) {
            inputBitmap = Bitmap.createBitmap(tensorWidth, tensorHeight, Bitmap.Config.ARGB_8888)
            inputCanvas = Canvas(inputBitmap!!)
            inputRect = Rect(0, 0, tensorWidth, tensorHeight)
            pixels = IntArray(tensorWidth * tensorHeight)
            imageBuffer = ByteBuffer.allocateDirect(3 * tensorWidth * tensorHeight * 4)
                .order(ByteOrder.nativeOrder())
            imageFloats = imageBuffer!!.asFloatBuffer()
            outputBuffer = ByteBuffer.allocateDirect(numChannel * numElements * 4)
                .order(ByteOrder.nativeOrder())
            outputFloats = outputBuffer!!.asFloatBuffer()
            outputArray = FloatArray(numChannel * numElements)
        }

        if (numChannel - 4 != labels.size) {
            message("Jumlah kelas model (${numChannel - 4}) tidak sama dengan jumlah label (${labels.size})")
        }
    }

    fun restart(isGpu: Boolean) {
        interpreter.close()

        val model = FileUtil.loadMappedFile(context, modelPath)
        interpreter = Interpreter(model, buildOptions(isGpu))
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
        val inFloats = imageFloats ?: return
        val outBuf = outputBuffer ?: return
        val outFloats = outputFloats ?: return

        val totalStart = SystemClock.uptimeMillis()

        // Resize (bilinear) ke 640x640 langsung ke bitmap yang dipakai ulang
        canvas.drawBitmap(frame, null, inputRect, resizePaint)
        bmp.getPixels(pixels, 0, tensorWidth, 0, 0, tensorWidth, tensorHeight)

        // Urutan NCHW: plane R, lalu plane G, lalu plane B; RGB, dibagi 255
        val plane = tensorWidth * tensorHeight
        for (i in 0 until plane) {
            val p = pixels[i]
            inFloats.put(i, ((p shr 16) and 0xFF) / 255f)
            inFloats.put(plane + i, ((p shr 8) and 0xFF) / 255f)
            inFloats.put(2 * plane + i, (p and 0xFF) / 255f)
        }
        val preprocessMs = SystemClock.uptimeMillis() - totalStart

        val inferStart = SystemClock.uptimeMillis()
        inBuf.rewind()
        outBuf.rewind()
        interpreter.run(inBuf, outBuf)
        outFloats.rewind()
        outFloats.get(outputArray)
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

        // Analisis HSV pada frame yang sama dengan yang dideteksi YOLO.
        // Kelas Cacat tidak diproses (hanya dihitung di jumlah dan komposisi persen).
        val hsvStart = SystemClock.uptimeMillis()
        val boxesWithRipeness = bestBoxes.map { box ->
            if (box.clsName.equals(CLASS_CACAT, ignoreCase = true)) box
            else box.copy(ripeness = calculateRipenessScore(frame, box))
        }
        Log.d(
            "YOLO_DEBUG",
            "Terdeteksi ${boxesWithRipeness.size} box | preprocess=${preprocessMs}ms, run=${inferMs}ms, post=${postMs}ms, total=${inferenceTime}ms, HSV=${SystemClock.uptimeMillis() - hsvStart}ms"
        )
        detectorListener.onDetect(boxesWithRipeness, inferenceTime)
    }

    private fun bestBox(array: FloatArray) : List<BoundingBox>? {

        val boundingBoxes = mutableListOf<BoundingBox>()
        var globalMaxConf = 0f


        for (c in 0 until numElements) {
            var maxConf = CONFIDENCE_THRESHOLD
            var maxIdx = -1
            var j = 4
            var arrayIdx = c + numElements * j
            while (j < numChannel){
                if (array[arrayIdx] > globalMaxConf) {   // <-- baris baru
                    globalMaxConf = array[arrayIdx]      // <-- baris baru
                }
                if (array[arrayIdx] > maxConf) {
                    maxConf = array[arrayIdx]
                    maxIdx = j - 4
                }
                j++
                arrayIdx += numElements
            }

            if (maxConf > CONFIDENCE_THRESHOLD && maxIdx < labels.size) {
                val clsName = labels[maxIdx]
                val cx = array[c] // 0
                val cy = array[c + numElements] // 1
                val w = array[c + numElements * 2]
                val h = array[c + numElements * 3]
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

    private fun applyNMS(boxes: List<BoundingBox>) : MutableList<BoundingBox> {
        val sortedBoxes = boxes.sortedByDescending { it.cnf }.toMutableList()
        val selectedBoxes = mutableListOf<BoundingBox>()

        while(sortedBoxes.isNotEmpty()) {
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
        private const val INPUT_MEAN = 0f
        private const val INPUT_STANDARD_DEVIATION = 255f
        private val INPUT_IMAGE_TYPE = DataType.FLOAT32
        private val OUTPUT_IMAGE_TYPE = DataType.FLOAT32
        // Sama dengan pengaturan evaluasi/parity check (conf 0.25); naikkan jika terlalu banyak false positive
        private const val CONFIDENCE_THRESHOLD = 0.4F
        private const val IOU_THRESHOLD = 0.7F
        private const val CLASS_CACAT = "Cacat"
        private const val MAX_BOX_AREA = 0.5F      // maksimal 50% luas frame
        private const val CONFIDENCE_CACAT = 0.4F  // Cacat harus lebih yakin
    }
}