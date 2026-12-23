import json
from contextlib import closing, contextmanager
from functools import lru_cache
from pathlib import Path
from urllib.parse import urlencode

from jinja2 import Environment, FileSystemLoader, select_autoescape
from .storage import CATALOG, SHA, connect, db_path, quote

HERE = Path(__file__).resolve().parent
TEMPLATES = Environment(loader=FileSystemLoader(HERE / "templates"), autoescape=select_autoescape())
MODULES = {t["table"]: t.get("module", "Sistema") for t in CATALOG["room_tables"]}
NAMES = {"home":"Panoramica","search":"Ricerca","table":"Tabelle","record":"Scheda","schema":"Schema",
         "places":"Luoghi","gallery":"Immagini","timeline":"Cronologia","day":"Giornata","heatmap":"Calendario",
         "graph":"Grafo","path":"Percorsi","query":"Query","pivot":"Grafici","anomalies":"Anomalie",
         "random":"Esplora a caso","compare":"Confronto","history":"Storia del record","space":"Spazio",
         "technical":"Oggetti SQLite","resolve":"Collegamento","saved":"Ricerche salvate"}


@lru_cache(maxsize=12)
def structure(path):
    schema, pk, types = {}, {}, {}
    with closing(connect(path)) as db:
        for item in db.execute("select name from pragma_table_list where schema='main' and type='table' order by name"):
            t = item[0]
            if t.startswith("sqlite_"):
                continue
            info = db.execute("select name,type,pk from pragma_table_info(?)",(t,)).fetchall()
            schema[t] = [r["name"] for r in info]
            types[t] = {r["name"]:r["type"] for r in info}
            primary = [r["name"] for r in sorted(info,key=lambda r:r["pk"]) if r["pk"]]
            pk[t] = primary or [next(x for x in ("rowid","_rowid_","oid") if x not in schema[t])]
    return schema, pk, types


class Context:
    def __init__(self,state,sha,db,page="",params=None):
        self.state, self.snap, self.db, self.page, self.p = state, sha, db, page, params or {}
        path = db_path(state,sha)
        self.schema,self.pk,self.types = structure(path)
        self.catalog, self.modules = CATALOG,MODULES
        self.meta = json.loads((state/(sha+".json")).read_text())
        self.cache_dir = state / (sha+".cache")
        self.cache_dir.mkdir(mode=0o700,exist_ok=True)

    def snapshots(self):
        return sorted((p.stem for p in self.state.glob("*.db") if SHA.fullmatch(p.stem)),
                      key=lambda s:(self.state/(s+".db")).stat().st_mtime, reverse=True)

    @contextmanager
    def other(self, sha):
        with closing(connect(db_path(self.state,sha))) as db:
            yield Context(self.state,sha,db,self.page,self.p)

    def url(self,page,**params):
        return f"/s/{self.snap}/{page}" + ("?" + urlencode(params) if params else "")

    def row_url(self,table,key):
        return self.url("record",table=table,key=json.dumps(key,ensure_ascii=False))

    def key(self,table,row):
        return [row[k] for k in self.pk[table]]

    def projection(self,table):
        keys = [quote(k)+" as "+quote(k) for k in self.pk[table] if k not in self.schema[table]]
        return ", ".join(keys+["*"])

    def fetch(self,table,key):
        if table not in self.schema or not isinstance(key,(list,tuple)) or len(key)!=len(self.pk[table]):
            return None
        where = " and ".join(quote(k)+" is ?" for k in self.pk[table])
        return self.db.execute(f"select {self.projection(table)} from {quote(table)} where {where}",key).fetchone()

    def render(self,template,**kw):
        return TEMPLATES.get_template(template).render(ctx=self,p=self.p,page=self.page,names=NAMES,**kw)
