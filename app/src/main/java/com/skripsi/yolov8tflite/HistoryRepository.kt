package com.skripsi.yolov8tflite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

/** Satu cabai di dalam kolom boxesJson. */
data class BoxRecord(
    val kelas: String,
    val confidence: Float,
    val kematangan: Float?,   // null untuk Cacat atau jika tidak ada piksel valid
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float
)

object HistoryRepository {

    /**
     * Menyimpan foto berkotak ke penyimpanan internal aplikasi dan datanya ke Room.
     * Harus dipanggil dari thread latar belakang. Mengembalikan id deteksi.
     */
    fun save(
        context: Context,
        bitmap: Bitmap,
        boxes: List<BoundingBox>,
        inferenceMs: Long,
        mode: String
    ): Long {
        val now = System.currentTimeMillis()

        val dir = File(context.filesDir, "history").apply { mkdirs() }
        val file = File(dir, "deteksi_$now.jpg")
        val annotated = renderAnnotated(bitmap, boxes)
        try {
            FileOutputStream(file).use { annotated.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } finally {
            annotated.recycle()
        }

        val summary = summarize(boxes)
        val records = boxes.map {
            BoxRecord(
                kelas = it.clsName,
                confidence = it.cnf,
                kematangan = if (it.ripeness >= 0f) it.ripeness else null,
                x1 = it.x1, y1 = it.y1, x2 = it.x2, y2 = it.y2
            )
        }

        val deteksi = Deteksi(
            createdAt = now,
            mode = mode,
            imagePath = file.absolutePath,
            total = summary.total,
            averageRipeness = summary.averageRipeness,
            inferenceMs = inferenceMs,
            boxesJson = Gson().toJson(records)
        )
        val hasil = listOf(
            HasilKelas(deteksiId = 0, kelas = "Mentah", jumlah = summary.mentah, persen = summary.mentahPct),
            HasilKelas(deteksiId = 0, kelas = "Setengah Matang", jumlah = summary.setengahMatang, persen = summary.setengahMatangPct),
            HasilKelas(deteksiId = 0, kelas = "Matang", jumlah = summary.matang, persen = summary.matangPct),
            HasilKelas(deteksiId = 0, kelas = "Cacat", jumlah = summary.cacat, persen = summary.cacatPct)
        )

        return AppDatabase.get(context).deteksiDao().insertLengkap(deteksi, hasil)
    }

    /** Menghapus satu riwayat beserta foto berkotaknya. Panggil dari thread latar belakang. */
    fun delete(context: Context, id: Long) {
        val dao = AppDatabase.get(context).deteksiDao()
        val item = dao.getById(id)
        dao.deleteById(id)   // hasil_kelas ikut terhapus (ON DELETE CASCADE)
        item?.let { File(it.deteksi.imagePath).delete() }
    }

    private fun colorFor(cls: String): Int = when (cls) {
        "Mentah" -> Color.parseColor("#20C073")
        "Setengah Matang" -> Color.parseColor("#FFA500")
        "Matang" -> Color.parseColor("#FF0000")
        "Cacat" -> Color.parseColor("#9C27B0")
        else -> Color.WHITE
    }

    /** Menggambar kotak dan label (kelas + skor) pada salinan bitmap. */
    private fun renderAnnotated(src: Bitmap, boxes: List<BoundingBox>): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val side = max(out.width, out.height).toFloat()

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = side / 200f
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = side / 45f
        }
        val fm = textPaint.fontMetrics
        val textH = fm.descent - fm.ascent
        val pad = side / 300f + 3f

        boxes.forEach { b ->
            val color = colorFor(b.clsName)
            val left = b.x1 * out.width
            val top = b.y1 * out.height
            val right = b.x2 * out.width
            val bottom = b.y2 * out.height

            boxPaint.color = color
            canvas.drawRect(left, top, right, bottom, boxPaint)

            val label = if (b.ripeness >= 0f) "${b.clsName} ${"%.0f".format(b.ripeness)}%" else b.clsName
            val labelW = textPaint.measureText(label) + 2 * pad
            val labelH = textH + 2 * pad
            val labelTop = if (top - labelH >= 0f) top - labelH else top

            bgPaint.color = color
            canvas.drawRect(left, labelTop, left + labelW, labelTop + labelH, bgPaint)
            canvas.drawText(label, left + pad, labelTop + pad - fm.ascent, textPaint)
        }
        return out
    }
}