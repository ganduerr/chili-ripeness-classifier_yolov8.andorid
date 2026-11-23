package com.skripsi.yolov8tflite

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction

/** Satu kali hasil deteksi (foto atau live) yang disimpan ke riwayat. */
@Entity(tableName = "deteksi", indices = [Index("createdAt")])
data class Deteksi(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val createdAt: Long,              // waktu simpan (epoch ms)
    val mode: String,                 // "FOTO" atau "LIVE"
    val imagePath: String,            // lokasi JPEG berisi kotak deteksi
    val total: Int,                   // jumlah cabai terdeteksi
    val averageRipeness: Float?,      // skor kematangan rata-rata (0-100), null jika tidak ada
    val inferenceMs: Long,
    val boxesJson: String             // daftar cabai (kelas, confidence, skor, kotak) dalam JSON (Gson)
)

/** Jumlah dan komposisi persen per kelas untuk satu deteksi. */
@Entity(
    tableName = "hasil_kelas",
    foreignKeys = [ForeignKey(
        entity = Deteksi::class,
        parentColumns = ["id"],
        childColumns = ["deteksiId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("deteksiId")]
)
data class HasilKelas(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val deteksiId: Long,
    val kelas: String,
    val jumlah: Int,
    val persen: Float
)

/** Deteksi beserta hasil per kelasnya (dipakai layar riwayat dan PDF). */
data class DeteksiLengkap(
    @Embedded val deteksi: Deteksi,
    @Relation(parentColumn = "id", entityColumn = "deteksiId")
    val hasilKelas: List<HasilKelas>
)

@Dao
abstract class DeteksiDao {
    @Insert
    abstract fun insertDeteksi(deteksi: Deteksi): Long

    @Insert
    abstract fun insertHasilKelas(list: List<HasilKelas>)

    @Transaction
    open fun insertLengkap(deteksi: Deteksi, hasil: List<HasilKelas>): Long {
        val id = insertDeteksi(deteksi)
        insertHasilKelas(hasil.map { it.copy(deteksiId = id) })
        return id
    }

    @Transaction
    @Query("SELECT * FROM deteksi ORDER BY createdAt DESC")
    abstract fun getAll(): List<DeteksiLengkap>

    @Transaction
    @Query("SELECT * FROM deteksi WHERE id = :id")
    abstract fun getById(id: Long): DeteksiLengkap?

    @Query("DELETE FROM deteksi WHERE id = :id")
    abstract fun deleteById(id: Long)

    @Transaction
    @Query("SELECT * FROM deteksi WHERE createdAt BETWEEN :startMs AND :endMs ORDER BY createdAt DESC")
    abstract fun getByRange(startMs: Long, endMs: Long): List<DeteksiLengkap>
}

@Database(entities = [Deteksi::class, HasilKelas::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun deteksiDao(): DeteksiDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "chili.db"
                ).build().also { instance = it }
            }
    }
}