package com.example.shanji.dev.data

import android.graphics.BitmapFactory
import android.util.AtomicFile
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal data class RecordingMediaItem(
    val id: String,
    val title: String,
    val coordinate: Wgs84Coordinate,
    val photo: File?,
)

/** Local recording attachments keyed by the session ID, which becomes the saved activity ID. */
internal class RecordingMedia(filesDir: File, sessionId: String) {
    private val folder = File(filesDir, "recording-media/${UUID.fromString(sessionId)}")

    fun read(): List<RecordingMediaItem> = folder.listFiles().orEmpty()
        .filter { it.extension == "json" }.sortedBy { it.name }.mapNotNull { file ->
            runCatching {
                val entry = JSONObject(AtomicFile(file).readFully().toString(Charsets.UTF_8))
                val photo = File(folder, "${file.nameWithoutExtension}.jpg").takeIf { entry.getBoolean("photo") }
                RecordingMediaItem(file.nameWithoutExtension, entry.getString("title"),
                    Wgs84Coordinate(entry.getDouble("lat"), entry.getDouble("lon")), photo)
            }.getOrNull()
        }

    fun add(title: String, coordinate: Wgs84Coordinate, capture: File? = null) {
        check(folder.isDirectory || folder.mkdirs())
        val id = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
        val image = File(folder, "$id.jpg")
        val entry = AtomicFile(File(folder, "$id.json"))
        try {
            if (capture != null) {
                val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(capture.path, dimensions)
                require(dimensions.outWidth > 0 && dimensions.outHeight > 0)
                capture.inputStream().use { input ->
                    image.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
                }
            }
            val json = JSONObject().put("title", title).put("lat", coordinate.latitudeDeg)
                .put("lon", coordinate.longitudeDeg).put("photo", capture != null)
            val stream = entry.startWrite()
            try {
                stream.write(json.toString().toByteArray(Charsets.UTF_8))
                entry.finishWrite(stream)
            } catch (failure: Exception) {
                entry.failWrite(stream)
                throw failure
            }
        } catch (failure: Exception) {
            image.delete()
            throw failure
        }
    }

    /** Called only after the corresponding completed recording has been deleted. */
    fun deleteSavedItems(): Boolean {
        if (!folder.exists()) return true
        if (folder.canonicalFile != folder.absoluteFile) return false
        read().forEach { item ->
            val metadata = File(folder, "${item.id}.json")
            if (metadata.canonicalFile != metadata.absoluteFile ||
                item.photo?.let { it.canonicalFile != it.absoluteFile } == true) return false
            if (item.photo?.let { it.exists() && !it.delete() } == true || !metadata.delete()) return false
        }
        return folder.delete()
    }
}
