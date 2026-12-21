package com.skripsi.yolov8tflite

import android.graphics.Bitmap
import kotlin.math.floor
import kotlin.math.roundToInt

// Hasil kalibrasi (skala hue OpenCV 0-179), lihat BAB 4
private const val SAT_MIN = 77      // S >= 77 (skala 0-255)
private const val VAL_MIN = 51      // V >= 51 (skala 0-255)

private fun isMerah(h: Int) = h in 0..7 || h in 177..179
private fun isOranye(h: Int) = h in 9..23
private fun isHijau(h: Int) = h in 25..36

// Porsi bagian tengah kotak yang dipakai untuk menghitung skor (0.9 = 90% lebar dan 90% tinggi)
private const val CENTER_RATIO = 0.9f

private const val WEIGHT_HIJAU = 0.0f
private const val WEIGHT_ORANYE = 0.5f
private const val WEIGHT_MERAH = 1.0f

// Pengaturan pra-pemrosesan pencahayaan khusus analisis HSV (tidak mengubah input YOLO)
private const val USE_GRAY_WORLD = true
private const val USE_CLAHE = true
private const val GW_GAIN_MIN = 0.8f    // Batas gain agar frame penuh cabai merah/hijau tidak terdistorsi
private const val GW_GAIN_MAX = 1.25f
private const val CLAHE_CLIP_LIMIT = 2.0f
private const val CLAHE_TILES = 8       // Grid 8x8 standar OpenCV CLAHE
private const val HSV_MAX_SIDE = 640    // Batasi sisi terpanjang agar proses cepat di Mode Foto & Live

/**
 * Hasil pra-pemrosesan satu frame untuk analisis HSV:
 * - rgbPixels: piksel ARGB setelah Gray World White Balance
 * - vPlane: channel kecerahan V (0-255) setelah CLAHE (Hue & Saturation tetap terjaga)
 */
class PreprocessedHsvFrame(
    val width: Int,
    val height: Int,
    val rgbPixels: IntArray,
    val vPlane: IntArray
)

/**
 * Menjalankan Gray World White Balance (global frame, gain dibatasi) + CLAHE pada channel V
 * satu kali per frame agar efisien saat banyak cabai terdeteksi dalam satu gambar.
 */
fun preprocessForHsv(bitmap: Bitmap): PreprocessedHsvFrame {
    val maxSide = maxOf(bitmap.width, bitmap.height)
    val workingBitmap = if (maxSide > HSV_MAX_SIDE) {
        val scale = HSV_MAX_SIDE.toFloat() / maxSide
        val newW = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val newH = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    } else {
        bitmap
    }

    val w = workingBitmap.width
    val h = workingBitmap.height
    val count = w * h
    val pixels = IntArray(count)
    workingBitmap.getPixels(pixels, 0, w, 0, 0, w, h)
    if (workingBitmap !== bitmap) {
        workingBitmap.recycle()
    }

    // 1. Gray World White Balance pada seluruh frame (dengan clamping gain)
    if (USE_GRAY_WORLD && count > 0) {
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (i in 0 until count) {
            val p = pixels[i]
            sumR += (p shr 16) and 0xFF
            sumG += (p shr 8) and 0xFF
            sumB += p and 0xFF
        }
        val meanR = sumR.toDouble() / count
        val meanG = sumG.toDouble() / count
        val meanB = sumB.toDouble() / count
        val meanGray = (meanR + meanG + meanB) / 3.0

        val gainR = if (meanR > 1.0) (meanGray / meanR).toFloat().coerceIn(GW_GAIN_MIN, GW_GAIN_MAX) else 1f
        val gainG = if (meanG > 1.0) (meanGray / meanG).toFloat().coerceIn(GW_GAIN_MIN, GW_GAIN_MAX) else 1f
        val gainB = if (meanB > 1.0) (meanGray / meanB).toFloat().coerceIn(GW_GAIN_MIN, GW_GAIN_MAX) else 1f

        val lutR = IntArray(256) { (it * gainR).roundToInt().coerceIn(0, 255) }
        val lutG = IntArray(256) { (it * gainG).roundToInt().coerceIn(0, 255) }
        val lutB = IntArray(256) { (it * gainB).roundToInt().coerceIn(0, 255) }

        for (i in 0 until count) {
            val p = pixels[i]
            val r = lutR[(p shr 16) and 0xFF]
            val g = lutG[(p shr 8) and 0xFF]
            val b = lutB[p and 0xFF]
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    // 2. Ekstrak channel V (Value = max(R, G, B)) lalu terapkan CLAHE hanya pada V
    val vRaw = IntArray(count)
    for (i in 0 until count) {
        val p = pixels[i]
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        vRaw[i] = maxOf(r, g, b)
    }

    val vEnhanced = if (USE_CLAHE && w >= CLAHE_TILES && h >= CLAHE_TILES) {
        applyClahe(vRaw, w, h, CLAHE_TILES, CLAHE_TILES, CLAHE_CLIP_LIMIT)
    } else {
        vRaw
    }

    return PreprocessedHsvFrame(w, h, pixels, vEnhanced)
}

/**
 * CLAHE (Contrast Limited Adaptive Histogram Equalization) murni Kotlin pada satu channel (0-255).
 * Menggunakan grid tile + clip limit + interpolasi bilinear antar pusat tile (setara OpenCV CLAHE).
 */
private fun applyClahe(
    src: IntArray,
    width: Int,
    height: Int,
    tilesX: Int,
    tilesY: Int,
    clipLimit: Float
): IntArray {
    val luts = Array(tilesY) { Array(tilesX) { IntArray(256) } }
    val hist = IntArray(256)

    for (ty in 0 until tilesY) {
        val y0 = ty * height / tilesY
        val y1 = (ty + 1) * height / tilesY
        for (tx in 0 until tilesX) {
            val x0 = tx * width / tilesX
            val x1 = (tx + 1) * width / tilesX
            val tilePixels = (x1 - x0) * (y1 - y0)
            if (tilePixels <= 0) continue

            hist.fill(0)
            for (y in y0 until y1) {
                val rowOff = y * width
                for (x in x0 until x1) {
                    hist[src[rowOff + x]]++
                }
            }

            // Clip histogram & redistribusi kelebihan secara merata
            val limit = maxOf(1, (clipLimit * tilePixels / 256f).roundToInt())
            var excess = 0
            for (i in 0 until 256) {
                if (hist[i] > limit) {
                    excess += hist[i] - limit
                    hist[i] = limit
                }
            }
            val avgInc = excess / 256
            val rem = excess % 256
            for (i in 0 until 256) {
                hist[i] += avgInc
            }
            if (rem > 0) {
                val step = maxOf(1, 256 / rem)
                var left = rem
                var idx = 0
                while (left > 0 && idx < 256) {
                    hist[idx]++
                    left--
                    idx += step
                }
                var k = 0
                while (left > 0 && k < 256) {
                    hist[k]++
                    left--
                    k++
                }
            }

            // Bangun LUT dari CDF tile
            val lut = luts[ty][tx]
            var cdf = 0L
            for (i in 0 until 256) {
                cdf += hist[i]
                lut[i] = ((cdf * 255L) / tilePixels).toInt().coerceIn(0, 255)
            }
        }
    }

    // Interpolasi bilinear antar 4 pusat tile terdekat
    val dst = IntArray(width * height)
    val tileW = width.toFloat() / tilesX
    val tileH = height.toFloat() / tilesY

    for (y in 0 until height) {
        val fy = (y + 0.5f) / tileH - 0.5f
        val ty1 = floor(fy).toInt().coerceIn(0, tilesY - 1)
        val ty2 = (ty1 + 1).coerceIn(0, tilesY - 1)
        val ay = (fy - ty1).coerceIn(0f, 1f)
        val invAy = 1f - ay

        val rowTop = luts[ty1]
        val rowBot = luts[ty2]
        val rowOff = y * width

        for (x in 0 until width) {
            val fx = (x + 0.5f) / tileW - 0.5f
            val tx1 = floor(fx).toInt().coerceIn(0, tilesX - 1)
            val tx2 = (tx1 + 1).coerceIn(0, tilesX - 1)
            val ax = (fx - tx1).coerceIn(0f, 1f)
            val invAx = 1f - ax

            val v = src[rowOff + x]
            val top = rowTop[tx1][v] * invAx + rowTop[tx2][v] * ax
            val bot = rowBot[tx1][v] * invAx + rowBot[tx2][v] * ax
            dst[rowOff + x] = (top * invAy + bot * ay).roundToInt().coerceIn(0, 255)
        }
    }

    return dst
}

/**
 * Skor kematangan satu cabai (0-100) dari frame yang sudah diproses Gray World + CLAHE:
 * (P_hijau x 0.0 + P_oranye x 0.5 + P_merah x 1.0) x 100
 * dengan P_k = n_k / N, N = piksel yang jatuh di salah satu dari tiga rentang hue.
 * Piksel di luar rentang (latar, bayangan, S/V terlalu rendah) tidak dihitung.
 *
 * Mengembalikan -1 jika tidak ada piksel valid (skor tidak dapat dihitung).
 */
fun calculateRipenessScore(frame: PreprocessedHsvFrame, box: BoundingBox): Float {
    val cx = (box.x1 + box.x2) / 2f
    val cy = (box.y1 + box.y2) / 2f
    val halfW = (box.x2 - box.x1) * CENTER_RATIO / 2f
    val halfH = (box.y2 - box.y1) * CENTER_RATIO / 2f

    val left = ((cx - halfW) * frame.width).toInt().coerceIn(0, frame.width - 1)
    val top = ((cy - halfH) * frame.height).toInt().coerceIn(0, frame.height - 1)
    val right = ((cx + halfW) * frame.width).toInt().coerceIn(left + 1, frame.width)
    val bottom = ((cy + halfH) * frame.height).toInt().coerceIn(top + 1, frame.height)

    val pixels = frame.rgbPixels
    val vPlane = frame.vPlane
    val stride = frame.width

    var nHijau = 0
    var nOranye = 0
    var nMerah = 0

    for (y in top until bottom) {
        val rowOff = y * stride
        for (x in left until right) {
            val idx = rowOff + x
            val vEnhanced = vPlane[idx]
            if (vEnhanced < VAL_MIN) continue

            val p = pixels[idx]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF

            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val d = max - min
            if (max == 0 || d == 0) continue

            // Scaling RGB dengan (vEnhanced / max) tidak mengubah Hue dan Saturation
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
    }

    val n = nHijau + nOranye + nMerah
    if (n == 0) return -1f

    val score = (nHijau * WEIGHT_HIJAU + nOranye * WEIGHT_ORANYE + nMerah * WEIGHT_MERAH) / n * 100f
    return score.coerceIn(0f, 100f)
}

/** Overload kompatibilitas jika dipanggil langsung dengan Bitmap. */
fun calculateRipenessScore(bitmap: Bitmap, box: BoundingBox): Float {
    return calculateRipenessScore(preprocessForHsv(bitmap), box)
}