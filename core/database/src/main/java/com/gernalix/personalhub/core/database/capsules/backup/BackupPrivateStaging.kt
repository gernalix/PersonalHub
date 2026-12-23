package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Only at main-process Application startup, before transfer/recovery/runtime owners start.
 * No age-based sweeper: a live transfer in this process must never lose its staging.
 * Durable journals, recovery preimages and acquired files are outside the cache namespace.
 */
object BackupPrivateStaging {
    private const val UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val directoryName = Regex("(?:bundle|database-bundle|restore-profiles|history-import)-$UUID")
    private val fileName = Regex("(?:personalhub-bundle--?[0-9]+\\.zip|complete-backup-import--?[0-9]+\\.tmp|(?:backup-readback|retention-probe)--?[0-9]+\\.tmp|committed-archive-$UUID\\.sqlite)")
    private val protectionFile = Regex("transfer--?[0-9]+\\.(?:age|plain|restored)")

    fun cleanupOnMainProcessStart(context: Context): Boolean = cleanCache(context.applicationContext.cacheDir)

    internal fun cleanCache(cache: File): Boolean {
        val root = cache.canonicalFile
        if (!root.exists()) return true
        val children = root.listFiles() ?: return false
        var complete = true
        for (child in children) {
            if (directoryName.matches(child.name) || fileName.matches(child.name)) {
                if (!removeTree(child.toPath())) complete = false
            } else if (child.name == "backup-protection") {
                // Do not follow a substituted staging root outside the app cache.
                if (Files.isSymbolicLink(child.toPath())) {
                    if (!removeTree(child.toPath())) complete = false
                } else if (child.isDirectory) {
                    val stages = child.listFiles()
                    if (stages == null) complete = false
                    else for (stage in stages) if (protectionFile.matches(stage.name)) {
                        if (!removeTree(stage.toPath())) complete = false
                    }
                }
            }
        }
        return complete
    }

    internal fun removeTree(path: Path): Boolean = try {
        // Default walkFileTree does NOT follow links, including the root path.
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
        true
    } catch (_: IOException) { false }
    catch (_: SecurityException) { false }
}
