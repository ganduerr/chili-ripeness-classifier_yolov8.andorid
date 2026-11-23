package com.skripsi.yolov8tflite

/**
 * Ringkasan satu citra/frame:
 * - jumlah cabai per kelas
 * - komposisi persen per kelas (dihitung atas SEMUA cabai terdeteksi, termasuk Cacat)
 * - skor kematangan rata-rata citra (rata-rata sederhana skor per cabai; Cacat tidak ikut)
 */
data class DetectionSummary(
    val total: Int,
    val mentah: Int,
    val setengahMatang: Int,
    val matang: Int,
    val cacat: Int,
    val averageRipeness: Float?   // null jika tidak ada cabai yang punya skor valid
) {
    private fun pct(n: Int) = if (total == 0) 0f else n * 100f / total

    val mentahPct get() = pct(mentah)
    val setengahMatangPct get() = pct(setengahMatang)
    val matangPct get() = pct(matang)
    val cacatPct get() = pct(cacat)

    fun toDisplayText(): String {
        if (total == 0) return "Tidak ada cabai terdeteksi"
        val avg = averageRipeness?.let { "%.0f".format(it) } ?: "-"
        return buildString {
            appendLine("Terdeteksi: $total cabai")
            appendLine("Mentah: $mentah (${"%.0f".format(mentahPct)}%)")
            appendLine("Setengah Matang: $setengahMatang (${"%.0f".format(setengahMatangPct)}%)")
            appendLine("Matang: $matang (${"%.0f".format(matangPct)}%)")
            appendLine("Cacat: $cacat (${"%.0f".format(cacatPct)}%)")
            append("Skor kematangan rata-rata: $avg%")
        }
    }
}

fun summarize(boxes: List<BoundingBox>): DetectionSummary {
    fun count(name: String) = boxes.count { it.clsName.equals(name, ignoreCase = true) }

    val scores = boxes
        .filter { !it.clsName.equals("Cacat", ignoreCase = true) && it.ripeness >= 0f }
        .map { it.ripeness }

    return DetectionSummary(
        total = boxes.size,
        mentah = count("Mentah"),
        setengahMatang = count("Setengah Matang"),
        matang = count("Matang"),
        cacat = count("Cacat"),
        averageRipeness = if (scores.isEmpty()) null else scores.average().toFloat()
    )
}