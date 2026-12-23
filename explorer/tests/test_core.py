import json
import io
import sqlite3
import tempfile
import unittest
from contextlib import closing, redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

from starlette.testclient import TestClient
from explorer.app import application, main
from explorer.browse import matches, normalize
from explorer.search_index import build
from explorer.storage import CATALOG, ROOT, connect, current, install


class Foundations(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.source = Path(self.tmp.name)/"fixture.db"
        self.state = Path(self.tmp.name)/"private"
        room = json.loads((ROOT/CATALOG["room_schema_path"]).read_text())["database"]
        self.assertEqual(room["version"], CATALOG["room_schema_version"])
        self.assertEqual(room["identityHash"], CATALOG["room_identity_hash"])
        with closing(sqlite3.connect(self.source)) as db:
            for entity in room["entities"]:
                table = entity["tableName"]
                db.execute(entity["createSql"].replace("${TABLE_NAME}",table))
                for idx in entity.get("indices", []):
                    db.execute(idx["createSql"].replace("${TABLE_NAME}",table))
            for query in room["setupQueries"]:
                db.execute(query)
            db.execute(f"pragma user_version={int(room['version'])}")
            db.execute("create table specimen(id integer primary key, label text, marker text)")
            db.executemany("insert into specimen values (?,?,?)", [(i,f'città {i}', 'alpha' if i%2 else 'beta') for i in range(125)])
            db.commit()
        self.snapshot,_ = install(self.source,self.state)
        self.client = TestClient(application(self.state),base_url="http://localhost")

    def request(self,page,**p):
        return self.client.get(f"/s/{self.snapshot}/{page}",params=p)

    def test_atomic_rejection_preserves_prior_snapshot(self):
        with closing(connect(self.source)) as db:
            with self.assertRaises(sqlite3.OperationalError):
                db.execute("delete from specimen")
        broken = self.source.with_name("bad.db")
        broken.write_bytes(b"bad")
        with self.assertRaises(ValueError):
            install(broken,self.state)
        self.assertEqual(current(self.state),self.snapshot)
        Path(str(self.source)+"-wal").touch()
        with self.assertRaises(ValueError):
            install(self.source,self.state)
        self.assertFalse(any(self.state.glob(".incoming-*")))

    def test_mismatched_room_identity_preserves_active_snapshot(self):
        with closing(sqlite3.connect(self.source)) as db:
            db.execute("update room_master_table set identity_hash='invalid' where id=42")
            db.commit()
        with self.assertRaisesRegex(ValueError, "Firma dello schema Room inattesa"):
            install(self.source, self.state)
        self.assertEqual(current(self.state), self.snapshot)
        self.assertFalse(any(self.state.glob(".incoming-*")))

    def test_security_and_home(self):
        r = self.client.get("/")
        self.assertEqual(r.status_code,200)
        self.assertIn("Il tuo archivio",r.text)
        self.assertEqual(r.headers["Referrer-Policy"],"no-referrer")
        self.assertEqual(self.client.get("/",headers={"Host":"example.net"}).status_code,400)
        self.assertEqual(self.client.post("/").status_code,405)
        self.assertEqual(self.request("table",table="missing").status_code,400)

    def test_compound_search(self):
        r = self.request("search",table="specimen",q="CITTA 119",extra="alpha",op="AND")
        self.assertIn("città 119",r.text)
        self.assertIn("cell=label",r.text)
        self.assertNotIn("cell=label",self.request("search",table="specimen",q="citta 119",op="NOT",extra="alpha").text)
        self.assertEqual(matches(normalize("Roma"),normalize("Rma"),True),"approssimata")

    def test_pinned_navigation(self):
        with closing(sqlite3.connect(self.source)) as db:
            db.execute("insert into specimen values(125,'new','beta')")
            db.commit()
        sha,_ = install(self.source,self.state)
        self.assertNotEqual(self.snapshot,sha)
        self.assertIn(sha,self.client.get("/").url.path)
        r = self.request("search",table="specimen",q="new")
        self.assertNotIn("cell=label",r.text)

    def test_index_verifies_terms_and_filters_before_linking(self):
        build(self.state,self.snapshot)
        for q in ("CITTA 119", "ittà 119", "119"):
            body = self.request("search",table="specimen",q=q).text
            self.assertIn("cell=label",body)
        body = self.request("search",table="specimen",q="citta 119",op="NOT",extra="alpha").text
        self.assertNotIn("cell=label",body)
        r = self.request("search",from_table="specimen",from_key="[119]",from_cell="label")
        self.assertIn("città 119",r.text)

    def test_technical_objects(self):
        r = self.request("technical",object="sqlite_schema")
        self.assertEqual(r.status_code,200)
        self.assertIn("Definizione SQLite",r.text)

    def test_corrupt_optional_index_preserves_search_and_can_be_rebuilt(self):
        build(self.state,self.snapshot)
        index = self.state/(self.snapshot+".cache")/"search-v1.sqlite"
        index.write_bytes(b"unreadable index")

        result = self.request("search",table="specimen",q="CITTA 119")
        self.assertEqual(200,result.status_code)
        self.assertIn("cell=label",result.text)
        resumed = self.request("search",table="specimen",q="CITTA 119",after_id="1",fragment="1")
        self.assertEqual(200,resumed.status_code)
        self.assertIn("Riprendi dall’inizio",resumed.text)
        self.assertNotIn("cell=label",resumed.text)

        build(self.state,self.snapshot)
        with closing(connect(index)) as db:
            self.assertEqual("ok",db.execute("pragma quick_check(1)").fetchone()[0])
        self.assertIn("cell=label",self.request("search",table="specimen",q="CITTA 119").text)

    def test_import_reports_committed_snapshot_when_optional_index_cannot_be_built(self):
        status = io.StringIO()
        with (
            patch("sys.argv", ["explorer", "import", str(self.source)]),
            patch("explorer.app.STATE", self.state),
            patch("explorer.search_index.build", side_effect=sqlite3.OperationalError),
            patch("explorer.app.os.umask"),
            redirect_stdout(io.StringIO()),
            redirect_stderr(status),
        ):
            main()

        self.assertEqual(self.snapshot,current(self.state))
        self.assertIn("Snapshot importato",status.getvalue())
        self.assertIn("cell=label",self.request("search",table="specimen",q="CITTA 119").text)

    def test_nested_boolean_search_and_negative_only(self):
        build(self.state,self.snapshot)
        q = '("città 119" OR "città 122") AND NOT beta'
        r = self.request("search",table="specimen",expr=q)
        self.assertIn('cell=label',r.text)
        self.assertIn('>città 119</a>',r.text)
        self.assertNotIn('>città 122</a>',r.text)
        self.assertIn("condizione negativa",self.request("search",table="specimen",expr="NOT beta").text)
        self.assertIn("Parentesi incompleta",self.request("search",expr="(alpha").text)

    def test_grid_position_under_filter_and_reverse_sort(self):
        r = self.request("table",table="specimen",key="[1]",cell="label",sort="id",dir="desc",column="marker",value="alpha")
        self.assertEqual(r.status_code,200)
        self.assertIn('Da riga 61',r.text)
        self.assertIn('id="hit"',r.text)
        self.assertIn('città 1<a',r.text)
