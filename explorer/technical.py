"""Technical SQLite objects kept outside domain search to avoid FTS shadow duplicates."""
import sqlite3
from .browse import PAGE, integer, pretty
from .storage import quote


def inspect(ctx,p):
    items = ctx.db.execute("select name,type from pragma_table_list where schema='main' order by type,name").fetchall()
    options = {r["name"]:r["type"] for r in items if r["name"] not in ctx.schema}
    selected = p.get("object","")
    fields,rows,sql,warning = [],[],"",""
    n = integer(p.get("n"))
    if selected in options:
        ddl = ctx.db.execute("select sql from sqlite_schema where name=?",(selected,)).fetchone()
        sql = ddl[0] if ddl else ""
        try:
            cursor = ctx.db.execute(f"select * from {quote(selected)} limit ? offset ?",(PAGE+1,n*PAGE))
            fields = [c[0] for c in cursor.description]
            rows = cursor.fetchall()
        except sqlite3.DatabaseError:
            warning = "Oggetto non interrogabile in questo snapshot. La definizione può dipendere da tabelle o funzioni assenti."
    elif selected:
        raise ValueError("Oggetto sconosciuto")
    return ctx.render("technical.html",options=options,selected=selected,fields=fields,rows=rows[:PAGE],
                      more=len(rows)>PAGE,n=n,sql=sql,warning=warning,pretty=pretty)
