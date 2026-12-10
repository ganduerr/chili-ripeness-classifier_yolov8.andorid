package com.skripsi.yolov8tflite

import android.content.Context
import android.graphics.Bitmap
import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream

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
     * Menyimpan foto polos (tanpa kotak) ke penyimpanan internal aplikasi dan datanya ke Room.
     * Kotak dan label digambar saat ditampilkan (layar detail dan PDF) dari data di boxesJson.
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
        val file = File(dir, "foto_$now.jpg")
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }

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

    /** Menghapus satu riwayat beserta fotonya. Panggil dari thread latar belakang. */
    fun delete(context: Context, id: Long) {
        val dao = AppDatabase.get(context).deteksiDao()
        val item = dao.getById(id)
        dao.deleteById(id)   // hasil_kelas ikut terhapus (ON DELETE CASCADE)
        item?.let { File(it.deteksi.imagePath).delete() }
    }
}