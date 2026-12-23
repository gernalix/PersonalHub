package com.gernalix.personalhub.core.database.capsules.gitdata

import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryStore
import org.json.JSONObject

/** One-time preservation bridge. Local readers do not need transport or the signing key. */
internal object GitHistoryArchive {
    fun preserve(
        db: SupportSQLiteDatabase,
        bytes: ByteArray,
        signature: ByteArray,
        readObject: (String) -> ByteArray,
    ): List<JSONObject> {
        require(GitDataSigner.verify(bytes, signature)) { "History signature verification failed" }
        val events = bytes.decodeToString(throwOnInvalidSequence = true).lineSequence()
            .filter(String::isNotBlank).map(::JSONObject).toList()
        db.beginTransaction()
        try {
            var changed = false
            events.forEach { event ->
                listOf("before", "after").forEach sideLoop@ { side ->
                    val row = event.optJSONObject(side) ?: return@sideLoop
                    row.keys().forEach { column ->
                        val value = row.optJSONObject(column)
                        if (value != null && value.has("\$object")) {
                            val hash = value.getString("\$object")
                            require(hash.matches(Regex("[a-f0-9]{64}")))
                            val path = "objects/sha256/${hash.take(2)}/$hash.bin"
                            require(value.getString("path") == path) { "Invalid archived object path" }
                            val objectBytes = ArchivedHistoryStore.objectBytes(db, hash) ?: readObject(path)
                            require(value.getLong("size") == objectBytes.size.toLong()) { "Archived object size mismatch" }
                            if (ArchivedHistoryStore.preserveObject(db, hash, objectBytes)) changed = true
                        }
                    }
                }
                if (ArchivedHistoryStore.preserveEvent(db, event)) changed = true
            }
            // Historical payloads are excluded from domain capture, but new durable bytes must
            // invalidate the existing backup generation even when no live domain row changed.
            if (changed) db.execSQL("UPDATE hub_generation SET generation=generation+1 WHERE id=1")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return events
    }
}
