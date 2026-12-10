package com.skripsi.yolov8tflite

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import skripsi.R
import skripsi.databinding.ActivityDetailBinding
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Detail satu hasil riwayat: foto berkotak, ringkasan, komposisi per kelas, dan daftar tiap cabai. */
class DetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDetailBinding
    private var deteksiId = -1L
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val dateFmt = DateTimeFormatter.ofPattern("d MMM yyyy, HH.mm", Locale("id", "ID"))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val id = intent.getLongExtra(EXTRA_ID, -1L)
        if (id < 0) {
            finish()
            return
        }

        deteksiId = id
        binding.btnDelete.setOnClickListener { confirmDelete() }

        executor.execute {
            val item = AppDatabase.get(applicationContext).deteksiDao().getById(id)
            val bitmap = item?.let { decodeScaled(it.deteksi.imagePath, MAX_SIDE) }
            runOnUiThread {
                if (item == null) {
                    Toast.makeText(this, "Data tidak ditemukan", Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    show(item, bitmap)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }

    private fun confirmDelete() {
        AlertDialog.Builder(this)
            .setTitle("Hapus riwayat?")
            .setMessage("Hasil dan fotonya akan dihapus permanen.")
            .setPositiveButton("Hapus") { _, _ -> doDelete() }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun doDelete() {
        binding.btnDelete.isEnabled = false
        executor.execute {
            try {
                HistoryRepository.delete(applicationContext, deteksiId)
                runOnUiThread {
                    Toast.makeText(this, "Riwayat dihapus", Toast.LENGTH_SHORT).show()
                    finish()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    binding.btnDelete.isEnabled = true
                    Toast.makeText(this, "Gagal menghapus: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun show(item: DeteksiLengkap, bitmap: Bitmap?) {
        val d = item.deteksi
        val mode = if (d.mode == "LIVE") "Live" else "Foto"
        val waktu = dateFmt.format(Instant.ofEpochMilli(d.createdAt).atZone(ZoneId.systemDefault()))

        binding.tvTitle.text = "$waktu ($mode)"
        if (bitmap != null) binding.ivPhoto.setImageBitmap(bitmap)

        // Foto disimpan polos; kotak digambar di atasnya dan labelnya bisa dinyalakan/dimatikan.
        // Foto lama (sudah memuat kotak di dalam gambarnya) ditampilkan apa adanya.
        if (AnnotatedImage.isLegacy(d.imagePath)) {
            binding.btnLabel.visibility = View.GONE
        } else {
            binding.overlay.setResults(AnnotatedImage.boxesFromJson(d.boxesJson))
            binding.btnLabel.setOnCheckedChangeListener { button, isChecked ->
                binding.overlay.showLabels = isChecked
                button.setBackgroundColor(
                    ContextCompat.getColor(baseContext, if (isChecked) R.color.orange else R.color.gray)
                )
            }
        }

        val skor = d.averageRipeness?.let { "${"%.0f".format(it)}%" } ?: "-"
        binding.tvSummary.text =
            "Jumlah cabai: ${d.total}\nSkor kematangan rata-rata: $skor\nWaktu inferensi: ${d.inferenceMs} ms"

        binding.tvClasses.text = listOf("Mentah", "Setengah Matang", "Matang", "Cacat")
            .joinToString("\n") { nama ->
                val h = item.hasilKelas.firstOrNull { it.kelas == nama }
                "$nama: ${h?.jumlah ?: 0} (${"%.0f".format(h?.persen ?: 0f)}%)"
            }

        val boxes = try {
            Gson().fromJson(d.boxesJson, Array<BoxRecord>::class.java)?.toList() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        binding.tvChilies.text = if (boxes.isEmpty()) "-" else boxes.mapIndexed { i, b ->
            val k = b.kematangan?.let { "kematangan ${"%.0f".format(it)}%" } ?: "skor tidak dihitung"
            "${i + 1}. ${b.kelas} - $k (keyakinan ${"%.2f".format(b.confidence)})"
        }.joinToString("\n")
    }

    private fun decodeScaled(path: String, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    companion object {
        const val EXTRA_ID = "deteksi_id"
        private const val MAX_SIDE = 1280
    }
}