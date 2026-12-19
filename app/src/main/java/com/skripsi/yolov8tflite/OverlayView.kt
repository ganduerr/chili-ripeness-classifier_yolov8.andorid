package com.skripsi.yolov8tflite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import skripsi.R
import kotlin.math.max

class OverlayView(context: Context?, attrs: AttributeSet?) : View(context, attrs) {

    private var results = listOf<BoundingBox>()
    private var boxPaint = Paint()
    private var textBackgroundPaint = Paint()
    private var textPaint = Paint()
    private var detailPaint = Paint()

    /** Label (nama kelas dan skor) tampil hanya jika true; bawaannya hanya kotak. */
    var showLabels: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var bounds = Rect()
    private var detailBounds = Rect()

    init {
        initPaints()
    }

    fun clear() {
        results = listOf()
        textPaint.reset()
        detailPaint.reset()
        textBackgroundPaint.reset()
        boxPaint.reset()
        invalidate()
        initPaints()
    }

    private fun initPaints() {
        textBackgroundPaint.color = Color.BLACK
        textBackgroundPaint.style = Paint.Style.FILL
        textBackgroundPaint.textSize = 25f

        textPaint.color = Color.WHITE
        textPaint.style = Paint.Style.FILL
        textPaint.textSize = 25f

        detailPaint.color = Color.WHITE
        detailPaint.style = Paint.Style.FILL
        detailPaint.textSize = 17f

        boxPaint.color = ContextCompat.getColor(context!!, R.color.bounding_box_color)
        boxPaint.strokeWidth = 1.5f * resources.displayMetrics.density
        boxPaint.isAntiAlias = true
        boxPaint.style = Paint.Style.STROKE
    }

    override fun draw(canvas: Canvas) {
        super.draw(canvas)

        var nomor = 0   // nomor urut kotak (1, 2, 3, ...), sama dengan nomor di "Daftar cabai" pada detail dan PDF
        results.forEach {
            nomor++
            val left = it.x1 * width
            val top = it.y1 * height
            val right = it.x2 * width
            val bottom = it.y2 * height

            // Tentukan warna berdasarkan kelas
            val boxColor = when (it.clsName) {
                "Mentah" -> Color.parseColor("#20C073")           // Hijau mint
                "Setengah Matang" -> Color.parseColor("#FFA500")  // Oranye
                "Matang" -> Color.parseColor("#FF0000")           // Merah terang
                "Cacat" -> Color.parseColor("#9C27B0")            // Ungu
                else -> Color.WHITE
            }
            boxPaint.color = boxColor
            textBackgroundPaint.color = boxColor

            canvas.drawRect(left, top, right, bottom, boxPaint)

            if (!showLabels) return@forEach

            // Baris 1: label kelas dari YOLO
            // Baris 2: skor kematangan 0-100 dari HSV (tidak ada untuk Cacat atau jika tanpa piksel valid)
            val title = "$nomor. ${it.clsName}"
            val detail = if (it.ripeness >= 0f) "Kematangan ${pct(it.ripeness)}" else null

            textBackgroundPaint.getTextBounds(title, 0, title.length, bounds)
            val titleH = bounds.height()
            var boxW = bounds.width().toFloat()
            var boxH = titleH.toFloat()
            var detailH = 0
            if (detail != null) {
                detailPaint.getTextBounds(detail, 0, detail.length, detailBounds)
                detailH = detailBounds.height()
                boxW = max(boxW, detailBounds.width().toFloat())
                boxH += DETAIL_GAP + detailH
            }

            canvas.drawRect(
                left,
                top,
                left + boxW + BOUNDING_RECT_TEXT_PADDING,
                top + boxH + BOUNDING_RECT_TEXT_PADDING,
                textBackgroundPaint
            )
            canvas.drawText(title, left, top + titleH, textPaint)
            if (detail != null) {
                canvas.drawText(detail, left, top + titleH + DETAIL_GAP + detailH, detailPaint)
            }
        }
    }

    private fun pct(v: Float) = "%.0f%%".format(v)

    fun setResults(boundingBoxes: List<BoundingBox>) {
        results = boundingBoxes
        invalidate()
    }

    companion object {
        private const val BOUNDING_RECT_TEXT_PADDING = 8
        private const val DETAIL_GAP = 10
    }
}