package com.skripsi.yolov8tflite

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.google.gson.Gson
import java.io.File
import kotlin.math.max

/**
 * Menggambar kotak (dan label bila diminta) pada foto, serta membaca ulang kotak dari data riwayat.
 * Foto di riwayat disimpan polos; kotak dan label digambar saat ditampilkan, sehingga bisa dinyalakan/dimatikan.
 */
object AnnotatedImage {

    /** Daftar kotak dari kolom boxesJson (koordinat 0-1 relatif terhadap foto). */
    fun boxesFromJson(json: String): List<BoundingBox> = try {
        Gson().fromJson(json, Array<BoxRecord>::class.java)
            ?.map { it.toBoundingBox() } ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    private fun BoxRecord.toBoundingBox() = BoundingBox(
        x1 = x1, y1 = y1, x2 = x2, y2 = y2,
        cx = (x1 + x2) / 2f, cy = (y1 + y2) / 2f,
        w = x2 - x1, h = y2 - y1,
        cnf = confidence, cls = 0, clsName = kelas,
        ripeness = kematangan ?: -1f
    )

    /** Foto lama (versi sebelumnya) sudah memuat kotak di dalam gambarnya; namanya diawali "deteksi_". */
    fun isLegacy(path: String): Boolean = File(path).name.startsWith("deteksi_")

    private fun colorFor(cls: String): Int = when (cls) {
        "Mentah" -> Color.parseColor("#20C073")
        "Setengah Matang" -> Color.parseColor("#FFA500")
        "Matang" -> Color.parseColor("#FF0000")
        "Cacat" -> Color.parseColor("#9C27B0")
        else -> Color.WHITE
    }

    /** Salinan [src] dengan kotak, dan label (kelas + skor) bila [showLabels] true. [textScale] memperbesar teks. */
    fun render(
        src: Bitmap,
        boxes: List<BoundingBox>,
        showLabels: Boolean,
        textScale: Float = 1f
    ): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val side = max(out.width, out.height).toFloat()

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (side / 400f).coerceAtLeast(2f)
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = side / 45f * textScale
        }
        val fm = textPaint.fontMetrics
        val textH = fm.descent - fm.ascent
        val pad = side / 300f + 3f

        boxes.forEachIndexed { index, b ->
            val color = colorFor(b.clsName)
            val left = b.x1 * out.width
            val top = b.y1 * out.height
            val right = b.x2 * out.width
            val bottom = b.y2 * out.height

            boxPaint.color = color
            canvas.drawRect(left, top, right, bottom, boxPaint)

            if (!showLabels) return@forEachIndexed

            val nama = "${index + 1}. ${b.clsName}"   // nomor sama dengan "Daftar cabai" di detail dan PDF
            val label = if (b.ripeness >= 0f) "$nama ${"%.0f".format(b.ripeness)}%" else nama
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