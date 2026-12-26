package com.gernalix.common.backup

import com.gernalix.common.storage.EpochMillis

import com.gernalix.common.storage.Capture
import com.gernalix.common.storage.ProfileStore
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** New-format archives contain only this application's verified profile databases. */
internal object ArchiveCodec {
    const val MAX_BYTES = 4L * 1024 * 1024 * 1024
    private const val MANIFEST = "manifest.json"
    private const val MAX_MANIFEST = 128 * 1024L
    data class Decoded(val active: String, val profiles: Map<String, File>)

    fun copyLimited(input: InputStream, output: OutputStream, limit: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return total
            require(count > 0 && count <= limit - total)
            output.write(buffer, 0, count)
            total += count
        }
    }

    private fun digest(file: File) = file.inputStream().use { input ->
        requireNotNull(backupSha256(input, file.length())).joinToString("") { "%02x".format(it) }
    }

    fun encode(product: String, snapshot: Capture, path: File) {
        require(snapshot.files.size in 1..ProfileStore.MAX_PROFILES)
        require(snapshot.files.any { it.nameWithoutExtension == snapshot.active })
        var remaining = MAX_BYTES
        val files = JSONArray()
        ZipOutputStream(path.outputStream().buffered()).use { output ->
            snapshot.files.forEach { file ->
                val id = file.nameWithoutExtension
                require(UUID.fromString(id).toString() == id && file.length() in 1..remaining)
                files.put(JSONObject().put("id", id).put("bytes", file.length()).put("sha256", digest(file)))
                output.putNextEntry(ZipEntry("profiles/" + id + ".sqlite"))
                file.inputStream().use { input ->
                    check(copyLimited(input, output, remaining) == file.length())
                }
                output.closeEntry()
                remaining -= file.length()
            }
            val metadata = JSONObject().put("format", 1).put("product", product)
                .put("createdAtMs", EpochMillis.now()).put("active", snapshot.active).put("profiles", files)
            output.putNextEntry(ZipEntry(MANIFEST))
            output.write(metadata.toString().toByteArray())
            output.closeEntry()
        }
    }

    fun decode(product: String, archive: File, directory: File): Decoded = ZipFile(archive).use { zip ->
        require(zip.size() in 2..(ProfileStore.MAX_PROFILES + 1))
        val entries = zip.entries().asSequence().associateBy { it.name }
        require(entries.size == zip.size())
        val manifest = entries.getValue(MANIFEST)
        require(manifest.size in 1..MAX_MANIFEST)
        val metadata = zip.getInputStream(manifest).use {
            val sink = java.io.ByteArrayOutputStream()
            require(copyLimited(it, sink, MAX_MANIFEST) == manifest.size)
            JSONObject(sink.toString("UTF-8"))
        }
        require(metadata.getInt("format") == 1 && metadata.getString("product") == product)
        EpochMillis.requireInteger(metadata.get("createdAtMs"))
        val list = metadata.getJSONArray("profiles")
        require(list.length() == entries.size - 1)
        var remaining = MAX_BYTES
        val result = linkedMapOf<String, File>()
        repeat(list.length()) { i ->
            val spec = list.getJSONObject(i)
            val id = spec.getString("id")
            require(UUID.fromString(id).toString() == id && id !in result)
            val entry = entries.getValue("profiles/" + id + ".sqlite")
            require(!entry.isDirectory && entry.size == spec.getLong("bytes") && entry.size in 1..remaining)
            // Never use an untrusted ZIP path as a filesystem path.
            val file = File.createTempFile("verified-", ".sqlite", directory)
            zip.getInputStream(entry).use { input ->
                file.outputStream().use { output -> require(copyLimited(input, output, entry.size) == entry.size) }
            }
            require(digest(file) == spec.getString("sha256"))
            remaining -= entry.size
            result[id] = file
        }
        val active = metadata.getString("active")
        require(active in result)
        Decoded(active, result)
    }
}
