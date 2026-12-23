import json
import sqlite3
import unittest
from pathlib import Path
from urllib.parse import urlencode

from jinja2 import ChoiceLoader, DictLoader, Environment, FileSystemLoader

from explorer import semantics as sm

ROOT = Path(__file__).resolve().parents[2]


class Context:
    def __init__(self, db, template_dir=None):
        self.db = db
        self.db.row_factory = sqlite3.Row
        self.catalog = json.loads((ROOT / "docs/DATABASE_RELATIONS.json").read_text())
        self.schema, self.pk = {}, {}
        for (name,) in db.execute("select name from pragma_table_list where schema='main' and type='table' and name not like 'sqlite_%'"):
            info = db.execute("select name,pk from pragma_table_info(?)", [name]).fetchall()
            self.schema[name] = [r[0] for r in info]
            self.pk[name] = [k for k,n in sorted(info,key=lambda r:r[1]) if n] or ["rowid"]
        self.snap = "a"*64
        self.meta = {"schema":28}
        self.env = Environment(autoescape=True,loader=ChoiceLoader([
            FileSystemLoader(ROOT/"explorer/templates"), DictLoader({"base.html":"{% block content %}{% endblock %}"})]))
        self.page = "record"
        self.p = {}

    def url(self, page, **kw):
        return f"/s/{self.snap}/{page}" + ("?"+urlencode(kw) if kw else "")

    def row_url(self,t,key):
        return self.url("record",table=t,key=sm.keytext(key))

    def key(self,t,row):
        return [row[c] for c in self.pk[t]]

    def fetch(self,t,key):
        where = " AND ".join(sm.qi(c)+" IS ?" for c in self.pk[t])
        return self.db.execute(f"SELECT {','.join(map(sm.qi,self.pk[t]))}, * FROM {sm.qi(t)} WHERE {where}",key).fetchone()

    def render(self,template,**kw):
        return self.env.get_template(template).render(ctx=self,page=self.page,p=self.p,names={},**kw)


class SemanticTests(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.db.executescript("""
            CREATE TABLE contacts(id INTEGER PRIMARY KEY, public_id TEXT);
            CREATE TABLE contact_fields(id INTEGER PRIMARY KEY,contact_id INTEGER REFERENCES contacts(id),field_type TEXT,value TEXT);
            CREATE TABLE finance_transactions(id INTEGER PRIMARY KEY, personId INTEGER, uuid TEXT, amount REAL, currency TEXT);
            CREATE TABLE hub_entities(canonical_id TEXT PRIMARY KEY, entity_kind TEXT, owning_module TEXT,local_table TEXT,local_key TEXT,lifecycle TEXT);
            CREATE TABLE hub_entity_aliases(alias_canonical_id TEXT PRIMARY KEY,canonical_id TEXT);
            CREATE TABLE hub_sync_known(table_name TEXT,row_key TEXT,PRIMARY KEY(table_name,row_key));
            CREATE TABLE composite(a TEXT,b INTEGER,PRIMARY KEY(a,b));
            CREATE TABLE child(a TEXT,b INTEGER,FOREIGN KEY(a,b) REFERENCES composite);
            CREATE TABLE sessions(id INTEGER PRIMARY KEY,title TEXT);
            CREATE TABLE session_tags(session_id INTEGER,tag_id INTEGER,PRIMARY KEY(session_id,tag_id));
            CREATE TABLE snapshot(id INTEGER PRIMARY KEY,json TEXT);
            CREATE TABLE hub_activity_log(id TEXT PRIMARY KEY,occurred_at INTEGER,source_table TEXT,source_row_key TEXT,entity_id TEXT,module_id TEXT,entity_kind TEXT,before_payload TEXT,after_payload TEXT,payload_columns TEXT,origin TEXT,action TEXT);
            CREATE TABLE finance_accounts(id TEXT PRIMARY KEY,name TEXT);
            CREATE TABLE hub_preferences(namespace TEXT PRIMARY KEY,json TEXT);
            CREATE TABLE alert_rules(id TEXT PRIMARY KEY,domain TEXT,target_kind TEXT,entity_id TEXT);
            CREATE TABLE places(uuid TEXT PRIMARY KEY,nickname TEXT);
            INSERT INTO contacts VALUES(1,'can');
            INSERT INTO contact_fields VALUES(1,1,'name','<person>');
            INSERT INTO finance_transactions VALUES(4,1,'tx',10,'DKK'),(5,404,'orphan',NULL,NULL);
            INSERT INTO hub_entities VALUES('can','people/person','people','contacts','1','ACTIVE'),
                ('old','people/person','people','contacts','2','MERGED'),
                ('dead','people/person','people','contacts','3','TOMBSTONED');
            INSERT INTO hub_entity_aliases VALUES('old','can');
            INSERT INTO composite VALUES('O''Brien',2);
            INSERT INTO child VALUES('O''Brien',2);
            INSERT INTO sessions VALUES(7,'Session');
            INSERT INTO session_tags VALUES(7,5);
            INSERT INTO snapshot VALUES(1,'{"tags":[{"id":5,"name":"Blue"}],"tasks":[{"id":9,"tagIds":[5]}]}');
            INSERT INTO hub_activity_log VALUES('event',10000,'finance_transactions','tx','tx','soldi','transaction','31','32','amount','editor','update');
            INSERT INTO finance_accounts VALUES('acct','Account');
            INSERT INTO places VALUES('p','Place');
            INSERT INTO alert_rules VALUES('a','PLACE','ENTITY','p'),('b','TIMER','TAGS','p');
        """)
        self.ctx = Context(self.db)
        self.db.execute("INSERT INTO hub_sync_known VALUES('composite',?)",[sm.encode_journal_key(self.ctx,["O'Brien",2])])
        data = {"reconciliation":json.dumps({"account_links":{"foreign":"acct"}})}
        self.db.execute("INSERT INTO hub_preferences VALUES(?,?)",["soldi.banking.v1",json.dumps(data)])

    def tearDown(self):
        self.db.close()

    def hits(self,t,k,incoming=False):
        return list(sm.edges(self.ctx,t,self.ctx.fetch(t,k),incoming))

    def test_native_logical_backlinks_and_composites(self):
        incoming = self.hits("contacts",[1],True)
        self.assertTrue(any(e["table"]=="finance_transactions" and e["kind"]=="catalogo" for e in incoming))
        self.assertTrue(any(e["table"]=="contact_fields" and e["kind"]=="SQL" for e in incoming))
        edges=self.hits("child",[1])
        self.assertTrue(any(e["key"]==["O'Brien",2] for e in edges))
        self.assertEqual(sm.fk_links(self.ctx,"contact_fields",self.ctx.fetch("contact_fields",[1]))["contact_id"][0]["label"],"<person>")
        rev=self.hits("composite",["O'Brien",2],True)
        self.assertEqual({e["table"] for e in rev},{"child","hub_sync_known"})
        j=next(e for e in rev if e["table"]=="hub_sync_known")
        self.assertTrue(any(e["key"]==["O'Brien",2] for e in self.hits(j["table"],j["key"])))
        self.assertIsNone(sm.journal_decode("bogus"))

    def test_identity_lifecycle_and_alias_cycle(self):
        self.assertEqual(sm.identity(self.ctx,"contacts",self.ctx.fetch("contacts",[1]))["id"],"can")
        self.assertIsNotNone(sm.resolve(self.ctx,"people/person","old")["url"])
        self.assertEqual(sm.resolve(self.ctx,"people/person","old")["chain"],["old","can"])
        for kind,cid in (("people/person","dead"),("other","can"),("people/person","absent")):
            self.assertIsNone(sm.resolve(self.ctx,kind,cid)["url"])
        self.db.execute("UPDATE hub_entity_aliases SET canonical_id='old'")
        self.assertIn("Ciclo",sm.resolve(self.ctx,"people/person","old")["state"])

    def test_discriminated_edges_and_json_both_directions(self):
        self.assertEqual([e["key"] for e in self.hits("places",["p"],True) if e["table"]=="alert_rules"],[["a"]])
        self.assertFalse(any(e["table"]=="places" for e in self.hits("alert_rules",["b"])))
        for t,k,other in (("hub_preferences",["soldi.banking.v1"],"finance_accounts"),
                          ("session_tags",[7,5],"snapshot")):
            e=next(e for e in self.hits(t,k) if e["table"]==other)
            self.assertTrue(any(b["key"]==k for b in self.hits(other,e["key"],True)))
        snap=self.ctx.fetch("snapshot",[1])
        info=sm.json_record(self.ctx,snap,dict(group="tags",item="0"))
        self.assertTrue(any("tasks[0]" in label for label,_ in info["items"]))
        self.assertTrue(any("session_tags.tag_id" in label for label,_ in info["items"]))
        self.assertTrue(any("tags[0]" in label for label,_ in sm.json_record(self.ctx,snap,dict(group="tasks",item="0"))["items"]))

    def test_different_json_objects_do_not_share_a_graph_vertex(self):
        self.db.execute("INSERT INTO sessions VALUES(8,'Other')")
        self.db.execute("INSERT INTO session_tags VALUES(8,6)")
        self.db.execute("UPDATE snapshot SET json=?", [json.dumps({"tags":[{"id":5},{"id":6}],
                                                                      "tasks":[{"id":9,"tagIds":[5]}]})])
        first=("session_tags",self.ctx.fetch("session_tags",[7,5]))
        second=("session_tags",self.ctx.fetch("session_tags",[8,6]))
        path,_,_=sm.shortest(self.ctx,first,second,4)
        self.assertIsNone(path)
        end=("snapshot",self.ctx.fetch("snapshot",[1]))
        path,_,_=sm.shortest(self.ctx,first,end,2,target_json=("tasks",0))
        self.assertEqual(len(path),2)
        self.assertIn("group=tasks",path[-1][4])

    def test_history_roundtrip_and_anomalies(self):
        rows,more=sm.history(self.ctx,"finance_transactions",self.ctx.fetch("finance_transactions",[4]),0)
        self.assertFalse(more)
        self.assertEqual(json.loads(rows[0]["before"]),{"amount":1})
        self.assertEqual(json.loads(rows[0]["after"]),{"amount":2})
        reports=sm.anomalies(self.ctx,"finance_transactions")
        self.assertEqual(next(r for r in reports if "personId" in r["title"])["count"],1)

    def test_path_bidirectional_and_html(self):
        source=("contact_fields",self.ctx.fetch("contact_fields",[1]))
        end=("finance_transactions",self.ctx.fetch("finance_transactions",[4]))
        path,cut,_=sm.shortest(self.ctx,source,end,2)
        self.assertFalse(cut)
        self.assertEqual(len(path),2)
        self.assertEqual(path[0][0],"contact_fields")
        self.assertEqual(path[-1][3],"finance_transactions")
        self.assertIsNone(sm.shortest(self.ctx,source,end,1)[0])
        for page,p in (("record",dict(table="contacts",key="[1]")),("graph",dict(table="contacts",key="[1]")),
                       ("graph",{}),("schema",dict(table="composite")),("schema",{}),("path",{}),("anomalies",dict(table="contacts")),
                       ("resolve",dict(kind="people/person",id="old")),("record",dict(table="snapshot",key="[1]",group="tags",item="0"))):
            self.ctx.page,self.ctx.p=page,p
            html=sm.handle(self.ctx,page,p)
            self.assertNotIn("<person>",html)
            self.assertIn("<h1>",html)


if __name__=="__main__":
    unittest.main()
