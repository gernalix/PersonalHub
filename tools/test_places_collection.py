from contextlib import closing
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from migrate_personalhub_v21_to_v23 import schema, digest
from places_collection import google_id, markers, migrate, PREFIX, transition


class PlacesCollectionTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.source = self.root / "source.db"
        self.preview = self.root / "preview.db"
        self.receipt = self.root / "preview.db.validation.json"
        with closing(sqlite3.connect(self.source)) as db, db:
            target = schema(30)
            for entity in target["entities"]:
                for item in [entity, *entity.get("indices", [])]:
                    db.execute(item["createSql"].replace("$" + "{TABLE_NAME}", entity["tableName"]))
            for sql in target["setupQueries"]:
                db.execute(sql)
            db.execute("PRAGMA user_version=30")
            db.executescript("""
                CREATE TABLE hub_git_edit_context(id INTEGER PRIMARY KEY, actor,source,reason,group_id);
                CREATE TABLE mutation_events(entity_id TEXT,event_type TEXT);
                INSERT INTO hub_tags(id,namespace,kind,name,normalized_name,created_at,updated_at,archived,pinned,is_global,usage_count)
                    VALUES('tag','places','LABEL','Shop','shop',1,1,0,0,0,1);
            """)
            for key in ["pure", "choice", "manual", "ambiguous", "local", "archive", "custom", "unverified"]:
                uid = google_id(key) if key not in {"local", "unverified"} else key
                source = "Luoghi" if key == "local" else "Google Timeline"
                db.execute("""INSERT INTO places(uuid,nickname,source_app,created_at,updated_at,archived)
                              VALUES(?,?,?,1,1,?)""", (uid, key, source, int(key == "archive")))
                db.execute("INSERT INTO hub_entities VALUES(?, 'places/place','places','places',?,'ACTIVE',1,1)", (uid, uid))
                db.execute("INSERT INTO hub_entity_bindings VALUES(?,'places','place',?,'ACTIVE',1)", (key, uid))
                db.execute("""INSERT INTO place_links(place_uuid, owner_app,owner_type,owner_id,created_at,updated_at)
                             VALUES(?,'Google Timeline','google_place_id',?,1,1)""", (uid, key))
                db.execute("""INSERT INTO place_events(event_uuid,session_uuid,place_id,event_type,timestamp,source)
                             VALUES(?,?,?,'CHECK_IN',2,?)""",
                           (key, key, uid, "Luoghi manual" if key in {"manual", "local"} else "Google Timeline"))
                db.execute("""INSERT INTO place_geofence_configs(place_uuid,enabled,enter_enabled,exit_enabled,
                          enter_action,exit_action,created_at,updated_at) VALUES(?,?,1,1,'NOTIFY','NOTIFY',1,1)""",
                           (uid, int(key != "custom")))
            db.execute("INSERT INTO hub_tag_assignments VALUES('pure','tag',1,'automatic')")
            db.execute("INSERT INTO hub_tag_assignments VALUES('ambiguous','tag',1,'manual')")
            db.execute("""INSERT INTO check_in_attempts(id,started_at,source,stage,outcome,matched_place_id)
                          VALUES('a',1,'Luoghi','done','SUCCESS',?)""", (google_id("pure"),))
            db.execute("INSERT INTO hub_preferences VALUES('places.automatic-radius.v1',?)",
                       (json.dumps({google_id("pure"): 95}),))
            db.execute("UPDATE places SET radius_m=95 WHERE nickname='pure'")
            db.execute("""INSERT INTO place_geofence_transition_log(place_uuid,transition,bucket,created_at)
                          VALUES('osm:n123','DWELL',0,1)""")

    def test_only_verified_imports_and_point_rollback_after_new_visit_and_choice(self):
        original = digest(self.source)
        result = migrate(self.source, self.preview)
        self.assertEqual(original, digest(self.source))
        self.assertEqual(result["source_snapshot_sha256"], digest(Path(result["rollback_backup"])))
        self.assertEqual({google_id("pure"), google_id("choice")}, set(result["changed"]))
        self.assertEqual(["local"], list(result["groups"]["saved"]))
        self.assertEqual(5, result["counts"]["ambiguous"])
        self.assertEqual({}, result["reference_issues"])
        self.assertEqual(1, result["after"]["public_log_ids"])
        self.assertEqual(result["before"]["rules"], result["after"]["rules"])
        self.assertEqual(result, migrate(self.source, self.preview))
        again = self.root / "again.db"
        self.assertEqual([], migrate(self.preview, again)["changed"])
        with closing(sqlite3.connect(again)) as db, db:
            db.execute("""INSERT INTO place_events(event_uuid,session_uuid,place_id,event_type,timestamp,source)
                       VALUES('later','later',?,'CHECK_IN',5,'Luoghi manual')""", (google_id("pure"),))
            db.execute("UPDATE places SET notes='later',updated_at=5 WHERE nickname='pure'")
            db.execute("UPDATE hub_preferences SET json=? WHERE namespace=?",
                       (json.dumps({"state": "ARCHIVE"}), PREFIX + google_id("choice")))
        restored = self.root / "restored.db"
        undo = migrate(again, restored, self.receipt)
        self.assertEqual([google_id("pure")], undo["changed"])
        self.assertEqual([google_id("choice")], undo["skipped"])
        with closing(sqlite3.connect(restored)) as db:
            self.assertEqual((0, "later", 5), db.execute(
                "SELECT archived,notes,updated_at FROM places WHERE nickname='pure'").fetchone())
            self.assertEqual((google_id("pure"),), db.execute(
                "SELECT place_id FROM place_events WHERE event_uuid='later'").fetchone())
            self.assertEqual([google_id("choice")], list(markers(db)))
            self.assertFalse(db.execute("PRAGMA foreign_key_check").fetchall())
        self.assertEqual([], migrate(restored, self.root / "unchanged.db", self.receipt)["changed"])

    def test_rollback_on_write_error_or_non_fk_drift(self):
        for sql in ("SELECT RAISE(ABORT,'test')", "UPDATE check_in_attempts SET matched_place_id='orphan'"):
            with self.subTest(sql=sql), closing(sqlite3.connect(":memory:")) as db:
                with closing(sqlite3.connect(self.source)) as source:
                    source.backup(db)
                db.execute(f"CREATE TRIGGER reject_update AFTER UPDATE ON places BEGIN {sql}; END")
                with self.assertRaises((ValueError, sqlite3.IntegrityError)):
                    transition(db)
                self.assertEqual({}, markers(db))
                self.assertEqual(1, db.execute("SELECT sum(archived) FROM places").fetchone()[0])
                self.assertEqual((google_id("pure"),), db.execute("SELECT matched_place_id FROM check_in_attempts").fetchone())

    def test_existing_destination_or_source_is_never_replaced(self):
        self.preview.write_bytes(b"existing")
        for path in (self.source, self.preview):
            before = digest(path)
            with self.assertRaises(ValueError):
                migrate(self.source, path)
            self.assertEqual(before, digest(path))
