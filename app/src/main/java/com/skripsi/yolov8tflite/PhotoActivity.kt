package com.skripsi.yolov8tflite

import skripsi.R
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.skripsi.yolov8tflite.Constants.LABELS_PATH
import skripsi.databinding.ActivityPhotoBinding
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Mode Foto (layar awal): analisis satu foto dari galeri atau kamera.
 * Model dibuat dan dijalankan di satu thread executor yang sama (syarat GPU delegate).
 */
class PhotoActivity : AppCompatActivity(), Detector.DetectorListener {

    private lateinit var binding: ActivityPhotoBinding
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var detector: Detector? = null
    private var cameraUri: Uri? = null
    private var pendingUri: Uri? = null   // foto kiriman dari Mode Live (Jepret)

    private var availableModels: List<String> = emptyList()
    private var currentModel: String = ""

    // Hasil analisis terakhir, dipakai tombol Simpan
    @Volatile private var currentBitmap: Bitmap? = null
    @Volatile private var lastBoxes: List<BoundingBox> = emptyList()
    @Volatile private var lastInferenceMs: Long = 0L

    private val pickImage = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) analyze(uri)
    }

    private val takePicture = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = cameraUri
        if (success && uri != null) analyze(uri)
    }

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchCamera() else toast("Izin kamera diperlukan untuk mengambil foto")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        val splashStart = SystemClock.uptimeMillis()
        splash.setKeepOnScreenCondition { SystemClock.uptimeMillis() - splashStart < 800L }
        super.onCreate(savedInstanceState)
        binding = ActivityPhotoBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.zoomLayout.isZoomEnabled = false

        setupModelSpinner()

        if (savedInstanceState == null) handleIntent(intent)

        binding.btnGallery.setOnClickListener {
            pickImage.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnCamera.setOnClickListener {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) launchCamera() else requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
        binding.btnSave.setOnClickListener { saveResult() }
        binding.btnLabel.setOnCheckedChangeListener { button, isChecked ->
            binding.overlay.showLabels = isChecked
            button.setBackgroundColor(
                ContextCompat.getColor(baseContext, if (isChecked) R.color.orange else R.color.gray)
            )
        }
        binding.btnHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        binding.btnLive.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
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
                Constants.setSelectedModel(this@PhotoActivity, selected)
                switchModel(selected)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun switchModel(modelName: String) {
        val bmp = currentBitmap
        if (bmp != null) {
            binding.summaryText.visibility = View.VISIBLE
            binding.summaryText.text = "Memuat $modelName..."
            binding.btnSave.visibility = View.GONE
            binding.overlay.clear()
        }

        executor.execute {
            try {
                detector?.close()
                detector = Detector(baseContext, modelName, LABELS_PATH, this) { toast(it) }
                if (bmp != null) {
                    // Otomatis deteksi ulang foto yang sedang tampil dengan model baru
                    detector?.detect(bmp)
                } else {
                    toast("Model aktif: $modelName")
                }
            } catch (e: Exception) {
                detector = null
                toast("Gagal memuat $modelName: ${e.message}")
            }
        }
    }

    // Model dimuat saat layar tampil dan dilepas saat layar tertutup (mis. saat Mode Live dibuka),
    // supaya dua model tidak berebut memori/akselerator.
    override fun onStart() {
        super.onStart()
        val selectedModel = Constants.getSelectedModel(this)
        if (selectedModel != currentModel) {
            currentModel = selectedModel
            val idx = availableModels.indexOf(selectedModel)
            if (idx >= 0) binding.spinnerModel.setSelection(idx, false)
        }
        executor.execute {
            if (detector == null) {
                try {
                    detector = Detector(baseContext, selectedModel, LABELS_PATH, this) { toast(it) }
                } catch (e: Exception) {
                    detector = null
                    toast("Gagal memuat $selectedModel: ${e.message}")
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        pendingUri?.let {
            pendingUri = null
            analyze(it)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent?.getStringExtra(EXTRA_PHOTO_URI)?.let { pendingUri = Uri.parse(it) }
    }

    override fun onStop() {
        super.onStop()
        executor.execute {
            detector?.close()
            detector = null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }

    private fun launchCamera() {
        val dir = File(cacheDir, "photos").apply { mkdirs() }
        val file = File(dir, "capture_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        cameraUri = uri
        takePicture.launch(uri)
    }

    private fun analyze(uri: Uri) {
        binding.placeholder.visibility = View.GONE
        binding.summaryText.visibility = View.VISIBLE
        binding.summaryText.text = "Memproses..."
        binding.btnSave.visibility = View.GONE
        binding.btnLabel.visibility = View.GONE
        lastBoxes = emptyList()

        executor.execute {
            val bitmap = try {
                loadBitmap(uri)
            } catch (e: Exception) {
                null
            }
            if (bitmap == null) {
                runOnUiThread { binding.summaryText.text = "Gagal membuka foto" }
                return@execute
            }

            val det = detector
            if (det == null) {
                runOnUiThread { binding.summaryText.text = "Model belum siap, coba lagi" }
                return@execute
            }

            currentBitmap = bitmap
            runOnUiThread { showPhoto(bitmap) }
            det.detect(bitmap)   // hasil masuk ke onDetect / onEmptyDetect
        }
    }

    /** Menyimpan foto berkotak dan datanya ke riwayat (Room). */
    private fun saveResult() {
        val bmp = currentBitmap ?: return
        val boxes = lastBoxes
        if (boxes.isEmpty()) return
        val ms = lastInferenceMs

        binding.btnSave.isEnabled = false
        executor.execute {
            try {
                HistoryRepository.save(applicationContext, bmp, boxes, ms, "FOTO")
                runOnUiThread {
                    toast("Tersimpan ke riwayat")
                    binding.btnSave.visibility = View.GONE
                    binding.btnSave.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("Gagal menyimpan: ${e.message}")
                    binding.btnSave.isEnabled = true
                }
            }
        }
    }

    private fun showPhoto(bitmap: Bitmap) {
        binding.photoView.setImageBitmap(bitmap)
        binding.zoomLayout.isZoomEnabled = true
        binding.zoomLayout.setContentAspectRatio(bitmap.width, bitmap.height)
        binding.zoomLayout.resetZoom()
        binding.overlay.clear()
    }

    /** Membuka foto, memperkecil bila terlalu besar, dan memutar sesuai EXIF. */
    private fun loadBitmap(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2

        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null

        val orientation = contentResolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        } ?: ExifInterface.ORIENTATION_NORMAL

        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(-90f); m.postScale(-1f, 1f) }
        }
        return if (m.isIdentity) raw
        else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    private fun toast(message: String) {
        runOnUiThread { Toast.makeText(baseContext, message, Toast.LENGTH_LONG).show() }
    }

    override fun onEmptyDetect() {
        runOnUiThread {
            binding.overlay.clear()
            binding.summaryText.text = "Tidak ada cabai terdeteksi"
            binding.btnSave.visibility = View.GONE
        }
    }

    override fun onDetect(boundingBoxes: List<BoundingBox>, inferenceTime: Long) {
        lastBoxes = boundingBoxes
        lastInferenceMs = inferenceTime
        runOnUiThread {
            binding.btnSave.visibility = View.VISIBLE
            binding.btnLabel.visibility = View.VISIBLE
            binding.timeText.text = "${inferenceTime}ms"
            binding.overlay.setResults(boundingBoxes)
            binding.summaryText.text = summarize(boundingBoxes).toDisplayText()
        }
    }

    companion object {
        const val EXTRA_PHOTO_URI = "photo_uri"
        private const val MAX_SIDE = 1280
    }
}