package com.gernalix.personalhub.notifications.capsules.archive

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

internal data class EncodedVisual(val width: Int, val height: Int, val bytes: ByteArray, val hash: String)

internal class CapturedVisual(val role: String, val bitmap: Bitmap) {
    private var appEncoding: EncodedVisual? = null
    // Application icons are immutable for the lifetime of their package-cache entry.
    // Reuse both the raster and its encoded bytes/hash; avatars remain observations.
    @Synchronized fun encoded(): EncodedVisual? {
        if (role == "app") appEncoding?.let { return it }
        val (scaled, bytes) = VisualAssets.encode(bitmap) ?: return null
        return EncodedVisual(scaled.width, scaled.height, bytes, VisualAssets.hash(bytes))
            .also { if (role == "app") appEncoding = it }
    }
}

/** Only icons delivered as bitmaps/resources. Never dereference a content/file/network URI. */
internal object VisualAssets {
    const val MAX_EDGE = 96
    const val MAX_BYTES = 32 * 1024
    const val MAX_TOTAL = 32 * 1024 * 1024
    const val MAX_COUNT = 4096
    private const val USAGE_SQL = "SELECT coalesce(sum(bytes),0),count(*) FROM visual_assets"

    private class RemainingQuota(var bytes: Long, var images: Long)

    private val appIcons = android.util.LruCache<String, CapturedVisual>(32)
    fun invalidateApp(packageName: String) = synchronized(appIcons) {
        appIcons.snapshot().keys.filter { it.substringAfter('|') == packageName }.forEach(appIcons::remove)
    }
    fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS visual_assets(hash TEXT PRIMARY KEY, data BLOB NOT NULL, bytes INTEGER NOT NULL CHECK(bytes>0 AND bytes<=32768), width INTEGER NOT NULL CHECK(width>0 AND width<=96), height INTEGER NOT NULL CHECK(height>0 AND height<=96))")
        db.execSQL("CREATE INDEX IF NOT EXISTS visual_assets_size ON visual_assets(bytes)")
    }
    fun capture(context: Context, sbn: StatusBarNotification): List<CapturedVisual> = buildList {
        fun addDrawable(role: String, drawable: android.graphics.drawable.Drawable?) {
            if (drawable == null || size >= 4) return
            val w = drawable.intrinsicWidth.coerceAtLeast(1)
            val h = drawable.intrinsicHeight.coerceAtLeast(1)
            val scale = minOf(1.0, MAX_EDGE.toDouble() / maxOf(w, h))
            val bitmap = Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, bitmap.width, bitmap.height)
            drawable.draw(Canvas(bitmap)); add(CapturedVisual(role, bitmap))
        }
        fun addIcon(role: String, icon: Icon?) {
            if (icon == null || icon.type !in setOf(Icon.TYPE_RESOURCE, Icon.TYPE_BITMAP, Icon.TYPE_ADAPTIVE_BITMAP)) return
            runCatching { addDrawable(role, icon.loadDrawable(context)) }
        }
        runCatching {
            @Suppress("DEPRECATION")
            val cacheKey = "${sbn.userId}|${sbn.packageName}"
            val app = synchronized(appIcons) {
                appIcons.get(cacheKey) ?: run {
                    addDrawable("app", context.packageManager.getApplicationIcon(sbn.packageName))
                    lastOrNull()?.takeIf { it.role == "app" }?.also { appIcons.put(cacheKey, it) }
                }
            }
            if (app != null && none { it === app }) add(app)
        }
        addIcon("avatar", sbn.notification.getLargeIcon())
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sbn.notification)
        (style?.historicMessages.orEmpty() + style?.messages.orEmpty()).asReversed().forEach { message ->
            val person = message.person
            if (person != null && person != style?.user && size < 4) {
                val token = stableKey(person.key.orEmpty(), person.uri.orEmpty(), person.name?.toString().orEmpty())
                if (none { it.role == "sender:$token" }) runCatching { addIcon("sender:$token", person.icon?.toIcon(context)) }
            }
        }
        if (none { it.role == "avatar" }) addIcon("notification", sbn.notification.smallIcon)
    }
    fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    fun encode(bitmap: Bitmap): Pair<Bitmap, ByteArray>? {
        val scale = minOf(1.0, MAX_EDGE.toDouble() / maxOf(bitmap.width, bitmap.height))
        var current = if (scale < 1) Bitmap.createScaledBitmap(bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1), true) else bitmap
        while (true) {
            val out = ByteArrayOutputStream()
            if (!current.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
            val bytes = out.toByteArray()
            if (bytes.size <= MAX_BYTES) return current to bytes
            if (maxOf(current.width, current.height) <= 24) return null
            current = Bitmap.createScaledBitmap(current, (current.width / 2).coerceAtLeast(1), (current.height / 2).coerceAtLeast(1), true)
        }
    }
    /** Called inside the raw-event transaction; old events and their images are never evicted. */
    fun persist(db: SQLiteDatabase, visuals: List<CapturedVisual>, snapshot: JSONObject): Boolean {
        if (visuals.isEmpty()) return false
        val refs = JSONObject()
        var limited = false
        var remaining: RemainingQuota? = null
        for (visual in visuals.take(4)) {
            val encoded = runCatching { visual.encoded() }.getOrNull()
            if (encoded == null) {
                limited = true
                continue
            }
            val bytes = encoded.bytes
            val hash = encoded.hash
            val exists = db.rawQuery("SELECT 1 FROM visual_assets WHERE hash=?", arrayOf(hash)).use { it.moveToFirst() }
            if (!exists) {
                val quota = remaining ?: db.rawQuery(USAGE_SQL, null).use {
                    check(it.moveToFirst())
                    RemainingQuota(MAX_TOTAL - it.getLong(0), MAX_COUNT - it.getLong(1))
                }.also { remaining = it }
                if (bytes.size > quota.bytes || quota.images <= 0) {
                    limited = true
                    continue
                }
                db.insertOrThrow("visual_assets", null, ContentValues().apply {
                    put("hash", hash)
                    put("data", bytes)
                    put("bytes", bytes.size)
                    put("width", encoded.width)
                    put("height", encoded.height)
                })
                quota.bytes -= bytes.size
                quota.images--
            }
            refs.put(visual.role, hash)
        }
        if (refs.length() > 0) snapshot.put("visuals", refs)
        return limited
    }
    fun validate(db: SQLiteDatabase, verifyBytes: Boolean = false) {
        db.rawQuery(USAGE_SQL, null).use {
            check(it.moveToFirst() && it.getLong(0) <= MAX_TOTAL && it.getLong(1) <= MAX_COUNT)
        }
        db.rawQuery("SELECT 1 FROM visual_assets WHERE bytes!=length(data) OR bytes>32768 OR bytes<=0 OR width NOT BETWEEN 1 AND 96 OR height NOT BETWEEN 1 AND 96 LIMIT 1",null).use { check(!it.moveToFirst()) }
        if (verifyBytes) db.rawQuery("SELECT hash,data,width,height FROM visual_assets",null).use { rows ->
            while(rows.moveToNext()) {
                val bytes=rows.getBlob(1);check(hash(bytes)==rows.getString(0))
                val opts=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
                android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
                check(opts.outWidth==rows.getInt(2) && opts.outHeight==rows.getInt(3))
            }
        }
        if (verifyBytes) {
            val hashes = db.rawQuery("SELECT hash FROM visual_assets", null).use { rows ->
                buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            db.rawQuery("SELECT payload FROM events", null).use { rows ->
                while (rows.moveToNext()) {
                    val snapshot = JSONObject(rows.getString(0))
                    if (snapshot.has("visuals")) {
                        val refs = snapshot.getJSONObject("visuals")
                        check(refs.length() <= 4)
                        refs.keys().forEach { role -> check(refs.getString(role) in hashes) }
                    }
                }
            }
        }
    }
}
