package com.gernalix.personalhub.core.database

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** A closed database file set for rollback when opening it as SQLite is unsafe. */
internal object DatabaseRecoveryImage {
    const val MANIFEST = "files.json"
    private val suffixes = listOf("", "-wal", "-shm", "-journal")

    fun standaloneRoot(context: Context) = File(context.noBackupFilesDir.canonicalFile, "database-recovery")

    fun isStandaloneManifest(context: Context, file: File): Boolean {
        val directory = file.parentFile ?: return false
        return file.name == MANIFEST && directory.parentFile == standaloneRoot(context) &&
            runCatching { UUID.fromString(directory.name).toString() == directory.name }.getOrDefault(false)
    }

    fun exists(main: File): Boolean = suffixes.any { Files.exists(member(main, it).toPath(), NOFOLLOW_LINKS) }

    fun hasSidecars(main: File): Boolean = suffixes.drop(1).any {
        Files.exists(member(main, it).toPath(), NOFOLLOW_LINKS)
    }

    fun capture(main: File, directory: File): File {
        val parent = checkNotNull(directory.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        require(directory.canonicalFile == directory.absoluteFile)
        check(directory.mkdir())
        try {
            val entries = JSONArray()
            for (suffix in suffixes) {
                val source = member(main, suffix)
                if (!Files.exists(source.toPath(), NOFOLLOW_LINKS)) continue
                require(source.isFile && source.canonicalFile == File(source.parentFile!!.canonicalFile, source.name)) {
                    "Invalid original database file"
                }
                val copy = File(directory, source.name)
                DatabaseVault.syncCopy(source, copy)
                entries.put(JSONObject().put("suffix", suffix).put("bytes", copy.length())
                    .put("sha256", DatabaseVault.fileHash(copy)))
            }
            val manifest = File(directory, MANIFEST)
            FileOutputStream(manifest).use { output ->
                output.write(JSONObject().put("version", 1).put("files", entries).toString().toByteArray())
                output.fd.sync()
            }
            DatabaseVault.syncDirectory(directory)
            DatabaseVault.syncDirectory(parent)
            parent.parentFile?.let(DatabaseVault::syncDirectory)
            return manifest
        } catch (error: Exception) {
            directory.deleteRecursively()
            throw error
        }
    }

    fun restore(manifest: File, main: File) {
        val directory = checkNotNull(manifest.parentFile)
        require(directory.canonicalFile == directory.absoluteFile && manifest.canonicalFile == manifest.absoluteFile)
        val document = JSONObject(manifest.readText())
        require(document.getInt("version") == 1)
        val entries = document.getJSONArray("files")
        val files = mutableMapOf<String, File>()
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val suffix = entry.getString("suffix")
            require(suffix in suffixes && suffix !in files)
            val copy = File(directory, member(main, suffix).name)
            require(copy.canonicalFile == copy.absoluteFile && copy.isFile &&
                copy.length() == entry.getLong("bytes") && DatabaseVault.fileHash(copy) == entry.getString("sha256")) {
                "Recovery image differs from its inventory"
            }
            files[suffix] = copy
        }
        require(directory.list()?.toSet() == files.values.mapTo(mutableSetOf(MANIFEST)) { it.name })

        // The journal stays pending until every member has been restored and synced.
        for (suffix in suffixes) {
            val destination = member(main, suffix)
            val source = files[suffix]
            if (source == null) {
                Files.deleteIfExists(destination.toPath())
            } else {
                val stage = File(main.parentFile, ".${destination.name}.recovery.tmp")
                try {
                    Files.deleteIfExists(stage.toPath())
                    DatabaseVault.syncCopy(source, stage)
                    DatabaseVault.atomicMove(stage, destination)
                } finally {
                    stage.delete()
                }
            }
        }
        DatabaseVault.syncDirectory(main.parentFile!!)
    }

    fun retireSidecars(main: File) {
        suffixes.drop(1).forEach { Files.deleteIfExists(member(main, it).toPath()) }
    }

    private fun member(main: File, suffix: String) = File(main.path + suffix)
}
