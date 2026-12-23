"""Read-only row navigation and bounded, resumable cross-table search."""
import json
import random
import re
import sqlite3
import time
from urllib.parse import urlsplit
from rapidfuzz import fuzz
from .storage import quote
from .search_index import candidates, normalize
from . import predicates

PAGE = 30


def integer(value, default=0, maximum=2147483647):
    try:
        return max(0,min(maximum,int(value)))
    except (ValueError,TypeError):
        return default


def pretty(value):
    if value is None:
        return "NULL"
    if isinstance(value, bytes):
        return f"BLOB · {len(value):,} byte"
    return str(value)


def date_value(column,value):
    from .insights import DATES, instant
    stamp = instant(value,column) if column in DATES else None
    return stamp.date().isoformat() if stamp else None


def table_page(ctx,p):
    t = p.get("table","")
    if not t:
        return ctx.render("tables.html")
    if t not in ctx.schema:
        raise ValueError("Tabella sconosciuta")
    cols = ctx.schema[t]
    sort = p.get("sort",ctx.pk[t][0])
    if sort not in cols+ctx.pk[t]:
        raise ValueError("Ordinamento sconosciuto")
    order = [quote(sort) + (" desc" if p.get("dir")=="desc" else " asc")]
    order.extend(quote(k) for k in ctx.pk[t] if k!=sort)
    order = ", ".join(order)
    cond, args = "", []
    filt = p.get("column")
    if filt and filt in cols:
        cond,args = " where cast("+quote(filt)+" as text)=?",[p.get("value","")]
    page = integer(p.get("n"))
    key = json.loads(p["key"]) if "key" in p else None
    missing = False
    if key is not None:
        if not isinstance(key,list) or len(key)!=len(ctx.pk[t]):
            raise ValueError("Chiave incompleta")
        keysql = ", ".join(quote(k) for k in ctx.pk[t])
        rank_alias = "__ph_rank"
        while rank_alias in cols:
            rank_alias += "_"
        match = " and ".join(quote(k)+" is ?" for k in ctx.pk[t])
        ranked = f"select {keysql}, row_number() over(order by {order}) as {quote(rank_alias)} from {quote(t)}{cond}"
        target = ctx.db.execute(f"select {quote(rank_alias)} from ({ranked}) where {match}",args+key).fetchone()
        if target:
            page = (target[0]-1)//PAGE
        else:
            missing = True
    rows = ctx.db.execute(f"select {ctx.projection(t)} from {quote(t)}{cond} order by {order} limit ? offset ?",
                          args+[PAGE+1,page*PAGE]).fetchall()
    keep = {k:v for k,v in p.items() if k not in ("n","key","cell")}
    prev = ctx.url("table",**keep,n=page-1) if page else None
    nxt = ctx.url("table",**keep,n=page+1) if len(rows)>PAGE else None
    from .semantics import fk_links
    linkmap = [fk_links(ctx,t,row) for row in rows[:PAGE]]
    back = p.get("back","")
    if urlsplit(back).path != ctx.url("search") or urlsplit(back).netloc:
        back = None
    return ctx.render("table.html",t=t,cols=cols,rows=rows[:PAGE],keys=ctx.pk[t],focus=key,cell=p.get("cell"),
                      missing=missing,prev=prev,nxt=nxt,start=page*PAGE,pretty=pretty,links=linkmap,back=back)


def matches(needle,value,fuzzy):
    if not needle:
        return None
    if needle in value:
        return "testuale"
    if fuzzy and len(needle)>=3:
        # Compare bounded words/windows; never feed multi-megabyte JSON to a quadratic scorer.
        words = re.finditer(r"[\w'-]+",value)
        width = max(1,len(needle.split()))
        window = []
        for word in words:
            window.append(word[0][:180])
            if len(window)>width:
                window.pop(0)
            if fuzz.ratio(needle," ".join(window),score_cutoff=76):
                return "approssimata"
    return None


def scanned(ctx,tables,start,offset):
    for idx in range(start,len(tables)):
        t = tables[idx]
        keys,cols = ctx.pk[t],ctx.schema[t]
        expr = [quote(k) for k in keys]
        for column in cols:
            c = quote(column)
            expr.append(f"case when typeof({c})!='blob' then {c} end")
        order = ", ".join(map(quote,keys))
        sql = f"select {', '.join(expr)} from {quote(t)} order by {order} limit -1 offset ?"
        rows = ctx.db.execute(sql,(offset,))
        try:
            for row in rows:
                offset += 1
                yield {"part":idx,"offset":offset},t,list(row[:len(keys)]),list(zip(cols,row[len(keys):]))
        finally:
            rows.close()
        offset = 0


def matching_cells(values,p,needles,predicate):
    if p.get("after") or p.get("before"):
        days = [d[:10] for c,v in values if (d:=date_value(c,v))]
        if not any(p.get("after","")<=d<=(p.get("before") or "9999") for d in days):
            return []
    groups = {n:[] for n in needles}
    for c,v in values:
        typename = {int:"integer",float:"real",str:"text"}.get(type(v))
        if not typename or (p.get("type") and typename!=p["type"]) or (p.get("column") and c!=p["column"]):
            continue
        s = str(v)
        norm = normalize(s)
        for needle in needles:
            kind = matches(needle,norm,p.get("fuzzy")=="1")
            if kind:
                a = max(0,norm.find(needle)-28)
                groups[needle].append((c,s[a:a+150],"esatta" if norm==needle else kind))
    matched,hits = predicates.evaluate(predicate,groups)
    if not matched:
        return []
    if not hits:
        # A row satisfying a negative predicate has no positive matching cell.
        return [(None,"Riga conforme alle esclusioni","condizione negativa")]
    distinct = {}
    for hit in hits:
        distinct.setdefault(hit[0],hit)
    return list(distinct.values())


def search(ctx,p):
    q = p.get("q","").strip()
    source_table,source_col = p.get("from_table"),p.get("from_cell")
    if source_table in ctx.schema and source_col in ctx.schema[source_table]:
        source = ctx.fetch(source_table,json.loads(p.get("from_key","[]")))
        if source is None:
            raise ValueError("La cella originale non è disponibile")
        q = pretty(source[source_col])
    extra,op = p.get("extra","").strip(),p.get("op","AND")
    if op not in ("AND","OR","NOT"):
        raise ValueError("Operatore non valido")
    scope = [t for t in ctx.schema if (not p.get("table") or t==p["table"]) and
             (not p.get("column") or p["column"] in ctx.schema[t]) and
             (not p.get("module") or ctx.modules.get(t,"Sistema")==p["module"])]
    tables = sorted(scope,key=lambda t:(t not in ctx.modules,t))
    predicate = ("term",normalize(q or extra))
    if p.get("expr","").strip():
        try:
            predicate = predicates.parse(p["expr"])
        except ValueError as exc:
            return ctx.render("search.html",term=q,active=False,hits=[],more=None,
                              problem=str(exc),modules=sorted(set(ctx.modules.values())|{"Sistema"}))
    elif q and extra:
        right = ("term",normalize(extra))
        predicate = ("AND",predicate,("NOT",right)) if op=="NOT" else (op,predicate,right)
    needles = predicates.terms(predicate)
    expr = predicates.candidate_query(predicate)
    use_index = (expr and tables and not p.get("fuzzy") and "part" not in p and
                 (ctx.cache_dir/"search-v1.sqlite").is_file())
    base = {k:v for k,v in p.items() if k not in ("part","offset","after_id","fragment")}
    back = ctx.url("search",**{k:v for k,v in p.items() if k!="fragment"})
    active = bool(q or extra or p.get("expr"))

    def collect(stream):
        hits = []
        deadline = time.monotonic()+0.62
        try:
            for cursor,t,key,values in stream:
                for c,s,label in matching_cells(values,p,needles,predicate):
                    c = c or ctx.pk[t][0]
                    url = ctx.url("table",table=t,key=json.dumps(key),cell=c,back=back)+"#hit"
                    hits.append((t,c,s,label,url,ctx.row_url(t,key)))
                if len(hits)>=40 or time.monotonic()>=deadline:
                    return hits,ctx.url("search",**base,**cursor)
        finally:
            stream.close()
        return hits,None

    hits,more,restart = [],None,None
    if active and use_index:
        try:
            stream = (({"after_id":i},t,k,v) for i,t,k,v in candidates(ctx,expr,tables,integer(p.get("after_id"))))
            hits,more = collect(stream)
        except sqlite3.Error:
            use_index = False
    if active and not use_index:
        if "after_id" in p:
            # Index row IDs have no meaning in the scan's table/row order.
            restart = ctx.url("search",**base)
        else:
            hits,more = collect(scanned(ctx,tables,integer(p.get("part")),integer(p.get("offset"))))
    return ctx.render("search_results.html" if p.get("fragment")=="1" else "search.html",
                      hits=hits,more=more,restart=restart,active=active,term=q[:300],
                      modules=sorted(set(ctx.modules.values())|{"Sistema"}))


def random_page(ctx,p):
    from .insights import DATES
    from .semantics import direct_edges, direct_relations, record_title
    mode = p.get("mode","record")
    pool = [t for t in ctx.schema if t in ctx.modules and (not p.get("module") or ctx.modules[t]==p["module"])]
    if mode=="place":
        pool = [t for t in pool if t=="places"]
    elif mode=="event":
        pool = [t for t in pool if set(ctx.schema[t]) & DATES]
    elif mode=="link":
        sources = {r.source for r in direct_relations(ctx)}
        pool = [t for t in pool if t in sources]
    random.shuffle(pool)
    choices = sorted(set(ctx.modules.values()))
    for t in pool:
        count = ctx.db.execute("select count(*) from "+quote(t)).fetchone()[0]
        if not count:
            continue
        offsets = random.sample(range(count), min(count,5) if mode=="link" else 1)
        for n in offsets:
            row = ctx.db.execute(f"select {ctx.projection(t)} from {quote(t)} limit 1 offset ?",(n,)).fetchone()
            link = next(direct_edges(ctx,t,row,False),None) if mode=="link" else None
            if mode!="link" or link:
                return ctx.render("random.html",t=t,title=record_title(ctx,t,row),key=ctx.key(t,row),link=link,choices=choices)
    return ctx.render("random.html",t=None,choices=choices)
