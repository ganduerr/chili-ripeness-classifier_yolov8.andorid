package com.skripsi.yolov8tflite

import android.graphics.Bitmap
import kotlin.math.roundToInt

// Hasil kalibrasi (skala hue OpenCV 0-179), lihat BAB 4
private const val SAT_MIN = 77      // S >= 77 (skala 0-255)
private const val VAL_MIN = 51      // V >= 51 (skala 0-255)

private fun isMerah(h: Int) = h in 0..7 || h in 177..179
private fun isOranye(h: Int) = h in 8..23
private fun isHijau(h: Int) = h in 24..36

// Porsi bagian tengah kotak yang dipakai untuk menghitung skor (0.6 = 60% lebar dan 60% tinggi)
private const val CENTER_RATIO = 0.9f

private const val WEIGHT_HIJAU = 0.0f
private const val WEIGHT_ORANYE = 0.66f
private const val WEIGHT_MERAH = 1.0f

/**
 * Skor kematangan satu cabai (0-100):
 * (P_hijau x 0.0 + P_oranye x 0.5 + P_merah x 1.0) x 100
 * dengan P_k = n_k / N, N = piksel yang jatuh di salah satu dari tiga rentang hue.
 * Piksel di luar rentang (latar, bayangan, S/V terlalu rendah) tidak dihitung.
 *
 * Mengembalikan -1 jika tidak ada piksel valid (skor tidak dapat dihitung).
 */
fun calculateRipenessScore(bitmap: Bitmap, box: BoundingBox): Float {
    // Hanya bagian tengah kotak yang dihitung (CENTER_RATIO dari lebar dan tinggi), supaya
    // latar dan cabai tetangga di tepi kotak tidak ikut memengaruhi skor.
    val cx = (box.x1 + box.x2) / 2f
    val cy = (box.y1 + box.y2) / 2f
    val halfW = (box.x2 - box.x1) * CENTER_RATIO / 2f
    val halfH = (box.y2 - box.y1) * CENTER_RATIO / 2f

    val left = ((cx - halfW) * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
    val top = ((cy - halfH) * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
    val right = ((cx + halfW) * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
    val bottom = ((cy + halfH) * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
    val w = right - left
    val h = bottom - top

    val pixels = IntArray(w * h)
    bitmap.getPixels(pixels, 0, w, left, top, w, h)

    var nHijau = 0
    var nOranye = 0
    var nMerah = 0

    for (p in pixels) {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF

        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val d = max - min
        if (max < VAL_MIN || d == 0) continue
        val sat = (255f * d / max).roundToInt()
        if (sat < SAT_MIN) continue

        // RGB -> hue skala OpenCV (0-179), sama dengan cv2.cvtColor
        var hue = when (max) {
            r -> 30f * (g - b) / d
            g -> 60f + 30f * (b - r) / d
            else -> 120f + 30f * (r - g) / d
        }
        if (hue < 0f) hue += 180f
        val hueInt = hue.roundToInt() % 180

        when {
            isMerah(hueInt) -> nMerah++
            isOranye(hueInt) -> nOranye++
            isHijau(hueInt) -> nHijau++
        }
    }

    val n = nHijau + nOranye + nMerah
    if (n == 0) return -1f

    val score = (nHijau * WEIGHT_HIJAU + nOranye * WEIGHT_ORANYE + nMerah * WEIGHT_MERAH) / n * 100f
    return score.coerceIn(0f, 100f)
}