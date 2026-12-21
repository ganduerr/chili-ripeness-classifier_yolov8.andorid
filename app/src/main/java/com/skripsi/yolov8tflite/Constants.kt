package com.skripsi.yolov8tflite

import android.content.Context

object Constants {
    const val MODEL_PATH = "best_int8.tflite"
    val LABELS_PATH = "labels.txt"

    private const val PREFS_NAME = "yolo_model_prefs"
    private const val KEY_SELECTED_MODEL = "selected_model"

    /** Mengambil semua file .tflite yang ada di folder assets/ secara otomatis. */
    fun listAvailableModels(context: Context): List<String> {
        val files = try {
            context.assets.list("")
                ?.filter { it.endsWith(".tflite", ignoreCase = true) }
                ?.sorted()
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        return if (files.isEmpty()) listOf(MODEL_PATH) else files
    }

    /** Mengambil model yang terakhir dipilih user (tersimpan antar layar & sesi). */
    fun getSelectedModel(context: Context): String {
        val available = listAvailableModels(context)
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SELECTED_MODEL, MODEL_PATH)
        return if (saved != null && saved in available) {
            saved
        } else if (MODEL_PATH in available) {
            MODEL_PATH
        } else {
            available.first()
        }
    }

    /** Menyimpan pilihan model agar otomatis sinkron antara Mode Foto dan Mode Live. */
    fun setSelectedModel(context: Context, modelName: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SELECTED_MODEL, modelName)
            .apply()
    }
}