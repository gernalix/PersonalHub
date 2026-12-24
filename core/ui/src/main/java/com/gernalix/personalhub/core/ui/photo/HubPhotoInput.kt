package com.gernalix.personalhub.core.ui.photo

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.IOException
import java.io.InputStream

/** Read the image header without allocating a bitmap. Never trust a filename alone. */
fun decodedPhotoType(input: InputStream): String? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeStream(input, null, bounds)
    return bounds.outMimeType?.takeIf {
        bounds.outWidth > 0 && bounds.outHeight > 0 && it.startsWith("image/", ignoreCase = true)
    }
}

/** Call off the UI thread, before taking a persistent read grant for a selected photo. */
fun selectedPhotoType(resolver: ContentResolver, uri: Uri): String? {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) return null
    return try {
        val reported = resolver.getType(uri)
        if (!reported.isNullOrBlank() && !reported.startsWith("image/", ignoreCase = true) &&
            !reported.equals("application/octet-stream", ignoreCase = true)) return null
        resolver.openInputStream(uri)?.use(::decodedPhotoType)
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        // A provider can disappear or revoke temporary access during selection.
        null
    }
}
