"""Local, read-only temporal and analytical views for PH Explorer."""
from __future__ import annotations

import calendar
import contextlib
import fcntl
import hashlib
import json
import math
import os
import re
import sqlite3
import tempfile
from datetime import date, datetime, time, timedelta
from decimal import Decimal, InvalidOperation
from functools import lru_cache
from pathlib import Path
from zoneinfo import ZoneInfo

ZONE = ZoneInfo("Europe/Copenhagen")
DAY = timedelta(days=1)
PAGE = 50
INDEX = "insights-time-v2.sqlite"

# Explicit PH dates. Durations, elapsed intervals, IDs and aggregate timestamp
# statistics are intentionally not treated as independent events.
DATES = set("""
timestamp timestamp_ms timestamp_utc ts_ms occurredAt occurred_at operated_at
initial_timestamp end_timestamp start_ms end_ms expected_end_ms
started_at finished_at added_at edited_at created_at updated_at deleted_at archived_at
createdAt updatedAt archivedAt disposedAt openedAt created_at_ms updated_at_ms deleted_at_ms
created_at_utc_ms corrected_at_utc_ms started_at_utc_ms ended_at_utc_ms completed_at_utc_ms
last_fired_at first_check_in_at_place last_enter_at last_exit_at last_scan_at
assigned_at scheduled_for_ms sent_at_ms exported_at fetched_at saved_at_ms
applied_at undone_at_ms reverted_at verified_at first_seen_at last_seen_at
last_used_at start_epoch_day end_epoch_day prescription_epoch_day order_epoch_day
occurrenceDate startDate endDate reminderAt completedAt
""".split())
EXCLUDE_DATES = {"hub_git_history_field_stats", "hub_snapshot_field_revisions"}
LABELS = ("title", "name", "nickname", "entity_label", "original_word", "summary", "event_type",
          "action_type", "action", "operation", "detail_key", "field_type", "kind", "source")
MONTHS = ("", "Gennaio", "Febbraio", "Marzo", "Aprile", "Maggio", "Giugno",
          "Luglio", "Agosto", "Settembre", "Ottobre", "Novembre", "Dicembre")
METRICS = {"events": "Eventi e date registrate", "words": "Parole registrate", "hours": "Ore Timer",
           "visits": "Visite (check-in)", "spend": "Uscite Soldi"}


def ident(name):
    return '"' + name.replace('"', '""') + '"'


def offset(p, param="offset"):
    try:
        return max(0, min(int(p.get(param, 0)), 2147483647))
    except (ValueError, TypeError):
        return 0


def selected(p, name, choices, default=None):
    value = p.get(name, default)
    return value if value in choices else default


def display(value, limit=240):
    if value is None:
        return "NULL"
    if isinstance(value, bytes):
        return f"BLOB · {len(value):,} byte"
    s = str(value)
    return s if len(s) <= limit else s[:limit] + "…"


def number(value):
    try:
        n = float(value)
        return n if math.isfinite(n) else None
    except (ValueError, TypeError, OverflowError):
        return None


def instant(raw, field):
    """Return the local date/time. PH epoch fields are milliseconds or named epoch days."""
    if raw is None:
        return None
    try:
        if isinstance(raw, (int, float)) or isinstance(raw, str) and re.fullmatch(r"-?\d+", raw):
            if field.endswith("epoch_day"):
                return datetime.combine(date(1970, 1, 1) + timedelta(days=int(raw)), time(), ZONE)
            if not raw or int(raw) == 0:  # unset Android millisecond sentinel
                return None
            return datetime.fromtimestamp(int(raw) / 1000, ZONE)
        if not isinstance(raw, str):
            return None
        value = datetime.fromisoformat(raw.replace("Z", "+00:00"))
        return value.astimezone(ZONE) if value.tzinfo else value.replace(tzinfo=ZONE)
    except (ValueError, OSError, TypeError, OverflowError):
        return None


def table_module(metadata, table):
    module = metadata.get(table, {}).get("module")
    if module and module != "internal":
        return module
    families = (
        ("wordpulse", ("word_", "wordpulse_", "correction_", "pvt_", "audit_events", "integrity_stats")),
        ("timer", ("quick_event_", "session", "snapshot")),
        ("places", ("place", "check_in", "route_distance", "global_stats", "history_")),
        ("people", ("people_", "contact", "saved_search", "tags")),
        ("substances", ("stock_", "interaction_", "prescription", "notification_state", "macro_items")),
        ("soldi", ("finance_",)), ("hub", ("hub_",)), ("sistema", ("sync_", "backup_", "ui_pref")),
    )
    return next((name for name, prefixes in families if table.startswith(prefixes)), module or "altro")


def _timer_snapshot(ctx, cache):
    """Index Timer-only event sources; mirrors already represented by Room share IDs."""
    if "json" not in ctx.schema.get("snapshot", ()):
        return
    fields = {
        "lifePeriods": ("startMs", "endMs"),
        "tasks": ("lastStartedAtMs",),
        "timeFenceRules": ("deletedAtMs", "lastFiredAtMs", "randomAlertScheduledAtMs"),
        "chronologySessions": ("startMs", "endMs", "expectedEndMs", "deletedAtMs"),
        "runningSessions": ("startMs", "endMs", "expectedEndMs", "deletedAtMs"),
        "closedSessions": ("startTs", "endTs"),
        "quickEventEntries": ("timestampMs", "deletedAtMs"),
    }
    mirrored = {}
    for table in ("sessions", "quick_event_entries"):
        if "id" in ctx.schema.get(table, ()):
            mirrored[table] = {str(r[0]) for r in ctx.db.execute(f"SELECT id FROM {ident(table)}")}
    key_sql = ", ".join(ident(k) for k in ctx.pk["snapshot"])
    pending = []
    skipped = 0
    for row in ctx.db.execute(f"SELECT {key_sql},json FROM snapshot"):
        try:
            data = json.loads(row[-1])
        except (ValueError, TypeError, RecursionError):
            skipped += 1
            continue
        if not isinstance(data, dict):
            skipped += 1
            continue
        key = json.dumps(list(row[:-1]),ensure_ascii=False)
        seen = set()
        for collection, cols in fields.items():
            items = data.get(collection, [])
            if not isinstance(items,list):
                continue
            for obj in items:
                if not isinstance(obj,dict):
                    continue
                object_id = str(obj.get("id",obj.get("sessionId","")))
                mirror = {"chronologySessions":"sessions","runningSessions":"sessions","closedSessions":"sessions",
                          "quickEventEntries":"quick_event_entries"}.get(collection)
                if mirror and object_id in mirrored.get(mirror,()):
                    continue
                label = next((obj[n] for n in ("title","name","message","sessionTitle") if obj.get(n)), collection)
                for field in cols:
                    raw = obj.get(field)
                    for value in (raw if isinstance(raw,list) else [raw]):
                        when = instant(value,field)
                        if when is None:
                            skipped += value is not None
                            continue
                        stamp = round(when.timestamp()*1000)
                        token = (object_id, {"startTs":"startMs","endTs":"endMs"}.get(field,field), stamp)
                        if mirror=="sessions" and token in seen:
                            continue
                        if mirror=="sessions":
                            seen.add(token)
                        pending.append((stamp,when.date().isoformat(),when.hour,"timer","snapshot",
                                        f"json.{collection}[].{field}",key,display(label,100)))
                if collection=="lifePeriods":
                    ends=[instant(obj.get(f),f) for f in ("startMs","endMs")]
                    if all(ends) and ends[0]<ends[1]:
                        cache.execute("INSERT INTO spans VALUES(?,?,?,?,?,?)",("timer","snapshot",key,display(label,100),
                                      round(ends[0].timestamp()*1000),round(ends[1].timestamp()*1000)))
    cache.executemany("INSERT INTO events VALUES(?,?,?,?,?,?,?,?)",pending)
    cache.execute("INSERT INTO coverage VALUES(?,?,?)",("snapshot.json",", ".join(fields),skipped))


def _intervals(ctx,cache):
    exported = snapshot_time(ctx)
    cutoff = round(exported.timestamp()*1000) if exported else None
    for table,a,b,soft_delete,module in [
        ("sessions","start_ms","end_ms","deleted_at_ms","timer"),
        ("wordpulse_sessions","started_at_utc_ms","ended_at_utc_ms",None,"wordpulse"),
        ("since_when_counters","initial_timestamp","end_timestamp",None,"since_when"),
    ]:
        cols = ctx.schema.get(table,())
        if a not in cols or b not in cols:
            continue
        label = "substr(title,1,100)" if "title" in cols else "NULL"
        fields = ", ".join([*(ident(k) for k in ctx.pk[table]),label,ident(a),ident(b)])
        where = f" WHERE {ident(soft_delete)} IS NULL" if soft_delete in cols else ""
        for row in ctx.db.execute(f"SELECT {fields} FROM {ident(table)}{where}"):
            key = json.dumps(list(row[:-3]),ensure_ascii=False)
            start,end = instant(row[-2],a), instant(row[-1],b)
            stop = round(end.timestamp()*1000) if end else cutoff
            if start and stop and start.timestamp()*1000<stop:
                cache.execute("INSERT INTO spans VALUES(?,?,?,?,?,?)",(module,table,key,row[-3] or table,
                              round(start.timestamp()*1000),stop))


def _index_time(ctx, cache):
    cache.executescript("""
        CREATE TABLE events(t INTEGER, day TEXT, hour INTEGER, module TEXT, tbl TEXT, field TEXT,
                            key TEXT, label TEXT);
        CREATE TABLE spans(module TEXT,tbl TEXT,key TEXT,label TEXT,start_ms INTEGER,end_ms INTEGER);
        CREATE TABLE coverage(tbl TEXT PRIMARY KEY, fields TEXT, skipped INTEGER);
    """)
    metadata = {r["table"]: r for r in ctx.catalog.get("room_tables", [])}
    for table, cols in ctx.schema.items():
        if table in EXCLUDE_DATES:
            continue
        fields = [c for c in cols if c in DATES]
        if "timestamp_ms" in fields and "timestamp_utc" in fields:
            fields.remove("timestamp_utc")
        if not fields:
            continue
        module = table_module(metadata, table)
        keys = ctx.pk[table]
        label = next((c for c in LABELS if c in cols), None)
        labelsql = f"substr({ident(label)},1,100)" if label else "NULL"
        columns = ", ".join([*(ident(k) for k in keys), labelsql, *(ident(c) for c in fields)])
        pending = []
        skipped = 0
        for row in ctx.db.execute(f"SELECT {columns} FROM {ident(table)}"):
            key_values = list(row[:len(keys)])
            if any(isinstance(k, bytes) for k in key_values):
                skipped += 1
                continue
            key = json.dumps(key_values, ensure_ascii=False, separators=(",", ":"))
            for col, raw in zip(fields, row[len(keys)+1:]):
                when = instant(raw, col)
                if when is None:
                    skipped += raw is not None
                    continue
                pending.append((round(when.timestamp()*1000), when.date().isoformat(), when.hour,
                                module, table, col, key, display(row[len(keys)] or table, 100)))
            if len(pending) >= 2000:
                cache.executemany("INSERT INTO events VALUES(?,?,?,?,?,?,?,?)", pending)
                pending.clear()
        cache.executemany("INSERT INTO events VALUES(?,?,?,?,?,?,?,?)", pending)
        cache.execute("INSERT INTO coverage VALUES(?,?,?)", (table, ", ".join(fields), skipped))
    _timer_snapshot(ctx,cache)
    _intervals(ctx,cache)
    cache.executescript("""
        CREATE INDEX events_time ON events(t DESC,tbl,field,key);
        CREATE INDEX events_day ON events(day,module,hour);
        CREATE INDEX events_module ON events(module,t DESC);
    """)


def warm_timeline(ctx):
    """Build once per immutable snapshot, atomically publishing a private sidecar."""
    path = Path(ctx.cache_dir) / INDEX
    if path.exists():
        return path
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with open(path.with_suffix(".lock"), "a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if not path.exists():
            fd, tmp = tempfile.mkstemp(prefix=".insights-", dir=path.parent)
            os.close(fd)
            try:
                with contextlib.closing(sqlite3.connect(tmp)) as db, db:
                    _index_time(ctx, db)
                os.replace(tmp, path)
            finally:
                Path(tmp).unlink(missing_ok=True)
    return path


@contextlib.contextmanager
def temporal_db(ctx):
    path = warm_timeline(ctx)
    with contextlib.closing(sqlite3.connect(path.as_uri()+"?mode=ro&immutable=1", uri=True)) as db:
        db.row_factory = sqlite3.Row
        yield db


def date_input(value):
    try:
        return date.fromisoformat(value)
    except (TypeError, ValueError):
        return None


def page_links(ctx, page, p, more, size=PAGE, param="offset"):
    start = offset(p, param)
    def link(value):
        return ctx.url(page, **{**p, param: value})
    return (link(max(0, start-size)) if start else None, link(start+size) if more else None)


def temporal(ctx, page, p):
    with temporal_db(ctx) as db:
        modules = [r[0] for r in db.execute("SELECT DISTINCT module FROM events ORDER BY module")]
        latest = db.execute("SELECT max(day) FROM events WHERE day<=?", (datetime.now(ZONE).date().isoformat(),)).fetchone()[0]
        day = date_input(p.get("date")) or date_input(latest) or datetime.now(ZONE).date()
        module = selected(p, "module", modules, "")
        where, args = [], []
        if page == "day":
            where.append("day=?")
            args.append(day.isoformat())
        else:
            for field, op in [("start", ">="), ("end", "<=")]:
                bound = date_input(p.get(field))
                if bound:
                    where.append(f"day{op}?")
                    args.append(bound.isoformat())
        if module:
            where.append("module=?")
            args.append(module)
        clause = " WHERE " + " AND ".join(where) if where else ""
        order = "t, tbl,field,key" if page == "day" else "t DESC,tbl,field,key"
        if page == "day" and p.get("group") == "module":
            order = "module," + order
        rows = db.execute("SELECT * FROM events"+clause+" ORDER BY "+order+" LIMIT ? OFFSET ?",
                          [*args, PAGE+1, offset(p)]).fetchall()
        events = [dict(r, clock=instant(r["t"], "timestamp").strftime("%H:%M:%S %Z"),
                       url=ctx.row_url(r["tbl"], json.loads(r["key"]))) for r in rows[:PAGE]]
        coverage = [tuple(r) for r in db.execute("SELECT * FROM coverage ORDER BY tbl")]
        parallel = {}
        for r in db.execute("SELECT module,hour,count(*) FROM events WHERE day=? GROUP BY module,hour", (day.isoformat(),)):
            parallel.setdefault(r[0], [0]*24)[r[1]] = r[2]
        spans = []
        span_links = (None,None)
        if page=="day" and day<date.max:
            lo = round(datetime.combine(day,time(),ZONE).timestamp()*1000)
            hi = round(datetime.combine(day+DAY,time(),ZONE).timestamp()*1000)
            predicate = "start_ms<? AND end_ms>?" + (" AND module=?" if module else "")
            parameters = [hi,lo] + ([module] if module else [])
            span_rows = db.execute("SELECT * FROM spans WHERE "+predicate+" ORDER BY start_ms,tbl,key LIMIT ? OFFSET ?",
                                   [*parameters,PAGE+1,offset(p,"span_offset")]).fetchall()
            for r in span_rows[:PAGE]:
                spans.append(dict(label=r["label"],url=ctx.row_url(r["tbl"],json.loads(r["key"])),module=r["module"],
                                  hours=(min(hi,r["end_ms"])-max(lo,r["start_ms"]))/3600000))
            span_links = page_links(ctx,page,p,len(span_rows)>PAGE,PAGE,"span_offset")
        return ctx.render("insight_time.html", events=events, day=day.isoformat(),
                          modules=modules, module=module, parallel=parallel, coverage=coverage, spans=spans, span_links=span_links,
                          links=page_links(ctx, page, p, len(rows)>PAGE))


def metric_series(ctx, db, metric, year, currency):
    """Per-local-day measures. Intervals are clipped at DST-aware local midnights."""
    first, after = date(year, 1, 1), date(year+1, 1, 1)
    start = int(datetime.combine(first,time(),ZONE).timestamp()*1000)
    stop = int(datetime.combine(after,time(),ZONE).timestamp()*1000)
    if metric == "events":
        return dict(db.execute("SELECT day,count(*) FROM events WHERE day>=? AND day<? GROUP BY day",
                               (first.isoformat(),after.isoformat()))), ""
    spec = {"words": ("word_entries", ["created_at_utc_ms"]), "visits": ("place_events", ["timestamp","event_type"]),
            "hours": ("sessions", ["start_ms","end_ms"]), "spend": ("finance_transactions", ["occurredAt","amount","currency"])}
    table, cols = spec[metric]
    if not set(cols)<=set(ctx.schema.get(table, ())):
        return {}, "La tabella o le colonne richieste sono assenti in questo snapshot."
    totals = {}
    if metric == "hours":
        alive = " AND deleted_at_ms IS NULL" if "deleted_at_ms" in ctx.schema[table] else ""
        for a,b in ctx.db.execute("SELECT start_ms,end_ms FROM sessions WHERE start_ms<? AND end_ms>?"+alive,(stop,start)):
            if not isinstance(a,(int,float)) or not isinstance(b,(int,float)):
                continue
            cursor, end = max(a,start), min(b,stop)
            while cursor < end:
                local = datetime.fromtimestamp(cursor/1000,ZONE).date()
                midnight = int(datetime.combine(local+DAY,time(),ZONE).timestamp()*1000)
                until = min(midnight,end)
                totals[local.isoformat()] = totals.get(local.isoformat(),0)+(until-cursor)/3600000
                cursor = until
        return totals, "Somma delle sessioni concluse e attive nel registro. Le sessioni simultanee contano separatamente."
    where, args = [f"{ident(cols[0])}>=?", f"{ident(cols[0])}<?"], [start,stop]
    if metric == "visits":
        where.append("event_type='CHECK_IN'")
    if metric == "spend":
        where.append("currency=?")
        args.append(currency)
    fields = ", ".join(map(ident,cols))
    for row in ctx.db.execute(f"SELECT {fields} FROM {ident(table)} WHERE "+" AND ".join(where), args):
        when = instant(row[0],cols[0])
        if not when:
            continue
        value = 1
        if metric=="spend":
            try:
                signed = Decimal(str(row[1]))
                if not signed.is_finite() or signed>=0:
                    continue
                value = -signed
            except InvalidOperation:
                continue
        day = when.date().isoformat()
        totals[day] = totals.get(day,0)+value
    return totals, ""


def heatmap(ctx, p):
    with temporal_db(ctx) as db:
        latest = db.execute("SELECT max(day) FROM events WHERE day<=?",(datetime.now(ZONE).date().isoformat(),)).fetchone()[0]
        default = (date_input(latest) or datetime.now(ZONE).date()).year
        try:
            year = max(2,min(int(p.get("year",default)),9998))
        except ValueError:
            year = default
        metric = selected(p,"metric",METRICS,"events")
        currencies = []
        if "currency" in ctx.schema.get("finance_transactions",()):
            currencies = [r[0] for r in ctx.db.execute("SELECT DISTINCT currency FROM finance_transactions WHERE currency IS NOT NULL ORDER BY currency")]
        currency = selected(p,"currency",currencies,currencies[0] if currencies else "")
        series, note = metric_series(ctx,db,metric,year,currency)
        peak = max(series.values(),default=0)
        months = []
        for month in range(1,13):
            cells = []
            for week in calendar.Calendar().monthdayscalendar(year,month):
                for n in week:
                    if not n:
                        cells.append(None)
                        continue
                    day = date(year,month,n).isoformat()
                    value = series.get(day,0)
                    intensity = math.ceil(4*float(value/peak)) if peak and value else 0
                    cells.append((day,n,intensity,format(value,'.2f') if metric in ('spend','hours') else value))
            months.append((MONTHS[month], cells))
        return ctx.render("insight_heat.html", year=year, metric=metric, metrics=METRICS, currencies=currencies,
                          currency=currency, months=months, note=note, peak=peak, total=sum(series.values()))


REGISTRY = {"canonical_id","entity_kind","local_table","local_key","lifecycle"}


def has_registry(ctx):
    return REGISTRY <= set(ctx.schema.get("hub_entities", ()))


@lru_cache(maxsize=1)
def legacy_identities():
    source = Path(__file__).resolve().parents[1]/"core/database/src/main/assets/canonical-identities.json"
    return {r["table"]:r for r in json.loads(source.read_text())["tables"]
            if r["classification"]=="canonical" and not r["added"]}


def comparable_tables(ctx):
    if not has_registry(ctx):
        return {t for t, r in legacy_identities().items() if r["column"] in ctx.schema.get(t, ())}
    tables = {r[0] for r in ctx.db.execute("SELECT DISTINCT local_table FROM hub_entities")}
    tables.update(r["table"] for r in ctx.catalog.get("room_tables",[]) if r.get("classification")=="canonical")
    return {t for t in tables if t in ctx.schema and len(ctx.pk[t])==1} | {"hub_entities"}


def legacy_query(ctx,table,identity):
    # PH's identity contract explicitly preserves these earlier domain IDs byte
    # for byte. Exclude blanks, non-text and all members of a duplicate group.
    spec = legacy_identities()[table]
    col, src = ident(spec["column"]), ident(table)
    vals = ", ".join("r."+ident(c) for c in ctx.schema[table])
    sql = (f"SELECT ?, r.{col}, {vals} FROM {src} r JOIN "
           f"(SELECT {col} COLLATE BINARY AS stable FROM {src} WHERE typeof({col})='text' "
           f"AND trim({col})<>'' GROUP BY {col} COLLATE BINARY HAVING count(*)=1) u "
           f"ON r.{col} COLLATE BINARY=u.stable")
    args = [spec["kind"]]
    if identity is not None:
        if identity[0]!=spec["kind"]:
            return
        sql += f" WHERE r.{col} COLLATE BINARY=?"
        args.append(identity[1])
    for row in ctx.db.execute(sql+" ORDER BY 1,2 COLLATE BINARY",args):
        yield (row[0],row[1]),dict(zip(ctx.schema[table],row[2:]))


def identity_rows(ctx, table, identity=None):
    """Yield ordered qualified canonical IDs and records from the same snapshot."""
    if not has_registry(ctx):
        yield from legacy_query(ctx,table,identity)
        return
    fields = ", ".join("r."+ident(c) for c in ctx.schema[table])
    if table=="hub_entities":
        sql = f"SELECT r.entity_kind,r.canonical_id,{fields} FROM hub_entities r WHERE r.canonical_id<>''"
        args = []
        source = "r"
    else:
        pk = "r."+ident(ctx.pk[table][0])
        sql = (f"SELECT e.entity_kind,e.canonical_id,{fields} FROM hub_entities e JOIN {ident(table)} r"
               f" ON {pk}=e.local_key AND CAST({pk} AS TEXT)=e.local_key"
               " WHERE e.local_table=? AND e.canonical_id<>'' AND e.lifecycle='ACTIVE'")
        args = [table]
        source = "e"
    if identity is not None:
        sql += f" AND {source}.entity_kind=? AND {source}.canonical_id=?"
        args += list(identity)
    for row in ctx.db.execute(sql+" ORDER BY 1 COLLATE BINARY,2 COLLATE BINARY",args):
        yield (row[0],row[1]), dict(zip(ctx.schema[table],row[2:]))


def row_identity(ctx,table,key):
    if len(key)!=1:
        return None
    if not has_registry(ctx):
        if table in comparable_tables(ctx):
            spec=legacy_identities()[table]
            target=ctx.fetch(table,key)
            if target:
                pair=(spec["kind"],target[spec["column"]])
                if next(identity_rows(ctx,table,pair),None):
                    return pair
        return None
    if table=="hub_entities":
        row = ctx.db.execute("SELECT entity_kind,canonical_id FROM hub_entities WHERE canonical_id=?",key).fetchone()
    else:
        row = ctx.db.execute("SELECT entity_kind,canonical_id FROM hub_entities WHERE local_table=? AND local_key=? AND lifecycle='ACTIVE'",
                             (table,str(key[0]))).fetchone()
    return tuple(row) if row else None


MISSING = object()


def cell_diff(before, after):
    result = []
    for c in dict.fromkeys([*before,*after]):
        a, b = before.get(c,MISSING), after.get(c,MISSING)
        if type(a) != type(b) or a!=b:
            def explain(v):
                if v is MISSING:
                    return "Colonna assente"
                if isinstance(v,bytes):
                    return f"{len(v)} byte · SHA-256 {hashlib.sha256(v).hexdigest()[:16]}"
                return display(v)
            result.append((c,explain(a),explain(b)))
    return result


def table_diff(before, after, table, sample_start=0, sample_size=0):
    """Merge sorted canonical streams, retaining a bounded page of changed records."""
    left,right = iter(identity_rows(before,table)), iter(identity_rows(after,table))
    a,b = next(left,None),next(right,None)
    counts = dict(added=0, removed=0, modified=0, unchanged=0)
    samples, changed = [],0
    while a or b:
        if a is None or (b and b[0]<a[0]):
            state, old, new, identity = "added", None,b[1],b[0]
            b = next(right,None)
        elif b is None or a[0]<b[0]:
            state, old, new, identity = "removed", a[1],None,a[0]
            a = next(left,None)
        else:
            identity,old,new = a[0],a[1],b[1]
            state = "modified" if old.keys()!=new.keys() or any(type(v)!=type(new[c]) or v!=new[c] for c,v in old.items()) else "unchanged"
            a,b = next(left,None),next(right,None)
        counts[state] += 1
        if state!="unchanged":
            if sample_start<=changed<sample_start+sample_size:
                samples.append(dict(identity=identity,state=state,
                                    before=before.row_url(table,before.key(table,old)) if old is not None else None,
                                    after=after.row_url(table,after.key(table,new)) if new is not None else None,
                                    fields=cell_diff(old,new) if state=="modified" else []))
            changed += 1
    n_before = before.db.execute(f"SELECT count(*) FROM {ident(table)}").fetchone()[0]
    n_after = after.db.execute(f"SELECT count(*) FROM {ident(table)}").fetchone()[0]
    counts["excluded_before"] = n_before-counts["unchanged"]-counts["modified"]-counts["removed"]
    counts["excluded_after"] = n_after-counts["unchanged"]-counts["modified"]-counts["added"]
    return counts,samples,changed


def snapshot_time(ctx):
    if "exported_at" in ctx.schema.get("backup_metadata", ()):
        stamp = ctx.db.execute("SELECT max(exported_at) FROM backup_metadata").fetchone()[0]
        return instant(stamp,"exported_at")
    return None


def compare(ctx,p):
    hashes = [s for s in ctx.snapshots() if s!=ctx.snap]
    other = selected(p,"other",hashes,hashes[0] if hashes else "")
    selected_table = p.get("table","")
    summaries, samples, excluded, tables = [], [], [], []
    links = (None,None)
    baseline_date = None
    if other:
        with ctx.other(other) as previous:
            baseline_date = snapshot_time(previous)
            candidates = comparable_tables(previous) & comparable_tables(ctx)
            tables = sorted(candidates)
            excluded = sorted((set(previous.schema)|set(ctx.schema))-candidates)
            selected_table = selected(p,"table",tables,"")
            for table in ([selected_table] if selected_table else tables):
                counts, rows, changed = table_diff(previous,ctx,table,offset(p), PAGE if selected_table else 0)
                summaries.append((table,counts))
                if selected_table:
                    samples = rows
                    links = page_links(ctx,"compare",p,offset(p)+len(rows)<changed)
    return ctx.render("insight_compare.html", hashes=hashes, other=other, tables=tables,
                      selected_table=selected_table, baseline_date=baseline_date, target_date=snapshot_time(ctx),
                      summaries=summaries, samples=samples, excluded=excluded, links=links)


def _payload(value,columns,kind):
    if value is None:
        return "—"
    if len(value)>4096:
        return display(value,240)+" (vedi riga sorgente)"
    if kind in ("typed","quoted") and columns:
        try:
            atoms = value.split(":")
            names = columns.split(",")
            if len(atoms)==len(names):
                parts = []
                for field, atom in zip(names,atoms):
                    if kind=="quoted":
                        val = bytes.fromhex(atom).decode()
                    else:
                        tag, text = atom[0],atom[1:]
                        if tag not in "nirtb":
                            raise ValueError
                        val = {"n":"NULL","b":f"BLOB · {len(text)//2} byte"}.get(tag,text)
                        if tag=="t":
                            val = bytes.fromhex(text).decode()
                    parts.append(f"{field} = {display(val)}")
                return display("\n".join(parts),1200)
        except (IndexError,ValueError,UnicodeError):
            pass
    return display(value,1200)


def history_events(ctx,table,key,identity,p):
    parts, args = [], []
    def add(name, stamp, op, src, old, new, columns, encoding, where, params):
        needed = {stamp,op,src,old,new} | ({columns} if columns else set())
        if not needed <= set(ctx.schema.get(name,())):
            return
        pk = ctx.pk[name]
        if len(pk)!=1:
            return
        parts.append(f"SELECT {ident(stamp)} t,? journal,{ident(pk[0])} k,{ident(op)} op,{ident(src)} source,"
                     f"substr({ident(old)},1,4097) old,substr({ident(new)},1,4097) new,"
                     f"{ident(columns) if columns else 'NULL'} cols,? encoding FROM {ident(name)} WHERE {where}")
        args.extend([name,encoding,*params])
    git_key = ":".join(ctx.db.execute("SELECT hex(quote(?))",(k,)).fetchone()[0] for k in key)
    for journal, old, new, cols, codec in (
        ("hub_git_history_index","display_before","display_after","changed_columns","summary"),
        ("hub_git_events","before_payload","after_payload","columns","quoted")):
        if {"table_name","row_key"} <= set(ctx.schema.get(journal,())):
            add(journal,"occurred_at","operation","source",old,new,cols,codec,
                "table_name=? AND row_key=?",(table,git_key))
    if {"table_name","before_key","after_key","payload_version"} <= set(ctx.schema.get("hub_local_changes",())):
        def encode(k):
            if isinstance(k,str):
                return "t"+k.encode().hex().upper()
            if isinstance(k,int):
                return "i"+str(k)
            if isinstance(k,float):
                return "r"+ctx.db.execute("SELECT printf('%!.26g',?)",(k,)).fetchone()[0]
            return "n"
        local_key = ":".join(map(encode,key))
        add("hub_local_changes","occurred_at","operation","source","before_payload","after_payload","columns","typed",
            "table_name=? AND (before_key=? OR after_key=?) AND payload_version=2",(table,local_key,local_key))
    if identity and {"entity_kind","canonical_id"} <= set(ctx.schema.get("mutation_events",())):
        add("mutation_events","occurred_at","event_type","actor_source","before_json","after_json",None,"json",
            "entity_kind=? AND canonical_id=?",identity)
    if len(key)==1 and {"source_table","source_row_key"} <= set(ctx.schema.get("hub_activity_log",())):
        source_key = key[0]
        if table=="finance_transactions" and "uuid" in ctx.schema[table]:
            row = ctx.fetch(table,key)
            source_key = row["uuid"] if row else None
        add("hub_activity_log","occurred_at","action","origin","before_payload","after_payload","payload_columns","quoted",
            "source_table=? AND source_row_key=?",(table,str(source_key)))
    if table=="contacts" and len(key)==1 and "contact_id" in ctx.schema.get("contact_events",()):
        add("contact_events","occurred_at","event_type","field_type","old_value","new_value",None,"text","contact_id=?",key)
    events=[]
    if parts:
        query = " UNION ALL ".join(parts)+" ORDER BY t DESC,journal,k LIMIT ? OFFSET ?"
        for r in ctx.db.execute(query,[*args,PAGE+1,offset(p)]):
            when=instant(r["t"],"occurred_at")
            events.append(dict(time=when,source=r["source"],journal=r["journal"],op=r["op"],
                               before=_payload(r["old"],r["cols"],r["encoding"]),
                               after=_payload(r["new"],r["cols"],r["encoding"]),
                               url=ctx.row_url(r["journal"],[r["k"]])))
    return events


def history(ctx,p):
    table=p.get("table","")
    try:
        key=json.loads(p.get("key","null"))
    except (ValueError,RecursionError):
        key=None
    if (table not in ctx.schema or not isinstance(key,list) or len(key)!=len(ctx.pk[table])
            or any(not isinstance(k,(str,int,float,type(None))) for k in key)):
        return ctx.render("insight_history.html",valid=False)
    identity=row_identity(ctx,table,key)
    events=history_events(ctx,table,key,identity,p)
    observations=[]
    if identity:
        for sha in ctx.snapshots():
            with ctx.other(sha) as snap:
                when=snapshot_time(snap)
                known=table in comparable_tables(snap)
                row=next(identity_rows(snap,table,identity),None) if known else None
                observations.append(dict(sha=sha,when=when,row=row[1] if row else None,known=known,
                                         url=snap.row_url(table,snap.key(table,row[1])) if row else None))
        observations.sort(key=lambda item:(item["when"] is None,item["when"] or datetime.max.replace(tzinfo=ZONE),item["sha"]))
        previous=None
        for obs in observations:
            obs["diff"]=[]
            if (previous and previous["row"] is not None and obs["row"] is not None
                    and previous["when"] and obs["when"] and previous["when"]<obs["when"]):
                obs["diff"]=cell_diff(previous["row"],obs["row"])
            previous=obs
    return ctx.render("insight_history.html",valid=True,table=table,record=ctx.row_url(table,key),
                      identity=identity,events=events[:PAGE],observations=observations,
                      links=page_links(ctx,"history",p,len(events)>PAGE))


def bounded(expr):
    return (f"CASE typeof({expr}) WHEN 'blob' THEN printf('[BLOB · %d byte]',length({expr})) "
            f"WHEN 'text' THEN CASE WHEN length({expr})>240 THEN substr({expr},1,240)||'…' ELSE {expr} END ELSE {expr} END")


def query_options(ctx,table):
    from .semantics import direct_relations
    options = []
    for rel in direct_relations(ctx):
        if rel.source==table:
            options.append((rel.target,rel.columns,rel.target_columns,rel.kind))
        if rel.target==table and rel.source!=table:
            options.append((rel.source,rel.target_columns,rel.columns,rel.kind))
    return sorted(set((t,tuple(a),tuple(b),kind) for t,a,b,kind in options))


def build_query(ctx,p,options):
    table = p["table"]
    bases = {f"a.{c}":f"a.{ident(c)}" for c in ctx.schema[table]}
    candidates = dict(bases)
    items = {str(i):rel for i,rel in enumerate(options,1)}
    relation = items.get(p.get("join"))
    sql_from = f"FROM {ident(table)} AS a"
    keys = [f"a.{ident(k)}" for k in ctx.pk[table]]
    rightkeys = []
    if relation:
        target,left,right,_ = relation
        condition = " AND ".join(f"a.{ident(a)} = b.{ident(b)}" for a,b in zip(left,right))
        sql_from += f" LEFT JOIN {ident(target)} AS b ON {condition}"
        candidates.update({f"b.{c}":f"b.{ident(c)}" for c in ctx.schema[target]})
        rightkeys = [f"b.{ident(k)}" for k in ctx.pk[target]]
    first = next(iter(bases))
    default_b = next((k for k in bases if k.split(".",1)[1] in LABELS and k!=first),None)
    default_c = next((k for k in candidates if k.startswith("b.") and k.split(".",1)[1] in LABELS),None)
    fields=[]
    for n,d in ((1,first),(2,default_b),(3,default_c),(4,None)):
        field = selected(p,f"field{n}",[*candidates,""],d)
        if field and field not in fields:
            fields.append(field)
    if not fields:
        fields.append(first)
    filter_field = selected(p,"filter",candidates,None)
    operators = {"contains":"Contiene","eq":"Uguale","ne":"Diverso","gt":"Maggiore di",
                 "lt":"Minore di","null":"È NULL","filled":"Ha un valore"}
    op = selected(p,"op",operators,"contains")
    value=p.get("value","")
    clause,args="",[]
    if filter_field:
        expr=candidates[filter_field]
        if op in ("null","filled"):
            clause = f" WHERE {expr} IS " + ("NOT NULL" if op=="filled" else "NULL")
        elif op=="contains":
            clause = f" WHERE instr(lower(CAST({expr} AS TEXT)),lower(?))>0"
            args.append(value)
        else:
            symbol={"eq":"=","ne":"!=","gt":">","lt":"<"}[op]
            clause = f" WHERE {expr} {symbol} ?"
            args.append(value)
    sort = selected(p,"sort",candidates,fields[0])
    direction = selected(p,"direction",("ASC","DESC"),"ASC")
    ordered = ", ".join([f"{candidates[sort]} {direction}", *keys, *rightkeys])
    visible = [bounded(candidates[c])+" AS "+ident(c) for c in fields]
    projection = ", ".join([*keys,*rightkeys,*visible])
    sql=f"SELECT {projection}\n{sql_from}{clause}\nORDER BY {ordered}\nLIMIT ? OFFSET ?"
    args += [PAGE+1,offset(p)]
    records=[]
    for row in ctx.db.execute(sql,args):
        left_key = list(row[:len(keys)])
        right_key = list(row[len(keys):len(keys)+len(rightkeys)])
        records.append(dict(values=[display(v) for v in row[len(keys)+len(rightkeys):]],
                            url=ctx.row_url(table,left_key) if not any(isinstance(v,bytes) for v in left_key) else None,
                            joined=ctx.row_url(relation[0],right_key) if right_key and all(v is not None and not isinstance(v,bytes) for v in right_key) else None))
    return dict(candidates=candidates,fields=fields,operators=operators,records=records[:PAGE],
                links=page_links(ctx,"query",p,len(records)>PAGE),sql=sql,args=args,
                sort=sort,direction=direction,op=op,filter_field=filter_field)


def query(ctx,p):
    tables=sorted(ctx.schema)
    table=selected(p,"table",tables,"place_events" if "place_events" in tables else next(iter(tables),""))
    options=query_options(ctx,table) if table else []
    data=build_query(ctx,{**p,"table":table},options) if table else {}
    joins=[(str(i),f"{t} · {', '.join(a)} → {', '.join(b)} ({kind})") for i,(t,a,b,kind) in enumerate(options,1)]
    return ctx.render("insight_query.html",tables=tables,table=table,joins=joins,**data)


AGGREGATES={"count":"Conteggio righe","sum":"Somma","avg":"Media","min":"Minimo","max":"Massimo"}


def pivot(ctx,p):
    tables=sorted(ctx.schema)
    table=selected(p,"table",tables,"place_events" if "place_events" in tables else next(iter(tables),""))
    types=getattr(ctx,"types",{}).get(table,{})
    cols=[c for c in ctx.schema.get(table,[]) if types.get(c,"").upper()!="BLOB"]
    field=selected(p,"row",cols,"event_type" if "event_type" in cols else next(iter(cols),""))
    col=selected(p,"col",cols,None)
    measure=selected(p,"value_col",cols,field)
    op=selected(p,"agg",AGGREGATES,"count")
    if not field:
        return ctx.render("insight_pivot.html",table=table,tables=tables,cols=[])
    # A nonnumeric string must not silently contribute zero to a sum/mean.
    ctx.db.create_function("ph_numeric",1,number,deterministic=True)
    src=ident(table)
    row_expr=ident(field)
    col_expr=ident(col) if col else "NULL"
    agg = "count(*)" if op=="count" else f"{op}(ph_numeric({ident(measure)}))"
    def axis(expr,limit,start):
        return [r[0] for r in ctx.db.execute(f"SELECT DISTINCT {expr} FROM {src} ORDER BY 1 LIMIT ? OFFSET ?",(limit+1,start))]
    rvals=axis(row_expr,20,offset(p))
    cvals=axis(col_expr,10,offset(p,"col_offset")) if col else [None]
    def predicate(expr,values):
        if not values:
            return "0",[]
        return "("+" OR ".join(f"{expr} IS ?" for _ in values)+")",values
    wr,args=predicate(row_expr,rvals[:20])
    wc,cc=predicate(col_expr,cvals[:10])
    sql=f"SELECT {row_expr}, {col_expr}, {agg} FROM {src} WHERE {wr} AND {wc} GROUP BY 1,2 ORDER BY 1,2"
    matrix={(a,b):n for a,b,n in ctx.db.execute(sql,[*args,*cc])}
    def formatted(n):
        if n is None:
            return "—"
        return format(n,".9g") if isinstance(n,float) else str(n)
    rows=[(display(a),[formatted(matrix.get((a,b))) for b in cvals[:10]]) for a in rvals[:20]]
    bars=[]
    peak=max((abs(n) for n in matrix.values() if n is not None and math.isfinite(n)),default=0)
    for a in rvals[:20]:
        for b in cvals[:10]:
            n=matrix.get((a,b))
            if n is None or not math.isfinite(n):
                continue
            length=abs(n)/peak*99 if peak else 0
            bars.append((display(a,80)+(f" · {display(b,80)}" if col else ""),formatted(n),100-length if n<0 else 100,length))
    return ctx.render("insight_pivot.html",table=table,tables=tables,cols=cols,field=field,col=col,measure=measure,
                      op=op,aggregates=AGGREGATES,headers=[display(b) if col else AGGREGATES[op] for b in cvals[:10]],
                      rows=rows,bars=bars,sql=sql,links=page_links(ctx,"pivot",p,len(rvals)>20,20),
                      col_links=page_links(ctx,"pivot",p,len(cvals)>10,10,"col_offset"))


def handle(ctx,page,p):
    if page in ("timeline","day"):
        return temporal(ctx,page,p)
    return {"heatmap":heatmap,"history":history,"compare":compare,"query":query,"pivot":pivot}[page](ctx,p)
