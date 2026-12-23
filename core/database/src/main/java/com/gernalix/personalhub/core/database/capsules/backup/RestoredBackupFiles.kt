package com.gernalix.personalhub.core.database.capsules.backup

import android.content.ClipData
import android.content.Intent
import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import java.io.File
import java.io.InputStream
import java.util.UUID

/** Matches the host FileProvider's single dedicated files-path, never its other roots. */
object RestoredBackupFiles {
    internal const val ROOT_NAME = "restored_attachments"
    internal fun root(context: Context) = File(context.applicationContext.filesDir, "restored-attachments").canonicalFile
    internal fun newDirectory(context: Context): File {
        val root = root(context)
        check(root.isDirectory || root.mkdirs())
        return File(root, UUID.randomUUID().toString()).also { check(it.mkdir()) }
    }
    internal fun fileName(mime: String): String {
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime.lowercase())
            ?.takeIf { Regex("[a-z0-9]{1,10}").matches(it) } ?: "bin"
        return "${UUID.randomUUID()}.$extension"
    }
    internal fun uri(context: Context, file: File): Uri {
        val root = root(context)
        require(file.parentFile?.parentFile?.canonicalFile == root)
        require(file.canonicalFile == file.absoluteFile) { "Restored attachment path is not canonical" }
        return Uri.Builder().scheme("content").authority("${context.packageName}.fileprovider")
            .appendPath(ROOT_NAME).appendPath(file.parentFile!!.name).appendPath(file.name).build()
    }
    private fun local(context: Context, uri: Uri): File? {
        if (uri.scheme != "content" || uri.authority != "${context.packageName}.fileprovider" ||
            uri.pathSegments.firstOrNull() != ROOT_NAME) return null
        require(uri.query == null && uri.fragment == null) { "Invalid restored attachment reference" }
        val parts = uri.pathSegments
        require(parts.size == 3 && uuid(parts[1])) { "Invalid restored attachment directory" }
        val name = parts[2]
        require(name.count { it == '.' } == 1 && uuid(name.substringBefore('.')) &&
            Regex("[a-z0-9]{1,10}").matches(name.substringAfter('.'))) { "Invalid restored attachment filename" }
        val expected = File(File(root(context), parts[1]), name).absoluteFile
        require(expected.canonicalFile == expected) { "Restored attachment cannot be a symbolic link" }
        return expected
    }
    /** Returns null for other providers/roots. A missing owned file fails instead of silently omitting it. */
    fun open(context: Context, uri: Uri): InputStream? = local(context, uri)?.inputStream()
    fun mimeType(context: Context, uri: Uri): String? = local(context, uri)?.let {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.extension) ?: "application/octet-stream"
    }
    /** Give a viewer read-only access to this one restored file; never grant any other root. */
    fun configureOpenIntent(context: Context, intent: Intent): Intent {
        if (intent.action != Intent.ACTION_VIEW) return intent
        val uri = intent.data ?: return intent
        val file = runCatching { local(context, uri) }.getOrNull() ?: return intent
        if (!file.isFile) return intent
        intent.setDataAndType(uri, mimeType(context, uri))
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri("Document", uri)
        return intent
    }
    private fun uuid(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
}
