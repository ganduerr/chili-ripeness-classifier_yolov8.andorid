package com.skripsi.yolov8tflite

import android.content.Context
import org.tensorflow.lite.support.metadata.MetadataExtractor
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.MappedByteBuffer
import org.json.JSONObject

object MetaData {

    fun extractNamesFromMetadata(model: MappedByteBuffer): List<String> {
        val extractor = try {
            MetadataExtractor(model)
        } catch (_: Exception) {
            return emptyList()
        }

        // Ultralytics 8.4.x: nama kelas ada di metadata.json ({"names": {"0": "...", ...}})
        try {
            val text = extractor.getAssociatedFile("metadata.json")
                ?.bufferedReader()?.use { it.readText() }
            if (text != null) {
                val names = JSONObject(text).optJSONObject("names")
                if (names != null) {
                    return names.keys().asSequence()
                        .map { it.toInt() }
                        .sorted()
                        .map { names.getString(it.toString()) }
                        .toList()
                }
            }
        } catch (_: Exception) {
        }

        // Ultralytics lama: temp_meta.txt
        try {
            val inputStream = extractor.getAssociatedFile("temp_meta.txt")
            val metadata = inputStream?.bufferedReader()?.use { it.readText() } ?: return emptyList()

            val regex = Regex("'names': \\{(.*?)\\}", RegexOption.DOT_MATCHES_ALL)

            val match = regex.find(metadata)
            val namesContent = match?.groups?.get(1)?.value ?: return emptyList()

            val regex2 = Regex("\"([^\"]*)\"|'([^']*)'")
            val match2 = regex2.findAll(namesContent)
            return match2.map { it.groupValues[1].ifEmpty { it.groupValues[2] }}.toList()
        } catch (_: Exception) {
            return emptyList()
        }
    }

    fun extractNamesFromLabelFile(context: Context, labelPath: String): List<String> {
        val labels = mutableListOf<String>()
        try {
            val inputStream: InputStream = context.assets.open(labelPath)
            val reader = BufferedReader(InputStreamReader(inputStream))

            var line: String? = reader.readLine()
            while (line != null && line != "") {
                labels.add(line)
                line = reader.readLine()
            }

            reader.close()
            inputStream.close()
            return labels
        } catch (e: IOException) {
            return emptyList()
        }
    }


    val TEMP_CLASSES = List(1000) { "class${it + 1}" }
}