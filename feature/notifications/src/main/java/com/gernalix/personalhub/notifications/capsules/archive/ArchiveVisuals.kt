package com.gernalix.personalhub.notifications.capsules.archive

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.notifications.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** At most four bounded decoded thumbnails per visible event, loaded off the UI thread. */
@Composable
internal fun ArchiveVisuals(event: ArchiveEvent) {
    val context = LocalContext.current
    val images by produceState<List<Pair<String, ImageBitmap>>>(emptyList(), event.id,
        event.snapshot.optJSONObject("visuals")?.toString()) {
        value = withContext(Dispatchers.IO) {
            val refs = event.snapshot.optJSONObject("visuals") ?: return@withContext emptyList()
            refs.keys().asSequence().take(4).mapNotNull { role ->
                runCatching {
                    ArchiveStore.get(context).visual(refs.getString(role))?.let { bytes ->
                        BitmapFactory.decodeByteArray(bytes,0,bytes.size)?.let { role to it.asImageBitmap() }
                    }
                }.getOrNull()
            }.toList()
        }
    }
    if (images.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        images.forEach { (role, bitmap) -> Image(bitmap,
            stringResource(when { role=="app" -> R.string.archive_app_icon
                role=="avatar" || role=="notification" -> R.string.archive_notification_image
                else -> R.string.archive_sender_avatar }),
            modifier=Modifier.size(36.dp)) }
    }
}

internal fun visibleSnapshot(snapshot: JSONObject): String = JSONObject(snapshot.toString()).apply {
    remove("visuals")
}.toString(2)
