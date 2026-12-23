import hashlib
import io
import json
import os
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch
from urllib.parse import urlencode

from PIL import Image
from explorer import atlas


class Context:
    def __init__(self, db, root):
        self.db = db
        self.db.row_factory = sqlite3.Row
        self.cache_dir = Path(root)
        self.catalog = json.loads((Path(__file__).resolve().parents[2] / "docs/DATABASE_RELATIONS.json").read_text())
        self.schema, self.pk = {}, {}
        for t, in db.execute("SELECT name FROM pragma_table_list WHERE schema='main' AND type='table' AND name NOT LIKE 'sqlite_%'"):
            fields = list(db.execute("SELECT name,pk FROM pragma_table_info(?) ORDER BY cid", (t,)))
            self.schema[t] = [r[0] for r in fields]
            self.pk[t] = [r[0] for r in sorted(fields, key=lambda r: r[1]) if r[1]] or ["rowid"]

    def key(self, t, row):
        return [row[k] for k in self.pk[t]]

    def fetch(self, t, key):
        cols = "rowid AS rowid,*" if self.pk[t] == ["rowid"] else "*"
        where = " AND ".join(atlas._q(k) + " IS ?" for k in self.pk[t])
        return self.db.execute(f"SELECT {cols} FROM {atlas._q(t)} WHERE {where}", key).fetchone()

    def row_url(self, t, key):
        return self.url("record", table=t, key=json.dumps(key))

    def url(self, page, **params):
        return "/" + page + "?" + urlencode(params)

    def render(self, template, **data):
        return data


def png(shade, level=6):
    dst = io.BytesIO()
    Image.new("RGB", (12, 12), shade).save(dst, format="PNG", compress_level=level)
    return dst.getvalue()


def direct(ctx, table, row, incoming=False):
    for r in ctx.db.execute("SELECT \"from\",\"table\",\"to\" FROM pragma_foreign_key_list(?)", (table,)):
        if row[r[0]] is not None:
            yield {"table": r[1], "key": [row[r[0]]], "label": "Proprietario"}


class AtlasTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.executescript("""
            CREATE TABLE places(uuid TEXT PRIMARY KEY,nickname,lat,lon,photo_uri,first_check_in_at_place);
            CREATE TABLE contacts(id INTEGER PRIMARY KEY);
            CREATE TABLE contact_fields(id INTEGER PRIMARY KEY, contact_id REFERENCES contacts, field_type, value);
            CREATE TABLE people_photos(field_id INTEGER PRIMARY KEY REFERENCES contact_fields(id),contact_id REFERENCES contacts(id),bytes BLOB,created_at);
            CREATE TABLE place_events(id INTEGER PRIMARY KEY,session_uuid,place_id,event_type,timestamp);
            CREATE TABLE arbitrary(x, any TEXT,other);
            CREATE TABLE finance_attachments(id TEXT PRIMARY KEY,kind,mimeType,uri);
            CREATE TABLE personalhub_backup_finance_files(id TEXT PRIMARY KEY REFERENCES finance_attachments(id),size,sha256);
            CREATE TABLE personalhub_backup_finance_chunks(id REFERENCES personalhub_backup_finance_files(id),part,bytes,PRIMARY KEY(id,part));
            CREATE INDEX event_place ON place_events(place_id);
            INSERT INTO contacts VALUES(1);
            INSERT INTO contact_fields VALUES(2,1,'photo','content://somewhere');
            INSERT INTO contact_fields VALUES(3,1,'photo','content://elsewhere');
            INSERT INTO places VALUES('p','Parco',50,9,'content://local',null),('q','Casa',52,9,'',null),('w','Senza',null,3,'',null);
            INSERT INTO place_events VALUES(1,'one','p','CHECK_IN',1735689600000),(2,'one','p','CHECK_OUT',1735693200000),
              (3,'two','p','CHECK_IN',1735776000000),(4,'bad','q','CHECK_OUT',1735776000000);
            INSERT INTO finance_attachments VALUES('a','photo','image/png','content://a');
        """)
        self.photo = png((10,100,230))
        db.execute("INSERT INTO people_photos VALUES(2,1,?,1735689600000)", (self.photo,))
        db.execute("INSERT INTO arbitrary VALUES(1,?,?)", (self.photo, b"not an image"))
        data = png((10,101,230), 1)
        db.execute("INSERT INTO personalhub_backup_finance_files VALUES('a',?,?)", (len(data), hashlib.sha256(data).hexdigest()))
        for i, chunk in enumerate([data[:42], data[42:]]):
            db.execute("INSERT INTO personalhub_backup_finance_chunks VALUES('a',?,?)", (i,chunk))
        self.ctx = Context(db, self.tmp.name)

    def inventory(self):
        return atlas._inventory(self.ctx, related=direct)

    def test_gallery_dynamic_types_context_missing_and_dedup(self):
        inv = self.inventory()
        self.assertEqual(len(inv["images"]), 3)
        self.assertEqual({(m["table"], tuple(m["key"])) for m in inv["missing"]}, {("places",("p",)),("contact_fields",(3,))})
        image = next(i for i in inv["images"] if i["table"]=="people_photos")
        self.assertEqual((image["day"], image["module"]), ("2025-01-01","people"))
        with patch.object(atlas, "_cached", return_value=inv):
            gallery = atlas.handle(self.ctx, "gallery", {"contacts":"[1]","day":"2025-01-01"})
            self.assertEqual(gallery["found"],1)
            self.assertEqual(gallery["dup"][image["hash"]],2)
            self.assertEqual(len(gallery["similar"][image["hash"]]),1)
            self.assertEqual(atlas._gallery(self.ctx,{"mode":"exact"})["found"],2)
            with patch.dict("sys.modules", {"explorer.semantics": type("Edges", (), {"edges": staticmethod(direct)})}):
                self.assertEqual(atlas._gallery(self.ctx,{"key":"[2]","table":"contact_fields"})["found"],1)
            self.assertEqual(sum(row[2] for row in gallery["stats"]["table"]),gallery["total"])
            self.assertEqual(sum(row[2] for row in gallery["stats"]["module"]),gallery["total"])

    def test_media_validation_chunks_and_accounting(self):
        params = dict(table="arbitrary", key="[1]", cell="any")
        self.assertEqual(atlas.handle(self.ctx,"media",params), (self.photo,"image/png"))
        preview, typ = atlas._media(self.ctx, params | {"thumb":"1"})
        self.assertEqual(typ,"image/png")
        self.assertEqual(Image.open(io.BytesIO(preview)).size,(12,12))
        for cell in ("other", "missing", 'any" OR 1=1'):
            with self.assertRaises(ValueError):
                atlas._media(self.ctx,params | {"cell":cell})
        self.assertIsInstance(atlas._media(self.ctx,dict(table=atlas.FILES,key='["a"]',cell=atlas.ASSEMBLED))[0],bytes)
        inv = self.inventory()
        with patch.object(atlas,"_cached",return_value=inv):
            sp = atlas.handle(self.ctx,"space",{})
            self.assertEqual(sum(i["size"] for i in sp["physical"]), sp["db_size"])
            self.assertEqual({i["name"]:i["size"] for i in sp["logical"]}["arbitrary"],len(self.photo)+len(b"not an image"))
        self.ctx.db.execute("UPDATE personalhub_backup_finance_files SET sha256='invalid'")
        self.assertIsNone(atlas._assemble(self.ctx,"a"))
        self.assertEqual(len(self.inventory()["warnings"]),1)

    def test_data_uri_and_nonimage(self):
        import base64
        self.ctx.db.execute("INSERT INTO arbitrary(any) VALUES(?)",("data:image/png;base64,"+base64.b64encode(self.photo).decode(),))
        self.assertEqual(len(self.inventory()["images"]),4)

    def test_visits_compare_outliers_and_filters(self):
        pages = atlas.handle(self.ctx, "places", {"from":"2025-01-02","to":"2025-01-02","bfrom":"2025-01-01","bto":"2025-01-01"})
        self.assertEqual(len(pages["unmapped"]),1)
        markers = {m["name"]:m for m in pages["markers"]}
        self.assertEqual((markers["Parco"]["count"],markers["Parco"]["previous"]),(1,1))
        self.assertEqual(markers["Casa"]["status"],"Registro visite incompleto")
        self.assertEqual(len(pages["route"]),1)
        result = atlas.handle(self.ctx,"places", {"show":"visits","place":"p"})
        self.assertEqual([len(v["records"]) for v in result["visits"]],[1,2])
        with self.assertRaises(ValueError):
            atlas.handle(self.ctx,"places",{"from":"2025-01-03","to":"2025-01-01"})

    def test_timer_context_and_legacy_visit(self):
        db = self.ctx.db
        db.executescript("""
            CREATE TABLE hub_contexts(id PRIMARY KEY,context_type_id);
            CREATE TABLE hub_context_members(context_id,entity_id);
            CREATE TABLE hub_entity_bindings(id PRIMARY KEY,module_id,entity_kind,canonical_id);
            CREATE TABLE sessions(canonical_id PRIMARY KEY,start_ms,end_ms);
            INSERT INTO hub_contexts VALUES('ctx','timer_activity');
            INSERT INTO hub_context_members VALUES('ctx','t'),('ctx','pl');
            INSERT INTO hub_entity_bindings VALUES('t','timer','session','one'),('pl','places','place','p');
            INSERT INTO sessions VALUES('one',1735689600000,1735693200000);
            INSERT INTO place_events VALUES(5,'','p','CHECK_IN',1735862400000),(6,'','p','CHECK_OUT',1735862500000);
        """)
        ctx = Context(db,self.tmp.name)
        visits, ok = atlas._visits(ctx)
        self.assertTrue(ok)
        self.assertEqual(sum(v["place"]=="p" for v in visits),3)
        self.assertEqual(sum(v["source"]=="Contesto Timer" for v in visits),1)
        self.assertEqual(sum(v["records"]==[("place_events",[5]),("place_events",[6])] for v in visits),1)

    def test_sidecar_atomic_permissions(self):
        with patch.object(atlas,"_inventory",return_value={"images":[]}) as build:
            self.assertEqual(atlas._cached(self.ctx),{"images":[]})
            self.assertEqual(atlas._cached(self.ctx),{"images":[]})
            build.assert_called_once()
        self.assertEqual(os.stat(Path(self.tmp.name)/atlas.CACHE).st_mode & 0o077,0)


if __name__ == "__main__":
    unittest.main()
