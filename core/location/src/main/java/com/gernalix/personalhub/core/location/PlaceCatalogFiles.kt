package com.gernalix.personalhub.core.location

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/** A validated download supersedes a bundled file. No user records are stored here. */
enum class PlaceCatalogFile(val filename: String, val bundledAt: Long) {
    PLACES("greater-copenhagen.tsv.gzip", 1797130570000L), // 13 December 2026
    ADDRESSES("copenhagen.tsv.gzip", 1797206400000L); // 14 December 2026

    fun destination(context: Context) = File(context.noBackupFilesDir, "places-catalog/$filename")
    fun updatedAt(context: Context): Long = destination(context).lastModified().takeIf { it > bundledAt } ?: 0L
    fun effectiveDate(context: Context) = updatedAt(context).coerceAtLeast(bundledAt)

    fun <T> read(context: Context, decode: (InputStream) -> T): T {
        val file = destination(context)
        if (file.isFile && updatedAt(context) > 0L) {
            try {
                return file.inputStream().buffered().use { GZIPInputStream(it).use(decode) }
            } catch (_: IOException) {
                // A truncated cache cannot disable the bundled directory.
            } catch (_: IllegalArgumentException) {
                // Redownloaded formats may change between app versions.
            }
        }
        return context.assets.open("addresses/$filename").use { GZIPInputStream(it).use(decode) }
    }
}
