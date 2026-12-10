package com.skripsi.yolov8tflite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.min

// A4 dalam satuan poin (1/72 inci)
private const val PDF_W = 595
private const val PDF_H = 842
private const val PDF_MARGIN = 40f
private const val IMG_BOX = 220f

/** Mengelola halaman PDF: halaman baru, posisi vertikal, dan nomor halaman. */
private class PdfPageWriter(private val doc: PdfDocument) {
    private var pageNumber = 0
    private var page: PdfDocument.Page? = null
    var canvas: Canvas? = null
    var y = PDF_MARGIN

    private val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9f
        color = Color.GRAY
        textAlign = Paint.Align.CENTER
    }

    fun newPage() {
        finishPage()
        pageNumber++
        val info = PdfDocument.PageInfo.Builder(PDF_W, PDF_H, pageNumber).create()
        val p = doc.startPage(info)
        page = p
        canvas = p.canvas
        y = PDF_MARGIN
    }

    fun finishPage() {
        val p = page ?: return
        p.canvas.drawText("Halaman $pageNumber", PDF_W / 2f, PDF_H - 20f, footerPaint)
        doc.finishPage(p)
        page = null
        canvas = null
    }

    /** Pindah ke halaman baru bila sisa ruang kurang dari [height]. */
    fun ensure(height: Float) {
        if (y + height > PDF_H - PDF_MARGIN) newPage()
    }
}

object PdfExporter {

    private val CLASS_ORDER = listOf("Mentah", "Setengah Matang", "Matang", "Cacat")
    private val dateFmt = DateTimeFormatter.ofPattern("d MMM yyyy, HH.mm", Locale("id", "ID"))

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 16f; typeface = Typeface.DEFAULT_BOLD; color = Color.BLACK
    }
    private val h2Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f; typeface = Typeface.DEFAULT_BOLD; color = Color.BLACK
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f; color = Color.BLACK
    }
    private val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9f; color = Color.DKGRAY
    }
    private val linePaint = Paint().apply { color = Color.LTGRAY; strokeWidth = 1f }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * Membuat PDF berisi ringkasan dan detail tiap deteksi.
     * Harus dipanggil dari thread latar belakang. Mengembalikan berkas PDF di cache aplikasi.
     */
    fun export(context: Context, items: List<DeteksiLengkap>, rangeLabel: String): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }   // buang ekspor lama
        val file = File(dir, "riwayat_deteksi_${System.currentTimeMillis()}.pdf")

        val doc = PdfDocument()
        try {
            val w = PdfPageWriter(doc)
            w.newPage()
            drawSummary(w, items, rangeLabel)
            items.forEachIndexed { i, item -> drawDetection(w, i + 1, item) }
            w.finishPage()
            FileOutputStream(file).use { doc.writeTo(it) }
        } finally {
            doc.close()
        }
        return file
    }

    private fun line(w: PdfPageWriter, s: String, paint: Paint, extraGap: Float = 4f) {
        val h = paint.textSize + extraGap
        w.ensure(h)
        w.canvas!!.drawText(s, PDF_MARGIN, w.y + paint.textSize, paint)
        w.y += h
    }

    private fun separator(w: PdfPageWriter) {
        w.ensure(10f)
        w.canvas!!.drawLine(PDF_MARGIN, w.y, PDF_W - PDF_MARGIN, w.y, linePaint)
        w.y += 10f
    }

    private fun drawSummary(w: PdfPageWriter, items: List<DeteksiLengkap>, rangeLabel: String) {
        line(w, "Laporan Hasil Deteksi Kematangan Cabai Rawit Merah", titlePaint, 8f)
        line(w, "Rentang tanggal: $rangeLabel", bodyPaint)
        line(w, "Dicetak: ${dateFmt.format(Instant.now().atZone(ZoneId.systemDefault()))}", bodyPaint, 10f)
        separator(w)

        val totalChili = items.sumOf { it.deteksi.total }
        line(w, "Ringkasan", h2Paint, 6f)
        line(w, "Jumlah deteksi: ${items.size}", bodyPaint)
        line(w, "Total cabai terdeteksi: $totalChili", bodyPaint)
        line(w, "Komposisi seluruh deteksi:", bodyPaint)
        CLASS_ORDER.forEach { nama ->
            val n = items.sumOf { it.hasilKelas.firstOrNull { h -> h.kelas == nama }?.jumlah ?: 0 }
            val pct = if (totalChili == 0) 0f else n * 100f / totalChili
            line(w, "   $nama: $n (${"%.0f".format(pct)}%)", bodyPaint)
        }
        // Rata-rata seluruh cabai (bukan rata-rata per deteksi); Cacat dan cabai tanpa skor tidak ikut
        val scores = items.flatMap { parseBoxes(it.deteksi.boxesJson) }.mapNotNull { it.kematangan }
        val avg = if (scores.isEmpty()) "-" else "${"%.0f".format(scores.average())}%"
        line(w, "Skor kematangan rata-rata seluruh cabai: $avg", bodyPaint, 10f)
        separator(w)
    }

    private fun drawDetection(w: PdfPageWriter, no: Int, item: DeteksiLengkap) {
        val d = item.deteksi
        w.ensure(IMG_BOX + 40f)

        val mode = if (d.mode == "LIVE") "Live" else "Foto"
        val waktu = dateFmt.format(Instant.ofEpochMilli(d.createdAt).atZone(ZoneId.systemDefault()))
        line(w, "$no. $waktu ($mode)", h2Paint, 6f)

        val canvas = w.canvas!!
        val top = w.y
        var imageH = 40f

        val raw = decodeScaled(d.imagePath, 600)
        // Foto di riwayat polos: gambar kotak dan label (teks diperbesar agar terbaca di PDF).
        // Foto lama sudah memuat kotak, jadi dipakai apa adanya.
        val bmp = if (raw != null && !AnnotatedImage.isLegacy(d.imagePath)) {
            val annotated = AnnotatedImage.render(raw, AnnotatedImage.boxesFromJson(d.boxesJson), true, 1.8f)
            raw.recycle()
            annotated
        } else raw
        if (bmp != null) {
            val scale = min(IMG_BOX / bmp.width, IMG_BOX / bmp.height)
            val dw = bmp.width * scale
            val dh = bmp.height * scale
            canvas.drawBitmap(bmp, null, RectF(PDF_MARGIN, top, PDF_MARGIN + dw, top + dh), bitmapPaint)
            bmp.recycle()
            imageH = dh
        } else {
            canvas.drawText("Foto tidak ditemukan", PDF_MARGIN, top + bodyPaint.textSize, smallPaint)
        }

        // Ringkasan di sisi kanan foto
        var ty = top
        val tx = PDF_MARGIN + IMG_BOX + 15f
        fun side(s: String) {
            canvas.drawText(s, tx, ty + bodyPaint.textSize, bodyPaint)
            ty += bodyPaint.textSize + 4f
        }
        side("Jumlah cabai: ${d.total}")
        side("Skor rata-rata: " + (d.averageRipeness?.let { "${"%.0f".format(it)}%" } ?: "-"))
        ty += 6f
        CLASS_ORDER.forEach { nama ->
            val h = item.hasilKelas.firstOrNull { it.kelas == nama }
            side("$nama: ${h?.jumlah ?: 0} (${"%.0f".format(h?.persen ?: 0f)}%)")
        }

        w.y = top + maxOf(imageH, ty - top) + 10f

        // Daftar tiap cabai
        val boxes = parseBoxes(d.boxesJson)
        if (boxes.isNotEmpty()) {
            line(w, "Daftar cabai:", bodyPaint)
            boxes.forEachIndexed { i, b ->
                val skor = b.kematangan?.let { "kematangan ${"%.0f".format(it)}%" } ?: "skor tidak dihitung"
                line(w, "${i + 1}. ${b.kelas} - $skor (keyakinan ${"%.2f".format(b.confidence)})", smallPaint, 3f)
            }
        }
        w.y += 6f
        separator(w)
    }

    private fun parseBoxes(json: String): List<BoxRecord> = try {
        Gson().fromJson(json, Array<BoxRecord>::class.java)?.toList() ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    private fun decodeScaled(path: String, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}