"""Read-only interpretation of the PersonalHub relation catalog and SQLite schema."""
from collections import defaultdict
from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from itertools import islice
import json
import math
import re
import time
from urllib.parse import urlencode

PAGE = 35
TITLES = ("nickname", "name", "title", "label", "entity_label", "display_name",
          "summary", "canonical_name", "word", "address", "field_type", "action", "namespace")
REG = "hub_entities"


def qi(name):
    return '"' + name.replace('"', '""') + '"'


def has(ctx, table, *columns):
    return table in ctx.schema and all(c in ctx.schema[table] for c in columns)


def memo(ctx, key, fn):
    if not hasattr(ctx, "_semantic_cache"):
        ctx._semantic_cache = {}
    if key not in ctx._semantic_cache:
        ctx._semantic_cache[key] = fn()
    return ctx._semantic_cache[key]


def parse(value, default=None):
    try:
        return json.loads(value)
    except (ValueError, TypeError, UnicodeError, RecursionError):
        return default


def get(row, col, default=None):
    return row[col] if row is not None and col in row.keys() else default


def num(value, default=0, maximum=1000000):
    try:
        return max(0, min(int(value), maximum))
    except (ValueError, TypeError):
        return default


def rows(ctx, table, where, args, columns=None, suffix=""):
    """Only callers construct SQL fragments; identifiers come from introspection."""
    if not ctx.pk.get(table):
        return ()
    cols = list(dict.fromkeys([*ctx.pk[table], *(columns or ())]))
    return ctx.db.execute(f"SELECT {', '.join(map(qi, cols))} FROM {qi(table)} "
                          f"WHERE {where} {suffix}", args)


def labels(ctx, table):
    return [c for c in TITLES if c in ctx.schema[table]]


def keytext(key):
    return json.dumps(key, ensure_ascii=False, separators=(",", ":"), default=str)


def record_title(ctx, table, row):
    for col in TITLES:
        value = get(row, col)
        if isinstance(value, str) and value.strip():
            return value.strip()[:110]
    if table == "contacts" and has(ctx, "contact_fields", "field_type", "contact_id", "value"):
        order = ' ORDER BY position' if has(ctx, 'contact_fields', 'position') else ''
        hit = ctx.db.execute("SELECT value FROM contact_fields WHERE contact_id=? "
                             "AND field_type='name' AND value<>''" + order + " LIMIT 1",
                             (get(row, "id"),)).fetchone()
        if hit:
            return str(hit[0])[:110]
    return f"{table} · " + " / ".join(str(v)[:80] for v in ctx.key(table, row))


@dataclass(frozen=True)
class Relation:
    source: str
    columns: tuple
    target: str
    target_columns: tuple
    kind: str
    description: str


def direct_relations(ctx):
    def build():
        result = []
        names = {t.casefold(): t for t in ctx.schema}
        def add(src, cols, dst, dest, kind, description):
            if not has(ctx, src, *cols) or not has(ctx, dst, *dest) or len(cols) != len(dest):
                return
            if not any((r.source, r.columns, r.target, r.target_columns) ==
                       (src, tuple(cols), dst, tuple(dest)) for r in result):
                result.append(Relation(src, tuple(cols), dst, tuple(dest), kind, description))
        for src in ctx.schema:
            groups = defaultdict(list)
            for fk in ctx.db.execute(f'PRAGMA foreign_key_list({qi(src)})'):
                groups[fk[0]].append(fk)
            for group in groups.values():
                group.sort(key=lambda r: r[1])
                dst = names.get(group[0][2].casefold())
                if dst is None:
                    continue
                normalize = lambda t, c: next((n for n in ctx.schema[t] if c and n.casefold()==c.casefold()), c)
                cols = [normalize(src, g[3]) for g in group]
                dest = [normalize(dst, g[4]) for g in group] if group[0][4] else ctx.pk[dst]
                add(src, cols, dst, dest, "SQL", "Vincolo dichiarato nello snapshot")
        for r in ctx.catalog.get("logical_foreign_keys", []):
            add(r["source"], r["columns"], r["target"], r["target_columns"], "catalogo", r["description"])
        return tuple(result)
    return memo(ctx, "direct", build)


def identity(ctx, table, row):
    if not has(ctx, REG, "canonical_id", "entity_kind", "lifecycle", "local_table", "local_key"):
        return None
    if table == REG:
        rec = row if "entity_kind" in row.keys() else ctx.fetch(table, ctx.key(table, row))
    elif len(ctx.pk[table]) == 1:
        rec = ctx.db.execute("SELECT canonical_id,entity_kind,lifecycle FROM hub_entities "
                             "WHERE local_table=? AND local_key=?", (table, str(ctx.key(table,row)[0]))).fetchone()
    else:
        return None
    return dict(kind=rec["entity_kind"], id=rec["canonical_id"], state=rec["lifecycle"]) if rec else None


def address(ctx, table, row, column, kind, evidence, **extra):
    key = list(ctx.key(table, row))
    return dict(table=table, key=key, label=record_title(ctx, table, row),
                column=column, kind=kind, evidence=evidence, url=ctx.row_url(table, key), **extra)


def direct_edges(ctx, table, row, incoming):
    for r in direct_relations(ctx):
        src, a, dst, b = r.source, r.columns, r.target, r.target_columns
        if incoming:
            src, a, dst, b = dst, b, src, a
        if table != src:
            continue
        args = [get(row, col) for col in a]
        if any(v is None for v in args):
            continue
        where = " AND ".join(qi(col) + "=?" for col in b)
        targets = rows(ctx, dst, where, args, labels(ctx,dst), "ORDER BY " + ",".join(map(qi,ctx.pk[dst])))
        evidence = f"{r.source}.{', '.join(r.columns)} → {r.target}.{', '.join(r.target_columns)}"
        for target in targets:
            yield address(ctx, dst, target, ", ".join(a), r.kind, evidence)


def fk_links(ctx, table, row):
    result = defaultdict(list)
    for edge in direct_edges(ctx, table, row, False):
        for col in edge["column"].split(", "):
            result[col].append(edge)
    return dict(result)


def encode_journal_key(ctx, key):
    sql = "SELECT " + " || ':' || ".join("hex(quote(?))" for _ in key)
    return ctx.db.execute(sql, key).fetchone()[0]


def decode_literal(part):
    raw = bytes.fromhex(part).decode("utf8")
    if raw == "NULL":
        return None
    if re.fullmatch("'(?:[^']|'')*'", raw, flags=re.S):
        return raw[1:-1].replace("''", "'")
    if re.fullmatch("X'[0-9A-Fa-f]*'", raw):
        return bytes.fromhex(raw[2:-1])
    if re.fullmatch(r"-?\d+", raw):
        n = int(raw)
        if -(2**63) <= n < 2**63:
            return n
    if re.fullmatch(r"[-+\d.eE]+", raw):
        value = float(raw)
        if math.isfinite(value):
            return value
    raise ValueError("Codifica SQLite non riconosciuta")


def journal_decode(value):
    if not isinstance(value, str):
        return None
    try:
        return [decode_literal(part) for part in value.split(":")]
    except (ValueError, OverflowError):
        return None


def definitions(ctx, name):
    return [r for r in ctx.catalog.get(name, []) if has(ctx, r["source"], *r["columns"])]


def equals(ctx, table, columns, values, label, kind, evidence):
    if any(v is None for v in values) or not has(ctx, table, *columns):
        return
    where = " AND ".join(qi(c) + "=?" for c in columns)
    for match in rows(ctx, table, where, values, labels(ctx, table)):
        yield address(ctx, table, match, label, kind, evidence)


def registry_present(ctx):
    return has(ctx, REG, "entity_kind", "canonical_id", "local_table", "local_key", "lifecycle")


# Source table + row key encodings are owned by SyncJournal and HubActivityCapture.
JOURNALS = ("hub_sync_known", "hub_sync_pending", "hub_git_events", "hub_git_pending",
            "hub_git_history_index", "hub_git_history_field_stats")


def journal_tables(ctx):
    return [t for t in JOURNALS if has(ctx, t, "table_name", "row_key") and
            (t in ctx.catalog.get("runtime_tables", {}) or
             any(r["source"] == t for r in definitions(ctx, "typed_references")))]


# Discriminator values come from the producing domain code (PlaceRepository,
# SessionOwnerCapsuleViewModel, PlaceAlertEngine and SostanzeEngine).
# The catalog enables the contract; unknown/future values never imply a target.
DISPATCH = (
    ("alert_rules","entity_id",("domain","target_kind"),("PLACE","ENTITY"),"places","uuid"),
    ("place_links","owner_id",("owner_app","owner_type"),("Luoghi","visit_geofence_candidate"),"place_events","session_uuid"),
    ("notification_state","entity_id",("kind",),("missed_dose",),"substances","id"),
    ("notification_state","entity_id",("kind",),("interaction_end",),"substances","id"),
    ("notification_state","entity_id",("kind",),("refill",),"substances","id"),
    ("history_actions","entity_id",("action_type",),("EVENT_UPDATE",),"place_events","event_uuid"),
    ("history_actions","entity_id",("action_type",),("EVENT_DELETE",),"place_events","event_uuid"),
    ("history_actions","entity_id",("action_type",),("SESSION_DELETE",),"place_events","session_uuid"),
    ("history_audit_log","entity_id",("entity_type",),("EVENT",),"place_events","event_uuid"),
    ("history_audit_log","entity_id",("entity_type",),("SESSION",),"place_events","session_uuid"),
    ("audit_events","entity_id",("entity_type",),("SESSION",),"sessions","id"),
    ("audit_events","entity_id",("entity_type",),("QUICK_EVENT_ENTRY",),"quick_event_entries","id"),
    ("audit_events","entity_id",("entity_type",),("QUICK_EVENT_TEMPLATE",),"quick_event_templates","id"),
    ("audit_events","entity_id",("entity_type",),("QUICK_EVENT_MACRO",),"quick_event_macros","id"),
)


def dispatched_edges(ctx, table, row, incoming, typed):
    for source,col,discs,values,target,dst in DISPATCH:
        if (source,col) not in typed or not has(ctx,source,*discs) or not has(ctx,target,dst):
            continue
        evidence = f"{source}.{col} ({', '.join(values)}) → {target}.{dst}"
        if incoming and table==target:
            yield from equals(ctx,source,[*discs,col],[*values,get(row,dst)],col,"tipo + ID",evidence)
        elif not incoming and table==source and tuple(row[c] for c in discs)==values:
            yield from equals(ctx,target,[dst],[row[col]],col,"tipo + ID",evidence)
    audit = ("audit_events","entity_id") in typed and has(ctx,"audit_events","entity_type")
    if not audit or (table not in ("snapshot","audit_events")):
        return
    for kind,group in (("TAG","tags"),("CHAIN","chains")):
        if not incoming and table=="audit_events" and row["entity_type"]==kind:
            for parent,doc in timer_documents(ctx):
                for pos in timer_fields(ctx,parent,doc,group,"id").get(str(row["entity_id"]),[]):
                    yield json_target(ctx,parent,group,pos,"entity_id",f"audit_events.{kind} → {group}[].id")
        elif incoming and table=="snapshot":
            doc=parse(get(row,"json"),{})
            if not isinstance(doc,dict):
                continue
            index=timer_fields(ctx,row,doc,group,"id")
            for event in rows(ctx,"audit_events","entity_type=?",[kind],["entity_id",*labels(ctx,"audit_events")]):
                if str(event["entity_id"]) in index:
                    yield address(ctx,"audit_events",event,"entity_id","tipo + ID",f"audit_events.{kind} → {group}[].id")


def dynamic_edges(ctx, table, row, incoming):
    typed = {(r["source"], r["columns"][0]) for r in definitions(ctx, "typed_references")}
    yield from dispatched_edges(ctx,table,row,incoming,typed)
    journals = journal_tables(ctx)
    activity = ("hub_activity_log", "source_row_key") in typed and has(ctx, "hub_activity_log", "source_table")
    key = ctx.key(table, row)
    if incoming:
        for source in journals:
            yield from equals(ctx, source, ["table_name", "row_key"], [table, encode_journal_key(ctx,key)],
                              "row_key", "chiave tipizzata", f"{source}.table_name + row_key → {table}")
        if activity and len(key) == 1:
            val = get(row, "uuid") if table == "finance_transactions" else key[0]
            yield from equals(ctx, "hub_activity_log", ["source_table", "source_row_key"], [table, str(val)],
                              "source_row_key", "chiave tipizzata", "hub_activity_log.source_table + source_row_key")
        if registry_present(ctx) and len(key) == 1 and (REG, "local_key") in typed:
            yield from equals(ctx, REG, ["local_table", "local_key", "lifecycle"], [table, str(key[0]), "ACTIVE"],
                              "local_key", "registro", "hub_entities.local_table + local_key")
    else:
        if table in journals:
            target, dest = row["table_name"], journal_decode(row["row_key"])
            if target in ctx.schema and dest and len(dest)==len(ctx.pk[target]):
                yield from equals(ctx, target, ctx.pk[target], dest, "row_key", "chiave tipizzata",
                                  f"{table}.table_name + row_key → {target}")
        if table == "hub_activity_log" and activity:
            target = row["source_table"]
            if target in ctx.schema and len(ctx.pk[target]) == 1:
                col = "uuid" if target == "finance_transactions" else ctx.pk[target][0]
                yield from equals(ctx, target, [col], [row["source_row_key"]], "source_row_key",
                                  "chiave tipizzata", f"source_table + source_row_key → {target}.{col}")
        if table == REG and registry_present(ctx) and row["lifecycle"] == "ACTIVE" and (REG,"local_key") in typed:
            target = row["local_table"]
            if target in ctx.schema and len(ctx.pk[target]) == 1:
                yield from equals(ctx, target, ctx.pk[target], [row["local_key"]], "local_key", "registro",
                                  f"hub_entities.local_table + local_key → {target}")
    if not registry_present(ctx):
        return
    # Only qualified kinds with an exact registry match establish these links.
    # A historical local ID alone cannot prove identity. Require the separately
    # recorded qualified canonical reference to corroborate the local mapping.
    if ("since_when_counters","legacy_source_entity_id") in typed and has(
            ctx,"since_when_counters","source_entity_type","source_entity_id"):
        if not incoming and table=="since_when_counters":
            registry=ctx.db.execute("SELECT local_table,local_key FROM hub_entities WHERE entity_kind=? "
                                    "AND canonical_id=? AND local_key=? AND lifecycle='ACTIVE'",
                                    (row["source_entity_type"], row["source_entity_id"], row["legacy_source_entity_id"])).fetchone()
            if registry and registry[0] in ctx.schema and len(ctx.pk[registry[0]])==1:
                yield from equals(ctx,registry[0],ctx.pk[registry[0]],[registry[1]],"legacy_source_entity_id",
                                  "tipo + ID","since_when_counters.legacy_source_entity_id confermato dal registro")
        elif incoming and len(key)==1:
            owner=identity(ctx,table,row) if table!=REG else None
            if owner and owner["state"]=="ACTIVE":
                yield from equals(ctx,"since_when_counters",["source_entity_type","source_entity_id","legacy_source_entity_id"],
                                  [owner["kind"],owner["id"],str(key[0])],"legacy_source_entity_id","tipo + ID",
                                  "since_when_counters.legacy_source_entity_id confermato dal registro")
    if incoming and table == REG:
        kind, cid = row["entity_kind"], row["canonical_id"]
        if ("since_when_counters","source_entity_id") in typed:
            yield from equals(ctx, "since_when_counters", ["source_entity_type","source_entity_id"],
                              [kind,cid], "source_entity_id","tipo + ID","since_when_counters.source_entity_type + source_entity_id")
        if ("hub_activity_log","entity_id") in typed and "/" in kind:
            module, short = kind.split("/",1)
            for recorded in {kind, short}:
                yield from equals(ctx, "hub_activity_log", ["module_id","entity_kind","entity_id"],
                                  [module,recorded,cid], "entity_id", "tipo + ID", "hub_activity_log.module_id + entity_kind + entity_id")
        yield from equals(ctx, "mutation_events", ["entity_kind","canonical_id"], [kind,cid],
                          "canonical_id", "tipo + ID", "mutation_events.entity_kind + canonical_id")
    elif not incoming:
        kind = cid = None
        col = "entity_id"
        if table == "since_when_counters" and (table,"source_entity_id") in typed:
            kind, cid, col = row["source_entity_type"], row["source_entity_id"], "source_entity_id"
        elif table == "mutation_events":
            kind, cid, col = get(row, "entity_kind"), get(row, "canonical_id"), "canonical_id"
        elif table == "hub_activity_log" and (table,"entity_id") in typed:
            kind, cid, module = get(row,"entity_kind"), get(row,"entity_id"), get(row,"module_id")
            if kind and module:
                kind = kind if kind.startswith(str(module)+"/") else f"{module}/{kind}"
        if kind and cid:
            yield from equals(ctx, REG, ["entity_kind","canonical_id"], [kind,cid], col,
                              "tipo + ID", f"{table} → hub_entities.entity_kind + canonical_id")


def timer_defs(ctx):
    return [r for r in definitions(ctx, "embedded_references")
            if r.get("container")=="snapshot.json" and r.get("json_path")=="tags[].id"]


def timer_documents(ctx):
    def build():
        docs = []
        if has(ctx, "snapshot", "json"):
            for row in rows(ctx,"snapshot","1",[],["json"]):
                doc = parse(row["json"])
                if isinstance(doc,dict):
                    docs.append((row,doc))
        return docs
    return memo(ctx, "timer-docs", build)


def objects(doc, group):
    items = doc.get(group, [])
    if isinstance(items,list):
        yield from ((i,obj) for i,obj in enumerate(items) if isinstance(obj,dict))


def vals(v):
    return [w for w in (v if isinstance(v,list) else [v]) if type(w) in (str,int)]


def timer_fields(ctx, row, doc, group, field):
    cache = ("timer-index", keytext(ctx.key("snapshot",row)), group, field)
    def index():
        acc = defaultdict(list)
        for pos,obj in objects(doc,group):
            for v in vals(obj.get(field)):
                acc[str(v)].append(pos)
        return acc
    return memo(ctx, cache,index)


def json_target(ctx, row, group, pos, label, evidence):
    edge = address(ctx, "snapshot", row, label, "JSON Timer", evidence)
    edge["url"] = ctx.url("record",table="snapshot", key=keytext(edge["key"]), group=group, item=pos)
    edge.update(group=group,item=pos)
    edge["label"] = f"{group}[{pos}]"
    return edge


def tag_values(raw, col):
    return vals(parse(raw)) if col.endswith("_json") else vals(raw)


def bank_links(row):
    if get(row,"namespace") != "soldi.banking.v1":
        return []
    data = parse(get(row,"json"))
    rec = data.get("reconciliation") if isinstance(data,dict) else None
    if isinstance(rec,str):
        rec = parse(rec)
    links = rec.get("account_links") if isinstance(rec,dict) else None
    return [v for v in links.values() if type(v) in (int,str)] if isinstance(links,dict) else []


def filter_links(row):
    data = parse(get(row,"query_json"))
    if isinstance(data,dict):
        for field in ("include","exclude"):
            if isinstance(data.get(field),list):
                yield from vals(data[field])


def embedded_edges(ctx, table, row, incoming):
    embedded = definitions(ctx, "embedded_references")
    sources = {r["source"] for r in embedded}
    if incoming and table == "snapshot":
        doc = parse(row["json"], {})
        if not isinstance(doc,dict):
            return
        tag_ids = timer_fields(ctx,row,doc,"tags","id")
        for r in timer_defs(ctx):
            src, col = r["source"], r["columns"][0]
            # Match IDs inside the verified Timer namespace only.
            for child in rows(ctx,src,f"{qi(col)} IS NOT NULL",[],[col,*labels(ctx,src)]):
                for v in tag_values(child[col],col):
                    if str(v) in tag_ids:
                        yield address(ctx,src,child,col,"JSON Timer",f"{src}.{col} → snapshot.json.tags[].id ({v})")
        if registry_present(ctx):
            for item in rows(ctx,REG,"local_table=? AND lifecycle='ACTIVE'",["snapshot.timeFenceRules"],["local_key"]):
                if str(item["local_key"]) in timer_fields(ctx,row,doc,"timeFenceRules","id"):
                    yield address(ctx,REG,item,"local_key","registro JSON","hub_entities → snapshot.timeFenceRules[].id")
    elif not incoming:
        for r in timer_defs(ctx):
            if table != r["source"]:
                continue
            col = r["columns"][0]
            for v in tag_values(row[col],col):
                for parent,doc in timer_documents(ctx):
                    for pos in timer_fields(ctx,parent,doc,"tags","id").get(str(v), []):
                        yield json_target(ctx,parent,"tags",pos,col,f"{table}.{col} → snapshot.json.tags[].id")
        if table==REG and get(row,"local_table")=="snapshot.timeFenceRules" and get(row,"lifecycle")=="ACTIVE":
            for parent,doc in timer_documents(ctx):
                for pos in timer_fields(ctx,parent,doc,"timeFenceRules","id").get(str(row["local_key"]),[]):
                    yield json_target(ctx,parent,"timeFenceRules",pos,"local_key","Registro di identità Timer")
    for source,col,dest,fn in (("hub_preferences","json","finance_accounts",bank_links),
                               ("hub_saved_tag_filters","query_json","hub_tags",filter_links)):
        if source not in sources or not has(ctx,dest,"id"):
            continue
        if not incoming and table==source:
            for value in dict.fromkeys(fn(row)):
                yield from equals(ctx,dest,["id"],[value],col,"JSON",f"{source}.{col} → {dest}.id")
        if incoming and table==dest:
            where, args = ("namespace=?",["soldi.banking.v1"]) if source=="hub_preferences" else ("1",[])
            for other in rows(ctx,source,where,args,[col,*labels(ctx,source)]):
                if str(row["id"]) in map(str,fn(other)):
                    yield address(ctx,source,other,"id","JSON",f"{source}.{col} → {dest}.id")


def edges(ctx,table,row,incoming=False):
    yield from direct_edges(ctx,table,row,incoming)
    yield from dynamic_edges(ctx,table,row,incoming)
    yield from embedded_edges(ctx,table,row,incoming)


def json_record(ctx, row, p):
    """Follow catalog paths in both directions inside this exact Timer document."""
    doc = parse(row["json"], {})
    if not isinstance(doc,dict):
        return None
    root = dict(table="snapshot", key=keytext(ctx.key("snapshot",row)))
    pairs = json_specs(ctx)
    groups = {w[0] for pair in pairs for w in pair}
    groups.update(("timeFenceRules","chains"))
    group = p.get("group")
    links = [(g,ctx.url("record",**root,group=g),len(doc[g])) for g in sorted(groups) if isinstance(doc.get(g),list)]
    result = dict(groups=links,group=None, items=[], next=None, prev=None)
    if group not in groups or not isinstance(doc.get(group),list):
        return result
    result["group"] = group
    pg = num(p.get("jp"))
    if "item" not in p:
        it = islice(objects(doc,group),pg*PAGE, (pg+1)*PAGE+1)
        hits = list(it)
        for idx,item in hits[:PAGE]:
            label = next((str(item[c])[:90] for c in ("name","title","label","id","sessionId") if item.get(c) is not None), str(idx))
            result["items"].append((label,ctx.url("record",**root,group=group,item=idx)))
        if len(hits)>PAGE:
            result["next"] = ctx.url("record",**root,group=group,jp=pg+1)
        if pg:
            result["prev"] = ctx.url("record",**root,group=group,jp=pg-1)
        return result
    pos = num(p["item"],-1)
    if not 0<=pos<len(doc[group]) or not isinstance(doc[group][pos],dict):
        result["absent"]=True
        return result
    selected = doc[group][pos]
    result["payload"] = json.dumps(selected,ensure_ascii=False,indent=2)
    def neighbors():
        for incoming in (False,True):
            for edge in node_edges(ctx,"snapshot",row,incoming,group,pos):
                arrow = "←" if incoming else "→"
                yield (f"{arrow} {edge['label']} · {edge['evidence']}",edge["url"])
    nearby = list(islice(neighbors(),pg*PAGE,(pg+1)*PAGE+1))
    result["items"] = nearby[:PAGE]
    if len(nearby)>PAGE:
        result["next"]=ctx.url("record",**root,group=group,item=pos,jp=pg+1)
    if pg:
        result["prev"]=ctx.url("record",**root,group=group,item=pos,jp=pg-1)
    return result


def resolve(ctx,kind,cid):
    seen = []
    def answer(state, row=None, url=None):
        return dict(state=state, chain=seen, row=row, url=url)
    if not registry_present(ctx):
        return answer("Registro canonico assente")
    while cid not in seen:
        seen.append(cid)
        row = ctx.db.execute("SELECT * FROM hub_entities WHERE canonical_id=? AND entity_kind=?",(cid,kind)).fetchone()
        if row is None:
            return answer("Identità assente in questa esportazione")
        if row["lifecycle"]=="MERGED":
            if not has(ctx,"hub_entity_aliases","alias_canonical_id","canonical_id"):
                return answer("Alias senza registro di destinazione",row)
            alias = ctx.db.execute("SELECT canonical_id FROM hub_entity_aliases WHERE alias_canonical_id=?",(cid,)).fetchone()
            if alias is None:
                return answer("Alias senza destinazione",row)
            cid = alias[0]
            continue
        if row["lifecycle"]!="ACTIVE":
            return answer("Identità eliminata o inattiva · "+str(row["lifecycle"]),row)
        target, key = row["local_table"],row["local_key"]
        if target in ctx.schema and len(ctx.pk[target])==1:
            found = ctx.fetch(target,[key])
            if found is not None:
                return answer("Identità attiva", row, ctx.row_url(target,ctx.key(target,found)))
        if target=="snapshot.timeFenceRules":
            link = next(embedded_edges(ctx,REG,row,False),None)
            if link:
                return answer("Identità attiva nel documento Timer",row,link["url"])
        return answer("Identità registrata, record locale mancante",row)
    seen.append(cid)
    return answer("Ciclo di alias nel registro")


def utc(value, millis=True):
    try:
        if type(value) not in (int,float):
            return None
        return datetime.fromtimestamp(value/(1000 if millis else 1),timezone.utc).isoformat(sep=" ",timespec="seconds")
    except (OSError,OverflowError,ValueError):
        return None


def inspect_cell(table,row,c):
    v=row[c]
    field = re.sub(r"([a-z])([A-Z])",r"\1_\2",c).lower()
    fmt = None
    json_value = False
    if isinstance(v,bytes):
        typ = next((name for name,signature in (("PNG",b"\x89PNG\r\n\x1a\n"),("JPEG",b"\xff\xd8\xff"),("GIF",b"GIF8"),
                                                ("PDF",b"%PDF"),("SQLite",b"SQLite format 3\x00")) if v.startswith(signature)), "BLOB")
        if v.startswith(b"RIFF") and v[8:12]==b"WEBP":
            typ = "WebP"
        return dict(column=c, fmt=f"{typ} · {len(v):,} byte", raw=v[:128].hex(" "), blob=True,
                    truncated=len(v)>128, image=typ in ("PNG","JPEG","GIF","WebP"))
    if v is None:
        return dict(column=c,fmt=None,raw="NULL")
    if type(v) in (float,int):
        if "duration" in field or "elapsed" in field:
            if field.endswith(("_ms","_millis")):
                fmt = f"{v/1000:g} s"
            elif field.endswith(("_sec","_seconds","_s")):
                fmt = f"{v:g} s"
        elif field.endswith("_epoch_day") and isinstance(v,int):
            try:
                fmt = (date(1970,1,1) + timedelta(days=v)).isoformat()
            except OverflowError:
                pass
        elif field.endswith(("_at","_at_ms","_utc_ms","_timestamp","_ts_ms")) or field in ("timestamp","timestamp_ms","ts_ms","start_ms","end_ms"):
            fmt = utc(v)
    if table.startswith("finance_") and field in ("amount","opening_balance","unit_price","balance") and get(row,"currency"):
        try:
            price = Decimal(str(v))
            if price.is_finite() and abs(price.adjusted()) < 100:
                fmt = format(price,"f").replace(".",",") + " " + str(row["currency"])
        except (ValueError,InvalidOperation):
            pass
    if isinstance(v,str) and v.lstrip().startswith(("{","[")):
        decoded = parse(v)
        if isinstance(decoded,(dict,list)):
            json_value = True
            fmt = json.dumps(decoded,indent=2,ensure_ascii=False)[:8192]
    raw = str(v)
    return dict(column=c,fmt=fmt,json_value=json_value,raw=raw[:8192],truncated=len(raw)>8192)


def history(ctx,table,row,page):
    """Materialize one page across stored edit streams ordered by time."""
    clauses = []
    args = []
    fields = {}
    key = ctx.key(table,row)
    cid = identity(ctx,table,row)
    def add(t, timestamp, wh, bind, names):
        if not has(ctx,t,timestamp) or len(ctx.pk[t])!=1:
            return
        clauses.append(f"SELECT ? AS src, {qi(ctx.pk[t][0])} AS k, {qi(timestamp)} AS stamp FROM {qi(t)} WHERE {wh}")
        args.extend([t,*bind])
        fields[t]=names
    if len(key)==1 and has(ctx,"hub_activity_log","source_table","source_row_key"):
        add("hub_activity_log","occurred_at","source_table=? AND source_row_key=?",
            [table,str(get(row,"uuid") if table=="finance_transactions" else key[0])],
            ("action","origin","before_payload","after_payload"))
    if table=="contacts" and has(ctx,"contact_events","contact_id"):
        add("contact_events","occurred_at","contact_id=?",[key[0]],
            ("action_type","field_type","old_value","new_value"))
    if cid and has(ctx,"mutation_events","entity_kind","canonical_id"):
        add("mutation_events","occurred_at","entity_kind=? AND canonical_id=?",[cid["kind"],cid["id"]],
            ("event_type","actor_source","before_json","after_json"))
    for t, before, after in (("hub_git_events","before_payload","after_payload"),
                             ("hub_git_history_index","display_before","display_after")):
        if has(ctx,t,"table_name","row_key"):
            add(t,"occurred_at","table_name=? AND row_key=?",[table,encode_journal_key(ctx,key)],
                ("operation","source",before,after))
    entries = []
    if not clauses:
        return entries,False
    data = list(ctx.db.execute(" UNION ALL ".join(clauses)+" ORDER BY stamp DESC,src,k LIMIT ? OFFSET ?",[*args,PAGE+1,page*PAGE]))
    for t,k,stamp in data[:PAGE]:
        event = ctx.fetch(t,[k])
        action, origin, before, after = (get(event,c) for c in fields[t])
        if t in ("hub_activity_log","hub_git_events") and get(event,"payload_columns",get(event,"columns")):
            cols = str(get(event,"payload_columns",get(event,"columns"))).split(",")
            def unpack(v):
                decoded = journal_decode(v)
                if decoded is not None and len(decoded)==len(cols):
                    return json.dumps(dict(zip(cols,decoded)), ensure_ascii=False,indent=2, default=lambda b:f"<BLOB · {len(b)} byte>")
                return v
            before,after=unpack(before),unpack(after)
        entries.append(dict(table=t,url=ctx.row_url(t,[k]),stamp=utc(stamp) or stamp, action=action,
                            origin=origin,before=str(before)[:3000] if before is not None else None,
                            after=str(after)[:3000] if after is not None else None))
    return entries,len(data)>PAGE


def input_row(ctx,p, name="table", keyname="key"):
    table = p.get(name,"")
    key = parse(p.get(keyname))
    if table not in ctx.schema or not isinstance(key,list) or len(key)!=len(ctx.pk[table]):
        return None
    if any(type(v) not in (str,int,float,type(None)) or type(v)==int and not -(2**63)<=v<2**63 for v in key):
        return None
    row = ctx.fetch(table,key)
    return (table,row) if row is not None else None


def paged(iterable,page,size=PAGE):
    hits = list(islice(iterable,page*size,(page+1)*size+1))
    return hits[:size],len(hits)>size


def selection(ctx,p,page):
    return ctx.render("semantic_select.html",selection_page=page,tables=sorted(ctx.schema))


def record_page(ctx,p):
    here = input_row(ctx,p)
    if not here:
        return selection(ctx,p,"record")
    table,row = here
    key = keytext(ctx.key(table,row))
    def section(which,fn):
        n = num(p.get(which))
        data,more = fn(n)
        base = {k:v for k,v in p.items() if k in ("table","key","inc","out","hist")}
        return dict(data=data, prev=ctx.url("record",**{**base,which:n-1})+"#"+which if n else None,
                    next=ctx.url("record",**{**base,which:n+1})+"#"+which if more else None)
    cid = identity(ctx,table,row)
    props = [inspect_cell(table,row,c) for c in ctx.schema[table]]
    all_links = fk_links(ctx,table,row)
    for prop in props:
        prop["links"] = all_links.get(prop["column"],[])
    explained = [r for r in definitions(ctx,"typed_references")+definitions(ctx,"embedded_references") if r["source"]==table]
    raw = None
    if p.get("raw") in ctx.schema[table]:
        col = p["raw"]
        value = row[col]
        ix = num(p.get("chunk"))
        data = value if isinstance(value,(bytes,str)) else ("NULL" if value is None else str(value))
        width = 1024 if isinstance(data, bytes) else 8192
        part = data[ix*width:(ix+1)*width]
        params = dict(table=table,key=key,raw=col)
        raw = dict(column=col,part=part.hex(" ") if isinstance(part,bytes) else part,offset=ix*width,
                   prev=ctx.url("record",**params,chunk=ix-1)+"#original" if ix else None,
                   next=ctx.url("record",**params,chunk=ix+1)+"#original" if (ix+1)*width<len(data) else None)
    return ctx.render("semantic_record.html", table=table,key=key,raw=raw, title=record_title(ctx,table,row), props=props,
                      outbound=section("out",lambda n:paged(edges(ctx,table,row),n)),
                      inbound=section("inc",lambda n:paged(edges(ctx,table,row,True),n)),
                      events=section("hist",lambda n:history(ctx,table,row,n)),
                      permanent="/resolve?"+urlencode(dict(kind=cid["kind"],id=cid["id"])) if cid else None,
                      cid=cid, contracts=explained, timer=json_record(ctx,row,p) if table=="snapshot" and has(ctx,table,"json") else None)


def json_specs(ctx):
    specs = []
    for rule in ctx.catalog.get("snapshot_json_links", []):
        paths = [re.fullmatch(r"snapshot\.json\.(\w+)\[\]\.(\w+)", rule[side]) for side in ("source","target")]
        if all(paths):
            specs.append(tuple(path.groups() for path in paths))
    return specs


def node_edges(ctx,table,row,incoming,group="",pos=-1):
    """Keep virtual JSON objects distinct so separate tag IDs never form a path
    solely because they are serialized in the same Timer document."""
    if not group:
        for edge in edges(ctx,table,row,incoming):
            if table=="snapshot" and incoming and (edge["kind"] in ("JSON Timer","registro JSON") or
                                                    edge["evidence"].startswith("audit_events.")):
                continue
            yield edge
        return
    if table!="snapshot":
        return
    key=keytext(ctx.key(table,row))
    doc=memo(ctx,("doc",key),lambda:parse(row["json"],{}))
    items=doc.get(group) if isinstance(doc,dict) else None
    if not isinstance(items,list) or not 0<=pos<len(items) or not isinstance(items[pos],dict):
        return
    selected=items[pos]
    for a,b in json_specs(ctx):
        src,dst=(b,a) if incoming else (a,b)
        if group!=src[0]:
            continue
        for value in vals(selected.get(src[1])):
            for index in timer_fields(ctx,row,doc,*dst).get(str(value),[]):
                evidence=f"snapshot.json.{a[0]}[].{a[1]} → {b[0]}[].{b[1]}"
                yield json_target(ctx,row,dst[0],index,src[1],evidence)
    if not incoming or selected.get("id") is None:
        return
    identifier=selected["id"]
    if group=="tags":
        for r in timer_defs(ctx):
            src,col=r["source"],r["columns"][0]
            evidence=f"{src}.{col} → snapshot.json.tags[].id"
            if col.endswith("_json"):
                for r in rows(ctx,src,"1",[],[col,*labels(ctx,src)]):
                    if str(identifier) in map(str,tag_values(r[col],col)):
                        yield address(ctx,src,r,col,"JSON Timer",evidence)
            else:
                yield from equals(ctx,src,[col],[identifier],col,"JSON Timer",evidence)
    kind={"tags":"TAG","chains":"CHAIN"}.get(group)
    if kind and any(r["source"]=="audit_events" for r in definitions(ctx,"typed_references")):
        yield from equals(ctx,"audit_events",["entity_type","entity_id"],[kind,identifier],"entity_id","tipo + ID",
                          f"audit_events.{kind} → {group}[].id")
    if group=="timeFenceRules" and registry_present(ctx):
        yield from equals(ctx,REG,["local_table","local_key","lifecycle"],["snapshot.timeFenceRules",str(identifier),"ACTIVE"],
                          "local_key","registro JSON","hub_entities → snapshot.timeFenceRules[].id")


def graph_location(ctx,t,k,group="",pos=-1,route="record"):
    params=dict(table=t,key=keytext(k))
    if group:
        params.update(group=group,item=pos)
    return ctx.url(route,**params)


def graph_page(ctx,p):
    here = input_row(ctx,p)
    if not here:
        return selection(ctx,p,"graph")
    t,row = here
    def node(t,k,title,url,group="",pos=-1):
        return dict(id=keytext([t,k,group,pos]),table=t,label=title,url=url,graph=graph_location(ctx,t,k,group,pos,"graph"))
    group = p.get("group","") if t=="snapshot" else ""
    pos = num(p.get("item"),-1) if group else -1
    key=ctx.key(t,row)
    title = f"{group}[{pos}]" if group else record_title(ctx,t,row)
    center=node(t,key,title,graph_location(ctx,t,key,group,pos),group,pos)
    pg=num(p.get("n"))
    def all_edges():
        for incoming in (False,True):
            for e in node_edges(ctx,t,row,incoming,group,pos):
                yield (incoming,e)
    subset,more=paged(all_edges(),pg,24)
    nodes={center["id"]:center}
    lines=[]
    for incoming,e in subset:
        other=node(e["table"],e["key"],e["label"],e["url"],e.get("group",""),e.get("item",-1))
        nodes.setdefault(other["id"],other)
        a,b=(other,center) if incoming else (center,other)
        lines.append(dict(source=a["id"],target=b["id"],label=e["evidence"],kind=e["kind"]))
    graph=dict(center=center["id"],nodes=list(nodes.values()),edges=lines,
               more=ctx.url("graph",table=t,key=keytext(key),group=group,item=pos,n=pg+1) if more else None)
    return ctx.render("semantic_graph.html",graph=graph,title=center["label"],subset=subset,table=t,key=keytext(key))


def shortest(ctx,start,end,depth,budget=260,fanout=100,source_json=("",-1),target_json=("",-1)):
    start_id=(start[0],keytext(ctx.key(*start)),*source_json)
    end_id=(end[0],keytext(ctx.key(*end)),*target_json)
    if start_id==end_id:
        return [],False,1
    # Bidirectional depth-limited BFS. Frontiers are expanded in whole layers.
    parents=[{start_id:None},{end_id:None}]
    fronts=[{start_id:start[1]},{end_id:end[1]}]
    levels=[0,0]
    deadline=time.monotonic()+2.5
    cut=False
    visits=0
    def trail(side,node):
        result=[]
        while parents[side][node] is not None:
            prev,e=parents[side][node]
            result.append((prev,node,e))
            node=prev
        return result
    while fronts[0] and fronts[1] and sum(levels)<depth:
        side=0 if len(fronts[0])<=len(fronts[1]) else 1
        following={}
        for node,current in fronts[side].items():
            if visits>=budget or time.monotonic()>deadline:
                return None,True,visits
            visits+=1
            t,encoded,group,pos=node
            if current is None:
                current=ctx.fetch(t,json.loads(encoded))
            if current is None:
                continue
            for incoming in (False,True):
                for ix,e in enumerate(node_edges(ctx,t,current,incoming,group,pos)):
                    if ix==fanout or time.monotonic()>deadline:
                        cut=True
                        break
                    k=(e["table"],keytext(e["key"]),e.get("group",""),e.get("item",-1))
                    if k in parents[side]:
                        continue
                    parents[side][k]=(node,e)
                    if k in parents[1-side]:
                        half=list(reversed(trail(0,k)))
                        half.extend((b,a,r) for a,b,r in trail(1,k))
                        return [(a[2] or a[0],graph_location(ctx,a[0],json.loads(a[1]),a[2],a[3]),e["evidence"],b[2] or b[0],
                                 graph_location(ctx,b[0],json.loads(b[1]),b[2],b[3])) for a,b,e in half],cut,visits
                    following[k]=None
        levels[side]+=1
        fronts[side]=following
    return None,cut,visits


def path_page(ctx,p):
    a,b=input_row(ctx,p),input_row(ctx,p,"to_table","to_key")
    length=max(1,num(p.get("depth"),4,8))
    def virtual(record, prefix):
        if record and record[0]=="snapshot" and p.get(prefix+"group"):
            return p[prefix+"group"], num(p.get(prefix+"item"),-1)
        return "",-1
    path,cut,count=shortest(ctx,a,b,length,source_json=virtual(a,""),target_json=virtual(b,"to_")) if a and b else (None,False,0)
    return ctx.render("semantic_path.html",tables=sorted(ctx.schema),path=path,cut=cut,count=count,depth=length,
                      attempted=bool(a and b),invalid=bool(p.get("to_key")) and not (a and b))


def schema_page(ctx,p):
    name=p.get("table")
    room={r["table"]:r for r in ctx.catalog.get("room_tables",[])}
    data=None
    rels=direct_relations(ctx)
    if name in ctx.schema:
        meta=room.get(name, {})
        runtime=ctx.catalog.get("runtime_tables",{}).get(name,{})
        cols=[dict(name=r[1],type=r[2],required=r[3],pk=r[5],
                   note=ctx.catalog.get("reviewed_columns",{}).get(f"{name}.{r[1]}",{}).get("explanation",""))
              for r in ctx.db.execute(f"PRAGMA table_xinfo({qi(name)})")]
        data=dict(meta=meta,runtime=runtime,cols=cols,out=[r for r in rels if r.source==name],
                  inc=[r for r in rels if r.target==name],
                  contracts=[r for r in definitions(ctx,"typed_references")+definitions(ctx,"embedded_references") if r["source"]==name])
    return ctx.render("semantic_schema.html",tables=sorted(ctx.schema),name=name,data=data,room=room,rels=rels)


def anomalies(ctx,table):
    reports=[]
    def issue(title,sql,args,detail):
        examples=[]
        count=0
        # Count and sample independently to avoid retaining/scanning every row in Python.
        count=ctx.db.execute("SELECT count(*) FROM ("+sql+")",args).fetchone()[0]
        if count:
            for r in ctx.db.execute(sql+" LIMIT 8",args):
                key=list(r[:len(ctx.pk[table])])
                examples.append(ctx.row_url(table,key))
        reports.append(dict(title=title,count=count,detail=detail,examples=examples))
    keys=",".join("s."+qi(c) for c in ctx.pk[table])
    for r in direct_relations(ctx):
        if r.source!=table:
            continue
        guard=" AND ".join("s."+qi(c)+" IS NOT NULL" for c in r.columns)
        comparison=" AND ".join(f"d.{qi(b)}=s.{qi(a)}" for a,b in zip(r.columns,r.target_columns))
        issue("Riferimento orfano · "+", ".join(r.columns),
              f"SELECT {keys} FROM {qi(table)} s WHERE {guard} AND NOT EXISTS "
              f"(SELECT 1 FROM {qi(r.target)} d WHERE {comparison})",[], f"{r.kind} → {r.target}.{', '.join(r.target_columns)}")
    typed = {(r["source"], r["columns"][0]) for r in definitions(ctx, "typed_references")}
    for src,col,discs,values,dst,ref in DISPATCH:
        if src!=table or (src,col) not in typed or not has(ctx,src,*discs) or not has(ctx,dst,ref):
            continue
        cond = " AND ".join("s."+qi(c)+"=?" for c in discs)
        issue("Destinazione tipizzata assente · "+", ".join(values),
              f"SELECT {keys} FROM {qi(src)} s WHERE {cond} AND s.{qi(col)} IS NOT NULL "
              f"AND NOT EXISTS (SELECT 1 FROM {qi(dst)} d WHERE d.{qi(ref)}=s.{qi(col)})",
              values, f"{col} → {dst}.{ref}. Gli oggetti storici possono essere stati eliminati.")
    for start,end in (("start_ms","end_ms"),("started_at_utc_ms","ended_at_utc_ms"),("start_epoch_day","end_epoch_day")):
        if has(ctx,table,start,end):
            issue("Intervallo invertito", f"SELECT {keys} FROM {qi(table)} s WHERE "
                  f"typeof({qi(start)}) IN ('integer','real') AND typeof({qi(end)}) IN ('integer','real') "
                  f"AND {qi(end)} < {qi(start)}",[],f"{end} precede {start}.")
    for col in ctx.schema[table]:
        field=re.sub(r"([a-z])([A-Z])",r"\1_\2",col).lower()
        if field.endswith(("_utc_ms","_at_ms")) or field=="ts_ms":
            v="s."+qi(col)
            issue("Istante fuori intervallo · "+col,
                  f"SELECT {keys} FROM {qi(table)} s WHERE {v} IS NOT NULL AND "
                  f"(typeof({v}) NOT IN ('integer','real') OR {v} < -62135596800000 OR {v} > 253402300799999)",[],
                  "Campo Unix in millisecondi fuori dagli anni UTC 0001–9999 o di tipo non numerico.")
    for col in ("canonical_id","uuid","public_id"):
        if col in ctx.schema[table] and any(r["table"]==table and r.get("classification")=="canonical" for r in ctx.catalog.get("room_tables",[])):
            v=qi(col)
            issue("Identità ripetuta · "+col,f"SELECT {keys} FROM {qi(table)} s WHERE s.{v} IN "
                  f"(SELECT {v} FROM {qi(table)} WHERE {v} IS NOT NULL AND {v}<>'' GROUP BY {v} HAVING count(*)>1)",[],
                  "Righe con lo stesso identificatore nel campo di identità.")
    if table==REG and registry_present(ctx) and has(ctx,"hub_entity_aliases","alias_canonical_id","canonical_id"):
        issue("Alias MERGED senza destinazione",f"SELECT {keys} FROM hub_entities s WHERE lifecycle='MERGED' AND NOT EXISTS "
              "(SELECT 1 FROM hub_entity_aliases a JOIN hub_entities d ON a.canonical_id=d.canonical_id "
              "WHERE a.alias_canonical_id=s.canonical_id AND d.entity_kind=s.entity_kind)",[],
              "Identità assorbita senza destinazione esistente della stessa classe.")
    return reports


def handle(ctx,page,p):
    if page=="record":
        return record_page(ctx,p)
    if page=="graph":
        return graph_page(ctx,p)
    if page=="path":
        return path_page(ctx,p)
    if page=="schema":
        return schema_page(ctx,p)
    if page=="anomalies":
        table=p.get("table")
        reports=anomalies(ctx,table) if table in ctx.schema and ctx.pk.get(table) else None
        return ctx.render("semantic_anomalies.html",tables=sorted(ctx.schema),table=table,reports=reports)
    if page=="resolve":
        return ctx.render("semantic_resolve.html",result=resolve(ctx,p.get("kind",""),p.get("id","")),kind=p.get("kind",""))
    raise ValueError("Pagina semantica sconosciuta")
