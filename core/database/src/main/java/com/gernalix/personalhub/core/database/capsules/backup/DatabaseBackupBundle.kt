package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

data class BundleProfile(val id: String, val name: String, val generation: Long)
data class BundleArchive(val name: String, val revision: Long)
data class BundleAttachment(val profileId: String, val kind: String, val rowId: String, val source: String, val path: String,
    val mimeType: String = "application/octet-stream")
data class BundleMetadata(val activeProfileId: String, val createdAtMs: Long,
    val profiles: List<BundleProfile>, val archives: List<BundleArchive>,
    val attachments: List<BundleAttachment> = emptyList())

/** Detached verified files only; callers still run each owning database's restore validation. */
class VerifiedDatabaseBundle internal constructor(
    val metadata: BundleMetadata, val members: Map<String, File>, private val directory: File,
) : AutoCloseable {
    override fun close() { check(!directory.exists() || directory.deleteRecursively()) { "Cannot remove private bundle staging" } }
}

/** Portable ZIP + bounded manifest. Paths from the ZIP are never used as filesystem paths. */
object DatabaseBackupBundle {
    const val MAX_UNCOMPRESSED_BYTES = 4L * 1024 * 1024 * 1024
    const val MAX_ENTRIES = 10_000
    private const val MANIFEST = "manifest.json"
    private const val MAX_MANIFEST_BYTES = 1024 * 1024
    private val profileId = Regex("personal|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val archiveName = Regex("[a-zA-Z0-9_-]+\\.sqlite")

    internal fun profilePath(id: String): String {
        require(profileId.matches(id)) { "Invalid backup profile ID" }
        return "profiles/$id.db"
    }
    internal fun archivePath(name: String): String {
        require(archiveName.matches(name)) { "Invalid backup archive name" }
        return "archives/$name"
    }
    internal fun attachmentPath(profile: String, source: String): String {
        require(profileId.matches(profile)) { "Invalid backup profile ID" }
        return "attachments/$profile/${ExternalFileSnapshot.sourceHash(source)}.bin"
    }
    private fun expected(metadata: BundleMetadata): Set<String> {
        require(metadata.createdAtMs >= 0 && metadata.profiles.isNotEmpty())
        require(metadata.profiles.map { it.id }.distinct().size == metadata.profiles.size)
        require(metadata.profiles.any { it.id == metadata.activeProfileId })
        // Preserve labels accepted by older versions, within the existing manifest byte limit.
        require(metadata.profiles.all { it.name.isNotBlank() && it.generation >= 0 })
        require(metadata.archives.map { it.name }.distinct().size == metadata.archives.size)
        require(metadata.archives.all { it.revision >= 0 })
        require(metadata.attachments.map { Triple(it.profileId, it.kind, it.rowId) }.distinct().size == metadata.attachments.size)
        require(metadata.attachments.all { attachment ->
            attachment.profileId in metadata.profiles.map { it.id } &&
                attachment.kind in setOf("place_photo", "resource_document") && attachment.rowId.isNotBlank() &&
                android.net.Uri.parse(attachment.source).let { it.scheme == "content" && !it.authority.isNullOrBlank() } &&
                Regex("[a-zA-Z0-9.+*-]+/[a-zA-Z0-9.+*-]+").matches(attachment.mimeType) &&
                attachment.path == attachmentPath(attachment.profileId, attachment.source)
        }) { "Invalid attachment reference inventory" }
        return metadata.profiles.map { profilePath(it.id) }.toSet() + metadata.archives.map { archivePath(it.name) } +
            metadata.attachments.map { it.path }
    }
    private fun privateDirectory(context: Context): File =
        File(context.applicationContext.cacheDir, "bundle-${UUID.randomUUID()}").also { check(it.mkdir()) }

    internal fun create(context: Context, metadata: BundleMetadata, files: Map<String, File>): File {
        require(files.keys == expected(metadata)) { "Backup member inventory differs" }
        require(files.size < MAX_ENTRIES) { "Backup has too many members" }
        var expectedBytes = 0L
        files.values.forEach { file ->
            require(file.length() <= MAX_UNCOMPRESSED_BYTES - expectedBytes) { "Backup exceeds the restore limit" }
            expectedBytes += file.length()
        }
        val output = File.createTempFile("personalhub-bundle-", ".zip", context.applicationContext.cacheDir)
        try {
            val members = JSONArray()
            var total = 0L
            FileOutputStream(output).use { raw ->
                ZipOutputStream(raw).use { zip ->
                    zip.setLevel(1)
                    files.toSortedMap().forEach { (path, file) ->
                        check(file.isFile) { "Backup snapshot is missing" }
                        val digest = MessageDigest.getInstance("SHA-256")
                        var size = 0L
                        zip.putNextEntry(ZipEntry(path))
                        file.inputStream().use { source ->
                            val block = ByteArray(64 * 1024)
                            while (true) {
                                val n = source.read(block)
                                if (n < 0) break
                                if (n == 0) continue
                                require(n.toLong() <= MAX_UNCOMPRESSED_BYTES - total) { "Backup exceeds the restore limit" }
                                total += n
                                zip.write(block, 0, n); digest.update(block, 0, n); size += n
                            }
                        }
                        zip.closeEntry()
                        members.put(JSONObject().put("path", path).put("bytes", size).put("sha256", hex(digest.digest())))
                    }
                    val manifest = JSONObject().put("format", "personalhub-database-bundle").put("version", 1)
                        .put("activeProfileId", metadata.activeProfileId).put("createdAtMs", metadata.createdAtMs)
                        .put("profiles", JSONArray().also { list -> metadata.profiles.forEach {
                            list.put(JSONObject().put("id", it.id).put("name", it.name).put("generation", it.generation))
                        } }).put("archives", JSONArray().also { list -> metadata.archives.forEach {
                            list.put(JSONObject().put("name", it.name).put("revision", it.revision))
                        } }).put("attachments", JSONArray().also { list -> metadata.attachments.forEach {
                            list.put(JSONObject().put("profileId", it.profileId).put("kind", it.kind).put("rowId", it.rowId)
                                .put("source", it.source).put("path", it.path).put("mimeType", it.mimeType))
                        } }).put("members", members).toString().toByteArray(Charsets.UTF_8)
                    require(manifest.size <= MAX_MANIFEST_BYTES) { "Backup manifest is too large" }
                    require(manifest.size.toLong() <= MAX_UNCOMPRESSED_BYTES - total) { "Backup exceeds the restore limit" }
                    zip.putNextEntry(ZipEntry(MANIFEST)); zip.write(manifest); zip.closeEntry()
                    zip.finish(); zip.flush(); raw.fd.sync()
                }
            }
            return output
        } catch (error: Throwable) { output.delete(); throw error }
    }

    /** Bounds apply to actual uncompressed reads, not attacker-controlled ZIP sizes. */
    fun open(context: Context, file: File, maxUncompressedBytes: Long, maxEntries: Int): VerifiedDatabaseBundle {
        require(maxUncompressedBytes >= 0 && maxEntries > 0)
        val directory = privateDirectory(context)
        try {
            val members = linkedMapOf<String, File>()
            val observed = mutableMapOf<String, Pair<Long, String>>()
            var manifest: JSONObject? = null
            var total = 0L
            var entries = 0
            ZipFile(file).use { zip ->
                val inventory = zip.entries()
                while (inventory.hasMoreElements()) {
                    val entry = inventory.nextElement()
                    require(++entries <= maxEntries && !entry.isDirectory) { "Invalid backup entry inventory" }
                    val path = entry.name
                    require(path == MANIFEST || validMemberPath(path)) { "Invalid backup entry path" }
                    require(path !in observed) { "Duplicate backup entry" }
                    val destination = File(directory, "entry-$entries")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(destination).use { output ->
                            val block = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(block)
                                if (n < 0) break
                                if (n == 0) continue
                                require(n.toLong() <= maxUncompressedBytes - total) { "Backup exceeds restore size limit" }
                                total += n; size += n
                                if (path == MANIFEST) require(size <= MAX_MANIFEST_BYTES) { "Backup manifest is too large" }
                                output.write(block, 0, n); digest.update(block, 0, n)
                            }
                            output.fd.sync()
                        }
                    }
                    observed[path] = size to hex(digest.digest())
                    if (path == MANIFEST) manifest = JSONObject(destination.readText(Charsets.UTF_8))
                    else members[path] = destination
                }
            }
            val root = requireNotNull(manifest) { "Backup manifest is missing" }
            require(root.getString("format") == "personalhub-database-bundle" && root.getInt("version") == 1) { "Unsupported backup format" }
            val profiles = root.getJSONArray("profiles").let { list -> (0 until list.length()).map { i ->
                list.getJSONObject(i).let { BundleProfile(it.getString("id"), it.getString("name"), it.getLong("generation")) }
            } }
            val archives = root.getJSONArray("archives").let { list -> (0 until list.length()).map { i ->
                list.getJSONObject(i).let { BundleArchive(it.getString("name"), it.getLong("revision")) }
            } }
            val attachments = (if (root.has("attachments")) root.getJSONArray("attachments") else null)?.let { list -> (0 until list.length()).map { i ->
                list.getJSONObject(i).let { BundleAttachment(it.getString("profileId"), it.getString("kind"),
                    it.getString("rowId"), it.getString("source"), it.getString("path"),
                    it.optString("mimeType", "application/octet-stream")) }
            } }.orEmpty()
            val metadata = BundleMetadata(root.getString("activeProfileId"), root.getLong("createdAtMs"), profiles, archives, attachments)
            require(members.keys == expected(metadata)) { "Backup member inventory differs" }
            val declared = root.getJSONArray("members")
            require(declared.length() == members.size) { "Backup manifest inventory differs" }
            val seen = mutableSetOf<String>()
            for (i in 0 until declared.length()) {
                val member = declared.getJSONObject(i)
                val path = member.getString("path")
                require(seen.add(path) && path in members && observed[path] == (member.getLong("bytes") to member.getString("sha256"))) {
                    "Backup member integrity differs"
                }
            }
            return VerifiedDatabaseBundle(metadata, members.toMap(), directory)
        } catch (error: Throwable) { directory.deleteRecursively(); throw error }
    }

    private fun validMemberPath(path: String): Boolean = when {
        path.startsWith("profiles/") && path.endsWith(".db") -> profileId.matches(path.removePrefix("profiles/").removeSuffix(".db"))
        path.startsWith("archives/") -> archiveName.matches(path.removePrefix("archives/"))
        path.startsWith("attachments/") -> path.split('/').let { segments ->
            segments.size == 3 && profileId.matches(segments[1]) && Regex("[0-9a-f]{64}\\.bin").matches(segments[2])
        }
        else -> false
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
