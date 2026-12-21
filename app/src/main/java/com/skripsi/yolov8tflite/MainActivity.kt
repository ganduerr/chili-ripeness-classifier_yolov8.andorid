package com.skripsi.yolov8tflite

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.skripsi.yolov8tflite.Constants.LABELS_PATH
import skripsi.R
import skripsi.databinding.ActivityMainBinding
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Mode Live: deteksi terus-menerus. Tombol Jepret mengambil foto dan memprosesnya di Mode Foto. */
class MainActivity : AppCompatActivity(), Detector.DetectorListener {
    private lateinit var binding: ActivityMainBinding
    private val isFrontCamera = false

    private var preview: Preview? = null
    private var imageAnalyzer: ImageAnalysis? = null
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var detector: Detector? = null

    private var availableModels: List<String> = emptyList()
    private var currentModel: String = ""

    private lateinit var cameraExecutor: ExecutorService

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()

        setupModelSpinner()

        val initialModel = currentModel
        cameraExecutor.execute {
            try {
                detector = Detector(baseContext, initialModel, LABELS_PATH, this) {
                    toast(it)
                }
            } catch (e: Exception) {
                detector = null
                toast("Gagal memuat $initialModel: ${e.message}")
            }
        }

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQUEST_CODE_PERMISSIONS)
        }

        bindListeners()
    }

    private fun setupModelSpinner() {
        availableModels = Constants.listAvailableModels(this)
        currentModel = Constants.getSelectedModel(this)

        val adapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            availableModels
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                view.setTextColor(Color.WHITE)
                view.textSize = 12f
                return view
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerModel.adapter = adapter

        val initialIndex = availableModels.indexOf(currentModel).coerceAtLeast(0)
        binding.spinnerModel.setSelection(initialIndex, false)

        binding.spinnerModel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = availableModels.getOrNull(position) ?: return
                if (selected == currentModel) return
                currentModel = selected
                Constants.setSelectedModel(this@MainActivity, selected)
                switchModel(selected)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun switchModel(modelName: String) {
        binding.summaryText.text = "Memuat $modelName..."
        binding.overlay.clear()
        cameraExecutor.execute {
            try {
                detector?.close()
                detector = Detector(baseContext, modelName, LABELS_PATH, this) { toast(it) }
                toast("Model aktif: $modelName")
            } catch (e: Exception) {
                detector = null
                toast("Gagal memuat $modelName: ${e.message}")
            }
        }
    }

    private fun bindListeners() {
        binding.apply {
            isFlash.setOnCheckedChangeListener { buttonView, isChecked ->
                if (isChecked && camera?.cameraInfo?.hasFlashUnit() != true) {
                    toast("Perangkat ini tidak punya flash")
                    buttonView.isChecked = false
                    return@setOnCheckedChangeListener
                }
                camera?.cameraControl?.enableTorch(isChecked)
                buttonView.setBackgroundColor(
                    ContextCompat.getColor(baseContext, if (isChecked) R.color.orange else R.color.gray)
                )
            }
            isLabel.setOnCheckedChangeListener { buttonView, isChecked ->
                overlay.showLabels = isChecked
                buttonView.setBackgroundColor(
                    ContextCompat.getColor(baseContext, if (isChecked) R.color.orange else R.color.gray)
                )
            }
            btnCapture.setOnClickListener { capturePhoto() }
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            cameraProvider = cameraProviderFuture.get()
            bindCameraUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraUseCases() {
        val cameraProvider = cameraProvider ?: throw IllegalStateException("Camera initialization failed.")

        val rotation = binding.viewFinder.display.rotation

        val cameraSelector = CameraSelector
            .Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_BACK)
            .build()

        preview = Preview.Builder()
            .setTargetAspectRatio(AspectRatio.RATIO_4_3)
            .setTargetRotation(rotation)
            .build()

        imageAnalyzer = ImageAnalysis.Builder()
            .setTargetAspectRatio(AspectRatio.RATIO_4_3)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(rotation)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()

        imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setTargetAspectRatio(AspectRatio.RATIO_4_3)
            .setTargetRotation(rotation)
            .build()

        imageAnalyzer?.setAnalyzer(cameraExecutor) { imageProxy ->
            val bitmapBuffer =
                Bitmap.createBitmap(
                    imageProxy.width,
                    imageProxy.height,
                    Bitmap.Config.ARGB_8888
                )
            imageProxy.use { bitmapBuffer.copyPixelsFromBuffer(imageProxy.planes[0].buffer) }
            imageProxy.close()

            val matrix = Matrix().apply {
                postRotate(imageProxy.imageInfo.rotationDegrees.toFloat())

                if (isFrontCamera) {
                    postScale(
                        -1f,
                        1f,
                        imageProxy.width.toFloat(),
                        imageProxy.height.toFloat()
                    )
                }
            }

            val rotatedBitmap = Bitmap.createBitmap(
                bitmapBuffer, 0, 0, bitmapBuffer.width, bitmapBuffer.height,
                matrix, true
            )
            detector?.detect(rotatedBitmap)
        }

        cameraProvider.unbindAll()

        try {
            camera = cameraProvider.bindToLifecycle(
                this,
                cameraSelector,
                preview,
                imageAnalyzer,
                imageCapture
            )

            preview?.surfaceProvider = binding.viewFinder.surfaceProvider

            // Kamera di-bind ulang saat onResume, yang mematikan flash: pulihkan statusnya
            camera?.cameraControl?.enableTorch(binding.isFlash.isChecked)
        } catch (exc: Exception) {
            Log.e(TAG, "Use case binding failed", exc)
        }
    }

    /** Jepret: ambil foto beresolusi penuh, lalu proses persis seperti "Ambil Foto" di Mode Foto. */
    private fun capturePhoto() {
        Log.d("JEPRET", "tombol ditekan, imageCapture siap = ${imageCapture != null}")
        toast("Jepret ditekan")
        val capture = imageCapture
        if (capture == null) {
            toast("Kamera belum siap untuk jepret")
            return
        }
        binding.btnCapture.isEnabled = false

        val dir = File(cacheDir, "photos").apply { mkdirs() }
        val file = File(dir, "capture_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()

        capture.takePicture(
            options,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    Log.d("JEPRET", "foto tersimpan: ${file.absolutePath}")
                    val uri = FileProvider.getUriForFile(
                        this@MainActivity, "$packageName.fileprovider", file
                    )
                    // CLEAR_TOP + SINGLE_TOP: kembali ke Mode Foto yang sudah ada (Mode Live ditutup)
                    startActivity(
                        Intent(this@MainActivity, PhotoActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            .putExtra(PhotoActivity.EXTRA_PHOTO_URI, uri.toString())
                    )
                }

                override fun onError(exception: ImageCaptureException) {
                    binding.btnCapture.isEnabled = true
                    toast("Gagal mengambil foto: ${exception.message}")
                }
            }
        )
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (it[Manifest.permission.CAMERA] == true) {
            startCamera()
        }
    }

    private fun toast(message: String) {
        runOnUiThread {
            Toast.makeText(baseContext, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        imageAnalyzer?.clearAnalyzer()
        cameraProvider?.unbindAll()
        cameraExecutor.execute {
            detector?.close()
            detector = null
        }
        cameraExecutor.shutdown()
    }

    override fun onResume() {
        super.onResume()
        binding.btnCapture.isEnabled = true
        if (allPermissionsGranted()) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(REQUIRED_PERMISSIONS)
        }
    }

    companion object {
        private const val TAG = "Camera"
        private const val REQUEST_CODE_PERMISSIONS = 10
        private val REQUIRED_PERMISSIONS = mutableListOf(
            Manifest.permission.CAMERA
        ).toTypedArray()
    }

    override fun onEmptyDetect() {
        runOnUiThread {
            binding.overlay.clear()
            binding.summaryText.text = "Tidak ada cabai terdeteksi"
        }
    }

    override fun onDetect(boundingBoxes: List<BoundingBox>, inferenceTime: Long) {
        runOnUiThread {
            binding.inferenceTime.text = "${inferenceTime}ms"
            binding.overlay.apply {
                setResults(boundingBoxes)
                invalidate()
            }
            binding.summaryText.text = summarize(boundingBoxes).toDisplayText()
        }
    }
}