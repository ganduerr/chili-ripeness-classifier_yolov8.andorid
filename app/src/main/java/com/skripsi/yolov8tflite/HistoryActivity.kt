package com.skripsi.yolov8tflite

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.datepicker.MaterialDatePicker
import skripsi.databinding.ActivityHistoryBinding
import skripsi.databinding.ItemHistoryBinding
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Daftar riwayat deteksi dengan filter rentang tanggal.
 * Tekan lama sebuah baris untuk masuk mode pilih: tombol Hapus dan Ekspor PDF bekerja pada data yang dipilih.
 */
class HistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistoryBinding
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    private var rangeStart: Long? = null
    private var rangeEnd: Long? = null
    private var rangeLabel: String = "Semua tanggal"
    private var currentItems: List<DeteksiLengkap> = emptyList()

    // id riwayat yang sedang dipilih (urutan dipertahankan)
    private val selectedIds = linkedSetOf<Long>()

    private val adapter = HistoryAdapter(
        onClick = { item ->
            if (selectedIds.isNotEmpty()) {
                toggleSelection(item.deteksi.id)
            } else {
                startActivity(
                    Intent(this@HistoryActivity, DetailActivity::class.java)
                        .putExtra(DetailActivity.EXTRA_ID, item.deteksi.id)
                )
            }
        },
        onLongClick = { item -> toggleSelection(item.deteksi.id) }
    )

    // Tombol Back keluar dari mode pilih dulu, baru menutup layar
    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitSelection()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        onBackPressedDispatcher.addCallback(this, backCallback)

        binding.recycler.layoutManager = LinearLayoutManager(this)
        binding.recycler.adapter = adapter

        binding.btnDate.setOnClickListener { showDatePicker() }
        binding.btnAll.setOnClickListener {
            rangeStart = null
            rangeEnd = null
            rangeLabel = "Semua tanggal"
            load()
        }
        binding.btnPdf.setOnClickListener { exportItems(currentItems, rangeLabel) }

        binding.btnCancel.setOnClickListener { exitSelection() }
        binding.btnSelectAll.setOnClickListener {
            // pilih semua hasil yang sedang tampil (mengikuti filter tanggal)
            selectedIds.addAll(currentItems.map { it.deteksi.id })
            updateSelectionUi()
        }
        binding.btnDeleteSelected.setOnClickListener { confirmDeleteSelected() }
        binding.btnPdfSelected.setOnClickListener {
            val chosen = currentItems.filter { it.deteksi.id in selectedIds }
            exportItems(chosen, "$rangeLabel (${chosen.size} hasil dipilih)")
        }
    }

    // Muat ulang tiap layar tampil, supaya riwayat yang dihapus di layar detail langsung hilang
    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }

    // ---------- Mode pilih ----------

    private fun toggleSelection(id: Long) {
        if (!selectedIds.add(id)) selectedIds.remove(id)
        updateSelectionUi()
    }

    private fun exitSelection() {
        selectedIds.clear()
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        val selecting = selectedIds.isNotEmpty()
        adapter.setSelection(selectedIds.toSet())
        binding.headerBar.visibility = if (selecting) View.GONE else View.VISIBLE
        binding.selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        binding.tvSelected.text = "${selectedIds.size} dari ${currentItems.size} dipilih"
        binding.btnSelectAll.isEnabled = selectedIds.size < currentItems.size
        backCallback.isEnabled = selecting
    }

    private fun confirmDeleteSelected() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Hapus ${ids.size} riwayat?")
            .setMessage("Hasil dan fotonya akan dihapus permanen.")
            .setPositiveButton("Hapus") { _, _ -> deleteIds(ids) }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun deleteIds(ids: List<Long>) {
        binding.btnDeleteSelected.isEnabled = false
        executor.execute {
            try {
                ids.forEach { HistoryRepository.delete(applicationContext, it) }
                runOnUiThread {
                    binding.btnDeleteSelected.isEnabled = true
                    Toast.makeText(this, "${ids.size} riwayat dihapus", Toast.LENGTH_SHORT).show()
                    selectedIds.clear()
                    load()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    binding.btnDeleteSelected.isEnabled = true
                    Toast.makeText(this, "Gagal menghapus: ${e.message}", Toast.LENGTH_LONG).show()
                    load()
                }
            }
        }
    }

    // ---------- Ekspor PDF ----------

    /** Membuat PDF dari [items], lalu membuka menu bagikan/simpan. */
    private fun exportItems(items: List<DeteksiLengkap>, label: String) {
        if (items.isEmpty()) {
            Toast.makeText(this, "Tidak ada data untuk diekspor", Toast.LENGTH_SHORT).show()
            return
        }
        setExportEnabled(false)
        executor.execute {
            try {
                val file = PdfExporter.export(applicationContext, items, label)
                runOnUiThread {
                    setExportEnabled(true)
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Bagikan atau simpan PDF"))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setExportEnabled(true)
                    Toast.makeText(this, "Gagal membuat PDF: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun setExportEnabled(enabled: Boolean) {
        binding.btnPdf.isEnabled = enabled
        binding.btnPdfSelected.isEnabled = enabled
    }

    // ---------- Filter tanggal dan muat data ----------

    private fun showDatePicker() {
        val picker = MaterialDatePicker.Builder.dateRangePicker()
            .setTitleText("Pilih rentang tanggal")
            .build()

        picker.addOnPositiveButtonClickListener { selection ->
            // Date picker mengembalikan tengah malam UTC; ubah ke hari penuh di zona waktu perangkat
            val zone = ZoneId.systemDefault()
            val startDate = Instant.ofEpochMilli(selection.first).atZone(ZoneOffset.UTC).toLocalDate()
            val endDate = Instant.ofEpochMilli(selection.second).atZone(ZoneOffset.UTC).toLocalDate()

            rangeStart = startDate.atStartOfDay(zone).toInstant().toEpochMilli()
            rangeEnd = endDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1

            val fmt = DateTimeFormatter.ofPattern("d MMM yyyy", Locale("id", "ID"))
            rangeLabel = if (startDate == endDate) fmt.format(startDate)
            else "${fmt.format(startDate)} - ${fmt.format(endDate)}"
            load()
        }
        picker.show(supportFragmentManager, "range")
    }

    private fun load() {
        val start = rangeStart
        val end = rangeEnd
        executor.execute {
            val dao = AppDatabase.get(applicationContext).deteksiDao()
            val data = if (start != null && end != null) dao.getByRange(start, end) else dao.getAll()
            runOnUiThread {
                currentItems = data
                adapter.submit(data)
                // buang pilihan yang datanya sudah tidak ada (mis. setelah filter berubah atau dihapus)
                selectedIds.retainAll(data.map { it.deteksi.id }.toSet())
                updateSelectionUi()
                binding.tvEmpty.visibility = if (data.isEmpty()) View.VISIBLE else View.GONE
                binding.tvRange.text = "$rangeLabel - ${data.size} hasil"
            }
        }
    }
}

private class HistoryAdapter(
    private val onClick: (DeteksiLengkap) -> Unit,
    private val onLongClick: (DeteksiLengkap) -> Unit
) : RecyclerView.Adapter<HistoryAdapter.VH>() {

    private var items: List<DeteksiLengkap> = emptyList()
    private var selected: Set<Long> = emptySet()
    private val dateFmt = DateTimeFormatter.ofPattern("d MMM yyyy, HH.mm", Locale("id", "ID"))

    fun submit(newItems: List<DeteksiLengkap>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun setSelection(ids: Set<Long>) {
        selected = ids
        notifyDataSetChanged()
    }

    class VH(val b: ItemHistoryBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val d = item.deteksi

        holder.itemView.setOnClickListener { onClick(item) }
        holder.itemView.setOnLongClickListener {
            onLongClick(item)
            true
        }
        // Baris yang dipilih diberi latar biru muda
        holder.b.root.setBackgroundColor(
            if (d.id in selected) Color.parseColor("#BBDEFB") else Color.parseColor("#F2F2F2")
        )

        holder.b.tvDate.text = dateFmt.format(
            Instant.ofEpochMilli(d.createdAt).atZone(ZoneId.systemDefault())
        )

        val mode = if (d.mode == "LIVE") "Live" else "Foto"
        val score = d.averageRipeness?.let { " | skor rata-rata ${"%.0f".format(it)}%" } ?: ""
        holder.b.tvInfo.text = "$mode | ${d.total} cabai$score"

        val order = listOf("Mentah", "Setengah Matang", "Matang", "Cacat")
        holder.b.tvClasses.text = order.joinToString(" | ") { nama ->
            val jumlah = item.hasilKelas.firstOrNull { it.kelas == nama }?.jumlah ?: 0
            "$nama $jumlah"
        }

        // Thumbnail kecil (1/8 ukuran) supaya ringan
        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
        holder.b.ivThumb.setImageBitmap(BitmapFactory.decodeFile(d.imagePath, opts))
    }
}