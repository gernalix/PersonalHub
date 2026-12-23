#!/usr/bin/env python3
"""Rehearse Places history on a new private copy of a Room 30 export. Never edit the input."""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import uuid

from migrate_personalhub_v21_to_v23 import digest, validate
from migration_publication import publication_request, publish_validated_migration

PREFIX = "places.collection.v1:"
GOOGLE = {"Google Timeline", "Google Maps"}
AUTO = GOOGLE | {"Luoghi geofence automatic"}
HISTORY, SAVED, REVIEW = "historical", "saved", "ambiguous"
MANIFEST = Path(__file__).resolve().parents[1] / "docs" / "DATABASE_RELATIONS.json"


def google_id(external_id):
    # Same UTF-8 name and UUID layout as GoogleTimelineImport.stableUuid.
    raw = hashlib.md5(("GoogleTimeline:v1:place:" + external_id).encode(), usedforsecurity=False)
    return str(uuid.UUID(bytes=raw.digest(), version=3))


def document(db, key):
    row = db.execute("SELECT json FROM hub_preferences WHERE namespace=?", (key,)).fetchone()
    return json.loads(row[0]) if row else {}


def markers(db):
    return {key[len(PREFIX):]: raw for key, raw in db.execute(
        "SELECT namespace,json FROM hub_preferences WHERE namespace GLOB ?", (PREFIX + "*",))}


def evidence(db):
    reasons = defaultdict(set)
    checks = {
        "manual_tag": """SELECT b.canonical_id FROM hub_tag_assignments a
          JOIN hub_entity_bindings b ON b.id=a.target_binding_id
          WHERE b.module_id='places' AND b.entity_kind='place' AND a.provenance IS NOT 'automatic'
          UNION SELECT place_uuid FROM place_tag_cross_ref""",
        "alias_or_merge": "SELECT place_uuid FROM place_aliases UNION SELECT canonical_id FROM hub_entity_aliases",
        "opt_out": "SELECT place_uuid FROM place_geofence_transition_log WHERE transition='USER_OPT_OUT' AND bucket=0",
        "custom_rule": """SELECT place_uuid FROM place_geofence_configs WHERE enabled<>1 OR enter_enabled<>1
          OR exit_enabled<>1 OR enter_action<>'NOTIFY' OR exit_action<>'NOTIFY'""",
        "linked_record": """SELECT placeId FROM finance_transactions UNION SELECT placeId FROM finance_stores
          UNION SELECT placeId FROM finance_recurrences UNION SELECT luogo_id FROM sex_encounters
          UNION SELECT entity_canonical_id FROM hub_context_members UNION SELECT entity_id FROM alert_rules
          WHERE domain='PLACE' AND target_kind='ENTITY'""",
        "selected_check_in": "SELECT selected_place_id FROM check_in_attempts WHERE outcome='SUCCESS'",
        "place_edit": "SELECT entity_id FROM mutation_events WHERE event_type='places.place.updated'",
    }
    for reason, query in checks.items():
        for (uid,) in db.execute(query):
            if uid:
                reasons[uid].add(reason)
    for shipment in document(db, "shipments.v1").get("shipments", []):
        if shipment.get("placeId"):
            reasons[shipment["placeId"]].add("linked_record")
    verified = set()
    for uid, owner, kind, value in db.execute("SELECT place_uuid,owner_app,owner_type,owner_id FROM place_links"):
        if (owner, kind) == ("Google Timeline", "google_place_id"):
            if value and google_id(value) == uid:
                verified.add(uid)
            else:
                reasons[uid].add("other_google_identity")
        elif (owner, kind) != ("Luoghi", "visit_geofence_candidate"):
            reasons[uid].add("external_link")
    for uid, source in db.execute("SELECT DISTINCT place_id,source FROM place_events"):
        if source not in AUTO:
            reasons[uid].add("interactive_visit" if source in {"Luoghi", "Luoghi manual", "Luoghi geofence"}
                             else "unknown_visit")
    return reasons, verified


def classify(db):
    signals, verified = evidence(db)
    radius = document(db, "places.automatic-radius.v1")
    existing = markers(db)
    groups = {key: {} for key in (HISTORY, SAVED, REVIEW)}
    for uid, source, archived, created, updated, meters, notes, photo in db.execute(
            "SELECT uuid,source_app,archived,created_at,updated_at,radius_m,notes,photo_uri FROM places ORDER BY uuid"):
        why = signals[uid]
        if notes or photo:
            why.add("notes_or_photo")
        if updated != created:
            why.add("changed_timestamp")
        if (uid in radius and (not radius[uid] or radius[uid] != meters)) or (
                uid not in radius and meters not in (None, 75.0)):
            why.add("custom_radius")
        if archived:
            groups[REVIEW][uid] = ["already_inactive"]
        elif uid in existing:
            groups[SAVED if json.loads(existing[uid]).get("state") == "SAVED" else REVIEW][uid] = ["existing_choice"]
        elif source in GOOGLE:
            if uid not in verified:
                why.add("unverified_import_identity")
            if why:
                groups[REVIEW][uid] = sorted(why)
            else:
                groups[HISTORY][uid] = ["verified_import_only"]
        elif source == "Luoghi" and uid not in verified and why.intersection({
                "interactive_visit", "selected_check_in", "notes_or_photo", "manual_tag", "place_edit"}):
            groups[SAVED][uid] = ["local_record_with_user_activity"]
        else:
            groups[REVIEW][uid] = ["insufficient_intent"]
    return groups


def references(db):
    """Check direct soft links as well as native FK and profile-scoped identity resolution."""
    orphans = {}
    manifest = json.loads(MANIFEST.read_text())
    for item in manifest["logical_foreign_keys"]:
        if item["target"] != "places":
            continue
        table, (column,) = item["source"], item["columns"]
        query = f'SELECT "{column}" FROM "{table}" WHERE "{column}" IS NOT NULL EXCEPT SELECT uuid FROM places'
        orphans[table + "." + column] = sorted(row[0] for row in db.execute(query))
    for label, query in {
        "unbound": """SELECT uuid FROM places EXCEPT SELECT canonical_id FROM hub_entity_bindings
                      WHERE module_id='places' AND entity_kind='place'""",
        "canonical": """SELECT uuid FROM places EXCEPT SELECT canonical_id FROM hub_entities
                        WHERE owning_module='places' AND lifecycle='ACTIVE'""",
        "tags": """SELECT target_binding_id FROM hub_tag_assignments EXCEPT SELECT id FROM hub_entity_bindings""",
        "visits": "SELECT place_id FROM place_events EXCEPT SELECT uuid FROM places",
        "aliases": "SELECT canonical_id FROM hub_entity_aliases EXCEPT SELECT canonical_id FROM hub_entities",
    }.items():
        orphans[label] = sorted(row[0] for row in db.execute(query))
    known = {r[0] for r in db.execute("SELECT uuid FROM places UNION SELECT alias_canonical_id FROM hub_entity_aliases")}
    orphans["local_geofence_log"] = sorted({uid for (uid,) in db.execute(
        "SELECT DISTINCT place_uuid FROM place_geofence_transition_log WHERE place_uuid NOT GLOB 'osm:*'")} - known)
    orphans["collection"] = sorted(set(markers(db)) - known)
    for key in ("places.automatic-tags.v1", "places.automatic-radius.v1"):
        orphans[key] = sorted(set(document(db, key)) - known)
    shipments = document(db, "shipments.v1").get("shipments", [])
    orphans["shipments"] = sorted({s["placeId"] for s in shipments if s.get("placeId")} - known)
    return orphans


def invariants(db, limits):
    # Verify all base tables, including binary attachments. Derived search indexes are rebuilt
    # by existing triggers. Compare every pre-existing audit row while allowing new appends.
    state = {}
    for (name,) in db.execute("""SELECT name FROM sqlite_master WHERE type='table'
            AND name NOT GLOB 'sqlite_*' AND name NOT GLOB 'hub_history_fts*' AND name<>'hub_generation'"""):
        table = '"' + name.replace('"', '""') + '"'
        columns, predicate, args = "*", "", ()
        if name == "places":
            columns = ",".join('"' + row[1] + '"' for row in db.execute("PRAGMA table_info(places)") if row[1] != "archived")
        if name == "hub_preferences":
            predicate, args = " WHERE namespace NOT GLOB ?", (PREFIX + "*",)
        if name in {"hub_activity_log", "mutation_events", "hub_local_changes", "hub_entities"}:
            if name not in limits:
                limits[name] = db.execute(f"SELECT coalesce(max(rowid),0) FROM {table}").fetchone()[0]
            predicate, args = " WHERE rowid<=?", (limits[name],)
        h = hashlib.sha256()
        count = 0
        for row in db.execute(f"SELECT {columns} FROM {table}{predicate} ORDER BY rowid", args):
            h.update(repr(row).encode())
            count += 1
        state[name] = (count, h.hexdigest())
    return state


def summary(db):
    def one(sql):
        return db.execute(sql).fetchone()[0]
    return dict(public_log_ids=one("""SELECT count(DISTINCT place_uuid) FROM place_geofence_transition_log
                    WHERE place_uuid GLOB 'osm:*'"""),
                places=one("SELECT count(*) FROM places"),
                active=one("SELECT count(*) FROM places WHERE archived=0"),
                events=one("SELECT count(*) FROM place_events"),
                sessions=one("SELECT count(DISTINCT session_uuid) FROM place_events"),
                tags=one("""SELECT count(*) FROM hub_tag_assignments a JOIN hub_entity_bindings b
                          ON b.id=a.target_binding_id WHERE b.module_id='places' AND b.entity_kind='place'"""),
                rules=one("SELECT count(*) FROM place_geofence_configs"),
                eligible_rules=one("""SELECT count(*) FROM place_geofence_configs c JOIN places p ON p.uuid=c.place_uuid
                    WHERE p.archived=0 AND c.enabled=1 AND (c.enter_enabled OR c.exit_enabled)
                    AND NOT EXISTS (SELECT 1 FROM place_geofence_transition_log l WHERE l.place_uuid=p.uuid
                                    AND l.transition='USER_OPT_OUT' AND l.bucket=0)"""))


def transition(db, previous=None):
    """Only invoked on the restored staging copy. Roll back by batch and current state."""
    db.execute("BEGIN IMMEDIATE")
    try:
        if db.execute("SELECT 1 FROM hub_git_edit_context").fetchone():
            raise ValueError("Editing context in use")
        groups = classify(db)
        before = summary(db)
        flags = dict(db.execute("SELECT uuid,archived FROM places"))
        choices = markers(db)
        expected = choices.copy()
        prior_links = references(db)
        limits = {}
        original = invariants(db, limits)
        if previous is None:
            action, batch = "simulate", str(uuid.uuid4())
            requested = set(groups[HISTORY])
            targets = requested
        else:
            if previous["action"] != "simulate" or previous["status"] != "PASS_LOCAL":
                raise ValueError("Expected a validated simulation receipt")
            action, batch = "rollback", str(uuid.UUID(previous["batch"]))
            requested = set(previous["changed"])
            targets = {uid for uid in requested if flags.get(uid) == 1 and
                       json.loads(choices.get(uid, "{}")) == {"batch": batch, "state": "HISTORICAL"}}
        if targets:
            db.execute("INSERT INTO hub_git_edit_context(id,actor,source,reason,group_id) VALUES(1,?,?,?,?)",
                       ("migration", "places_collection", action, str(uuid.uuid4())))
        for uid in sorted(targets):
            if previous is None:
                expected[uid] = json.dumps({"state": "HISTORICAL", "batch": batch}, separators=(",", ":"))
                db.execute("INSERT INTO hub_preferences(namespace,json) VALUES(?,?)", (PREFIX + uid, expected[uid]))
            else:
                # The batch owns only the marker it introduced. A later choice cannot match it.
                db.execute("DELETE FROM hub_preferences WHERE namespace=? AND json=?", (PREFIX + uid, expected.pop(uid)))
            flags[uid] = int(previous is None)
            if db.execute("UPDATE places SET archived=? WHERE uuid=? AND archived<>?",
                          (flags[uid], uid, flags[uid])).rowcount != 1:
                raise ValueError("State conflict")
        if targets:
            db.execute("DELETE FROM hub_git_edit_context WHERE id=1")
        if flags != dict(db.execute("SELECT uuid,archived FROM places")) or markers(db) != expected:
            raise ValueError("Unexpected identity or collection change")
        if references(db) != prior_links or db.execute("PRAGMA foreign_key_check").fetchone():
            raise ValueError("Reference drift")
        # Activity triggers allocate new canonical identities. Only those backed by
        # a newly appended activity row may be added to the identity registry.
        if db.execute("""SELECT 1 FROM hub_entities h WHERE h.rowid>? AND
                (h.local_table<>'hub_activity_log' OR NOT EXISTS (
                 SELECT 1 FROM hub_activity_log a WHERE a.id=h.canonical_id AND a.rowid>?))""",
                      (limits["hub_entities"], limits["hub_activity_log"])).fetchone():
            raise ValueError("Unexpected canonical identity")
        final = invariants(db, limits)
        if original != final:
            raise ValueError("Unexpected content changes: " + str([k for k in original if original[k] != final.get(k)]))
        if previous is None and classify(db)[HISTORY]:
            raise ValueError("Second pass would change more places")
        after = summary(db)
        db.commit()
    except Exception:
        db.rollback()
        raise
    return dict(action=action, batch=batch, groups=groups,
                counts={k: len(v) for k, v in groups.items()},
                reasons={k: dict(Counter(r for reasons in v.values() for r in reasons)) for k, v in groups.items()},
                changed=sorted(targets), skipped=sorted(requested - targets), before=before, after=after,
                preserved_tables=len(original), reference_issues={k: len(v) for k, v in prior_links.items() if v})


def migrate(source: Path, output: Path, rollback: Path | None = None):
    source, output = source.resolve(), output.parent.resolve() / output.name
    backup = Path(str(output) + ".backup.db")
    receipt = Path(str(output) + ".validation.json")
    previous = json.loads(rollback.read_text()) if rollback else None
    request, recovered = publication_request(source, output, backup, receipt, stage_prefix=".ph-places-",
                                             intent={"rollback": digest(rollback) if rollback else None})
    if recovered is not None:
        return recovered
    output.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".ph-places-", dir=output.parent) as folder:
        frozen, stage = Path(folder) / "backup.db", Path(folder) / "target.db"
        with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as src, closing(sqlite3.connect(frozen)) as dst:
            src.backup(dst)
        with closing(sqlite3.connect(frozen)) as src, closing(sqlite3.connect(stage)) as dst:
            validate(src, 30)
            src.backup(dst)
            dst.execute("PRAGMA journal_mode=DELETE")
            dst.execute("PRAGMA foreign_keys=ON")
            validate(dst, 30)
            report = transition(dst, previous)
            validate(dst, 30)
        report.update(status="PASS_LOCAL", source_version=30, target_version=30, schema_integrity="PASS",
                      source_file_sha256=request["source_sha256"], source_snapshot_sha256=digest(frozen),
                      output_sha256=digest(stage), rollback_backup=str(backup))
        publish_validated_migration(frozen, stage, backup, output, receipt, report, request=request)
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--rollback", type=Path, help="Simulation receipt, applied only to a new copy")
    args = parser.parse_args()
    result = migrate(args.source, args.output, args.rollback)
    print(json.dumps({k: result[k] for k in ("status", "action", "counts", "reasons", "before", "after",
                                             "reference_issues", "preserved_tables", "output_sha256")} |
                     {"changed": len(result["changed"]), "skipped": len(result["skipped"])}, indent=2))
