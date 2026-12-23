package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.data.PlaceGeoMetadataEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaceGeoMetadataMigrationTest {
    private lateinit var context: Context

    @Before fun setUp() {
        DatabaseVault.setDirectorySyncForTests { }
        context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        DatabaseVault.preferences(context).edit().clear().commit()
    }

    @After fun tearDown() {
        DatabaseVault.setDirectorySyncForTests(null)
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        DatabaseVault.preferences(context).edit().clear().commit()
    }

    @Test fun incompatible25IsBlockedAndPreservesExistingPlaces() = runBlocking {
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        target.parentFile!!.mkdirs()
        val schema = JSONObject(
            context.assets.open("com.gernalix.personalhub.core.database.PersonalHubDatabase/25.json")
                .bufferedReader().use { it.readText() },
        ).getJSONObject("database")
        SQLiteDatabase.openOrCreateDatabase(target, null).use { db ->
            db.execSQL("PRAGMA foreign_keys=OFF")
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("$" + "{TABLE_NAME}", table))
                val indexes = entity.optJSONArray("indices") ?: org.json.JSONArray()
                for (j in 0 until indexes.length()) {
                    val index = indexes.getJSONObject(j)
                    db.execSQL(index.getString("createSql")
                        .replace("$" + "{TABLE_NAME}", table))
                }
            }
            val views = schema.optJSONArray("views")
            if (views != null) for (i in 0 until views.length()) {
                db.execSQL(views.getJSONObject(i).getString("createSql"))
            }
            db.execSQL("""
                INSERT INTO places(uuid, nickname, address, lat, lon, created_at, updated_at, archived)
                VALUES('existing-place', 'Home', 'Amager', 55.6, 12.6, 1000, 1000, 0)
            """)
            db.execSQL("""
                INSERT INTO hub_entities
                    (canonical_id, entity_kind, owning_module, local_table, local_key, lifecycle, created_at, updated_at)
                VALUES('existing-place', 'places/place', 'places', 'places', 'existing-place', 'ACTIVE', 1000, 1000)
            """)
            db.version = 25
        }

        val before = target.readBytes()
        assertFalse(DatabaseVault.ensureStartupReady(context))
        assertArrayEquals(before, target.readBytes())
        assertTrue(DatabaseVault.error(context).orEmpty().contains("schema ${PersonalHubDatabase.SCHEMA_VERSION}"))
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(25, db.version)
            db.rawQuery("SELECT address FROM places WHERE uuid='existing-place'",null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals("Amager", c.getString(0))
            }
        }
    }

    @Test fun currentSchemaCachesMetadataWithoutAnotherCoordinateRequest() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        db.openHelper.writableDatabase.execSQL("INSERT INTO places(uuid,nickname,lat,lon,created_at,updated_at,archived) VALUES('existing-place','Home',55.6,12.6,1000,1000,0)")
        assertTrue(db.placeDao().placesNeedingGeoMetadata(5).any { it.uuid == "existing-place" })
        db.placeDao().upsertGeoMetadata(PlaceGeoMetadataEntity(placeUuid = "existing-place", latitudeSnapshot = 55.6,
            longitudeSnapshot = 12.6, rawJson = "{}", searchText = "Amager Copenhagen Denmark"))
        assertTrue(db.placeDao().placesNeedingGeoMetadata(5).isEmpty())
    }
}
