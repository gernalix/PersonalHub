"""Optional private candidate index. Results are always checked against the original cell."""
import fcntl
import json
import os
import sqlite3
import tempfile
import unicodedata
from contextlib import closing
from pathlib import Path
from .context import Context
from .storage import connect, db_path, quote


def normalize(text):
    if text.isascii():
        return text.lower()
    return "".join(c for c in unicodedata.normalize("NFKD",text.casefold()) if not unicodedata.combining(c))


def usable_index(path):
    try:
        with closing(connect(path)) as db:
            db.execute("select id,t,k from records limit 0")
            db.execute("select rowid from terms where terms match ? limit 1", ("abc",)).fetchone()
            return db.execute("pragma quick_check(1)").fetchone()[0] == "ok"
    except sqlite3.Error:
        return False


def build(state,sha):
    with closing(connect(db_path(state,sha))) as source:
        ctx = Context(state,sha,source)
        dest = ctx.cache_dir/"search-v1.sqlite"
        with (ctx.cache_dir/"search.lock").open("a") as lock:
            fcntl.flock(lock,fcntl.LOCK_EX)
            if dest.is_file() and usable_index(dest):
                return
            fd,name = tempfile.mkstemp(dir=ctx.cache_dir,prefix=".index-")
            os.close(fd)
            try:
                with closing(sqlite3.connect(name)) as idx:
                    idx.execute("pragma synchronous=off")
                    idx.execute("pragma journal_mode=off")
                    idx.execute("create table records(id integer primary key,t text,k text)")
                    idx.execute("create virtual table terms using fts5(body,content='', tokenize='trigram',detail=none,columnsize=0)")
                    counter = 0
                    for t,cols in ctx.schema.items():
                        sql_cols = [quote(k) for k in ctx.pk[t]]
                        sql_cols.extend(f"case when typeof({quote(c)})!='blob' then {quote(c)} end" for c in cols)
                        read = source.execute(f"select {', '.join(sql_cols)} from {quote(t)}")
                        nkeys = len(ctx.pk[t])
                        while batch := read.fetchmany(160):
                            records,docs = [],[]
                            for row in batch:
                                counter += 1
                                records.append((counter,t,json.dumps(row[:nkeys],ensure_ascii=False)))
                                docs.append((counter,"\n".join(normalize(str(v)).replace("\x00"," ") for v in row[nkeys:] if v is not None)))
                            idx.executemany("insert into records values (?,?,?)",records)
                            idx.executemany("insert into terms(rowid,body) values (?,?)",docs)
                    idx.execute("insert into terms(terms) values ('optimize')")
                    idx.commit()
                os.replace(name,dest)
            finally:
                Path(name).unlink(missing_ok=True)


def term_query(term):
    if len(term)<3 or "\0" in term:
        return None
    # Single trigrams work with detail=none. Intersecting a bounded subset yields a
    # superset of candidates for the exact substring; the row matcher verifies it.
    grams = list(dict.fromkeys(term[i:i+3] for i in range(len(term)-2)))
    return "("+" AND ".join('"'+g.replace('"','""')+'"' for g in grams[::max(1,len(grams)//8)][:12])+")"


def candidates(ctx,expr,tables,last):
    idxpath = ctx.cache_dir/"search-v1.sqlite"
    with closing(connect(idxpath)) as idx:
        selected = ",".join("?" for _ in tables)
        rows = idx.execute(f"select id,t,k from terms join records on id=terms.rowid where terms match ? "
                           f"and terms.rowid>? and t in ({selected}) order by terms.rowid",
                           (expr,last,*tables))
        for ident,t,encoded in rows:
            key = json.loads(encoded)
            row = ctx.fetch(t,key)
            if row is not None:
                yield ident,t,key,list(zip(ctx.schema[t],(row[c] for c in ctx.schema[t])))
