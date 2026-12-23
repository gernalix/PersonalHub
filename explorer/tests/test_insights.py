import contextlib
import json
import sqlite3
import tempfile
import unittest
from datetime import datetime
from pathlib import Path
from urllib.parse import urlencode

from jinja2 import ChoiceLoader, DictLoader, Environment, FileSystemLoader, select_autoescape

from explorer import insights as ix
from explorer.context import NAMES


class Snapshot:
    def __init__(self, path, sha, db=None):
        self.meta = {"schema":28}
        self.snap, self.cache_dir = sha, path/sha
        self.db = db or sqlite3.connect(":memory:")
        self.db.row_factory = sqlite3.Row
        self.catalog = {"room_tables": [{"table":"places","classification":"canonical","module":"places"}]}
        self.refresh()
        self.registry = {sha:self}
        templates = FileSystemLoader(Path(ix.__file__).parent/"templates")
        base = DictLoader({"base.html":"{% block head %}{% endblock %}{% block content %}{% endblock %}"})
        self.env = Environment(loader=ChoiceLoader([templates,base]),autoescape=select_autoescape())

    def refresh(self):
        self.schema, self.pk, self.types = {}, {}, {}
        for t, in self.db.execute("SELECT name FROM pragma_table_list WHERE type='table' AND name NOT LIKE 'sqlite_%'"):
            cols=self.db.execute("SELECT name,pk,type FROM pragma_table_info(?)",(t,)).fetchall()
            self.schema[t]=[c[0] for c in cols]
            self.types[t]={c[0]:c[2] for c in cols}
            self.pk[t]=[c[0] for c in sorted(cols,key=lambda c:c[1]) if c[1]] or ["rowid"]

    def render(self, template, **kw):
        self.last=kw
        return self.env.get_template(template).render(ctx=self,p=self.p,page=self.page,names=NAMES,**kw)

    def view(self,page,**params):
        self.page,self.p=page,params
        return ix.handle(self,page,params)

    def url(self,page,**kw):
        return f"/s/{self.snap}/{page}?"+urlencode(kw)

    def row_url(self,table,key):
        return self.url("record",table=table,key=json.dumps(key))

    def key(self,t,r):
        return [r[k] for k in self.pk[t]]

    def snapshots(self):
        return list(self.registry)

    @contextlib.contextmanager
    def other(self,sha):
        yield self.registry[sha]

    def fetch(self,t,key):
        return self.db.execute(f"SELECT * FROM {ix.ident(t)} WHERE {ix.ident(self.pk[t][0])} IS ?",key).fetchone()


class InsightsTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.ctx = self.snapshot("b")

    def snapshot(self,sha):
        c=Snapshot(self.root,sha)
        self.addCleanup(c.db.close)
        c.db.executescript("""
            CREATE TABLE places(id INTEGER PRIMARY KEY, name TEXT);
            CREATE TABLE place_events(id INTEGER PRIMARY KEY, place_id INTEGER REFERENCES places, event_type TEXT, timestamp INTEGER);
            CREATE TABLE sessions(id INTEGER PRIMARY KEY,start_ms INTEGER,end_ms INTEGER,deleted_at_ms INTEGER);
            CREATE TABLE hub_entities(canonical_id TEXT PRIMARY KEY,entity_kind TEXT,local_table TEXT,local_key TEXT,lifecycle TEXT);
            CREATE TABLE finance_transactions(id INTEGER PRIMARY KEY,occurredAt INTEGER,amount TEXT,currency TEXT);
            CREATE TABLE word_entries(id INTEGER PRIMARY KEY,created_at_utc_ms INTEGER);
            CREATE TABLE backup_metadata(exported_at INTEGER);
            CREATE TABLE hub_git_history_index(id TEXT PRIMARY KEY,occurred_at INTEGER,table_name TEXT,row_key TEXT,source TEXT,operation TEXT,display_before TEXT,display_after TEXT,changed_columns TEXT);
        """)
        c.refresh()
        return c

    def test_timezone_rollover_and_synchronized_lanes(self):
        stamp=int(datetime.fromisoformat("2026-07-01T22:15:00+00:00").timestamp()*1000)
        self.ctx.db.execute("INSERT INTO place_events VALUES(1,NULL,'CHECK_IN',?)",(stamp,))
        self.ctx.db.execute("INSERT INTO word_entries VALUES(1,?)",(stamp+2000,))
        html=self.ctx.view("day",date="2026-07-02")
        self.assertIn("00:15:00 CEST",html)
        self.assertEqual(self.ctx.last["parallel"]["places"][0],1)
        self.assertEqual(self.ctx.last["parallel"]["wordpulse"][0],1)
        self.ctx.view("timeline",start="2026-07-02",end="2026-07-02",module="places")
        self.assertEqual(len(self.ctx.last["events"]),1)
        self.assertTrue(self.ctx.last["events"][0]["url"].startswith("/s/b/record?"))
        self.assertEqual(self.ctx.db.execute("SELECT count(*) FROM sqlite_master WHERE name='events'").fetchone()[0],0)
        self.assertEqual(ix.warm_timeline(self.ctx).stat().st_mode & 0o777,0o600)

    def test_dst_hours_split_and_separate_currency_metrics(self):
        def ms(value):
            return int(datetime.fromisoformat(value).timestamp()*1000)
        start = ms("2026-03-28T23:00:00+01:00")
        end = ms("2026-03-30T01:00:00+02:00")
        db=self.ctx.db
        db.executemany("INSERT INTO sessions VALUES(?,?,?,?)",[(1,start,end,None),(2,start,end,start)])
        db.executemany("INSERT INTO finance_transactions VALUES(?,?,?,?)",[(1,start,"-12.50","DKK"),(2,start,"4","DKK"),(3,start,"-7.20","EUR")])
        db.executemany("INSERT INTO place_events VALUES(?,NULL,?,?)",[(1,"CHECK_IN",start),(2,"CHECK_OUT",end)])
        with ix.temporal_db(self.ctx) as cache:
            totals,_=ix.metric_series(self.ctx,cache,"hours",2026,"")
            self.assertEqual(totals,{"2026-03-28":1,"2026-03-29":23,"2026-03-30":1})
            vals,_=ix.metric_series(self.ctx,cache,"spend",2026,"DKK")
            self.assertEqual(str(vals["2026-03-28"]),"12.50")
            self.assertEqual(sum(ix.metric_series(self.ctx,cache,"visits",2026,"")[0].values()),1)
        html=self.ctx.view("heatmap",year="2024",metric="visits")
        self.assertIn("2024-02-29",html)
        self.assertEqual(html.count('aria-label="2024-'),366)

    def test_canonical_diff_and_observation_without_false_matches(self):
        old=self.snapshot("a")
        for ctx,rows in [(old,[(1,"u","Old"),(2,"lost","Same")]),(self.ctx,[(9,"u","New"),(2,"added","Same")])]:
            for local,canonical,name in rows:
                ctx.db.execute("INSERT INTO places VALUES(?,?)",(local,name))
                ctx.db.execute("INSERT INTO hub_entities VALUES(?,'places/place','places',?,'ACTIVE')",(canonical,str(local)))
            ctx.db.execute("INSERT INTO places VALUES(99,'Unregistered')")
            ctx.db.execute("INSERT INTO backup_metadata VALUES(?)",(1800000000000 if ctx is self.ctx else 1700000000000,))
        self.ctx.registry["a"]=old
        self.ctx.view("compare",other="a",table="places")
        counts=self.ctx.last["summaries"][0][1]
        self.assertEqual(counts,dict(added=1,modified=1,removed=1,unchanged=0,excluded_before=1,excluded_after=1))
        self.assertEqual(len(self.ctx.last["samples"]),3)
        self.ctx.db.execute("INSERT INTO hub_git_history_index VALUES('j',1800000000000,'places',hex(quote(9)),'ui','UPDATE','One','Two','name')")
        html=self.ctx.view("history",table="places",key="[9]")
        self.assertIn("One",html)
        self.assertIn("Two",html)
        self.assertIn("Old",html)
        self.assertIn("New",html)
        self.assertNotIn("Unregistered",html)

    def test_legacy_domain_id_excludes_duplicate_missing_and_reused_local_key(self):
        ctx=self.ctx
        ctx.db.executescript("""
            DROP TABLE hub_entities;
            ALTER TABLE places ADD COLUMN uuid TEXT;
            INSERT INTO places VALUES(1,'A','good'),(2,'B','dupe'),(3,'C','dupe'),(4,'D','');
        """)
        ctx.refresh()
        self.assertEqual([i for i,r in ix.identity_rows(ctx,"places")],[("places/place","good")])
        self.assertIsNone(ix.row_identity(ctx,"places",[2]))
        self.assertEqual(ix.row_identity(ctx,"places",[1]),("places/place","good"))

    def test_midnight_spans_and_embedded_timer_periods_skip_room_mirrors(self):
        c=self.ctx
        start=int(datetime.fromisoformat("2026-07-01T12:00:00+02:00").timestamp()*1000)
        stop=int(datetime.fromisoformat("2026-07-03T12:00:00+02:00").timestamp()*1000)
        c.db.execute("CREATE TABLE snapshot(id INTEGER PRIMARY KEY,json TEXT,saved_at_ms INTEGER)")
        data={"lifePeriods":[{"title":"Periodo","startMs":start,"endMs":stop}],
              "closedSessions":[{"sessionId":3,"sessionTitle":"Mirror","startTs":start,"endTs":stop}]}
        c.db.execute("INSERT INTO snapshot VALUES(1,?,?)",(json.dumps(data),start))
        c.db.execute("INSERT INTO sessions VALUES(?,?,?,NULL)",(3,start,stop))
        c.refresh()
        c.view("day",date="2026-07-02")
        self.assertEqual(sorted(s["hours"] for s in c.last["spans"]),[24,24])
        with ix.temporal_db(c) as cache:
            self.assertEqual(cache.execute("SELECT count(*) FROM events WHERE field LIKE 'json.lifePeriods%'").fetchone()[0],2)
            self.assertEqual(cache.execute("SELECT count(*) FROM events WHERE field LIKE 'json.closedSessions%'").fetchone()[0],0)

    def test_typed_local_history_preserves_before_after(self):
        c=self.ctx
        c.db.executescript("""
            CREATE TABLE hub_local_changes(sequence INTEGER PRIMARY KEY,occurred_at INTEGER,source TEXT,operation TEXT,
                table_name TEXT,before_key TEXT,after_key TEXT,columns TEXT,before_payload TEXT,after_payload TEXT,payload_version INTEGER);
            INSERT INTO places VALUES(7,'value');
            INSERT INTO hub_local_changes VALUES(1,1800000000000,'ui','UPDATE','places','i7','i7','name','t4F6C64','t4E6577',2);
        """)
        c.refresh()
        html=c.view("history",table="places",key="[7]")
        self.assertIn("name = Old",html)
        self.assertIn("name = New",html)

    def test_builder_trusted_join_and_bound_text(self):
        db=self.ctx.db
        db.execute("INSERT INTO places VALUES(1,'<Uscita>')")
        db.execute("INSERT INTO place_events VALUES(1,1,'CHECK_IN',1)")
        opts=ix.query_options(self.ctx,"place_events")
        self.assertEqual(len(opts),1)
        params=dict(table="place_events",join="1",field1="b.name",field2="a.event_type",field3="",filter="b.name",op="eq")
        html=self.ctx.view("query",**params,value="<Uscita>")
        self.assertIn("&lt;Uscita&gt;",html)
        self.assertIn("LEFT JOIN",html)
        self.assertEqual(len(self.ctx.last["records"]),1)
        self.assertIn("/record?",self.ctx.last["records"][0]["joined"])
        self.ctx.view("query",**params,value="' OR 1=1 --")
        self.assertFalse(self.ctx.last["records"])
        self.ctx.view("query",table="places",field1="id);drop table places;--",sort="unknown",direction="ATTACH")
        self.assertEqual(self.ctx.last["fields"][0],"a.id")
        self.assertEqual(db.execute("SELECT count(*) FROM places").fetchone()[0],1)

    def test_pivot_numeric_validation_page_and_chart(self):
        self.ctx.db.executemany("INSERT INTO finance_transactions VALUES(?,1,?,?)",
                                [(1,"12.25","EUR"),(2,"-25.25","EUR"),(3,"bad","EUR"),(4,None,"DKK")])
        html=self.ctx.view("pivot",table="finance_transactions",row="currency",col="occurredAt",agg="avg",value_col="amount")
        self.assertEqual(dict(self.ctx.last["rows"]),{"DKK":["—"],"EUR":["-6.5"]})
        self.assertIn("Grafico della pagina",html)
        self.assertIn('x="1.0"',html)
        self.ctx.db.executemany("INSERT INTO places VALUES(?,?)",[(i,str(i)) for i in range(22)])
        self.ctx.view("pivot",table="places",row="id")
        self.assertTrue(self.ctx.last["links"][1])
        self.ctx.view("pivot",table="places",row="id",offset="20")
        self.assertEqual(len(self.ctx.last["rows"]),2)
        self.assertIsNone(self.ctx.last["links"][1])
