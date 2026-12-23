"""Private, snapshot-scoped image inventory, SQLite space accounting and Places atlas."""
import base64
import binascii
import collections
import datetime as dt
import fcntl
import hashlib
import io
import json
import math
from itertools import islice
import os
import sqlite3
import tempfile
import warnings
from pathlib import Path

from PIL import Image, ImageOps, UnidentifiedImageError

FILES = "personalhub_backup_finance_files"
CHUNKS = "personalhub_backup_finance_chunks"
ASSEMBLED = "@parti-verificate"
CACHE = "atlas-v4.json"
MAX_BYTES = 64 * 1024 * 1024
MAX_PIXELS = 32_000_000
FORMATS = ("JPEG", "PNG", "GIF", "WEBP", "BMP", "TIFF", "ICO", "JPEG2000", "AVIF", "MPO", "QOI", "PCX", "PPM", "TGA", "DDS", "PSD", "ICNS")
WEB_FORMATS = {"JPEG": "image/jpeg", "PNG": "image/png", "GIF": "image/gif", "WEBP": "image/webp", "AVIF": "image/avif"}
PAGE = 36


def _q(name):
    return '"' + name.replace('"', '""') + '"'


def _has(ctx, table, *columns):
    return table in ctx.schema and set(columns) <= set(ctx.schema[table])


def _json(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def _size(n):
    if n >= 1024 * 1024:
        return f"{n / 1024**2:.2f} MiB"
    return f"{n / 1024:.2f} KiB"


def _day(value):
    if isinstance(value, str):
        try:
            return dt.date.fromisoformat(value[:10]).isoformat()
        except ValueError:
            return ""
    if isinstance(value, (float, int)):
        try:
            return dt.datetime.fromtimestamp(value / 1000 if abs(value) >= 1e11 else value, dt.timezone.utc).date().isoformat()
        except (OverflowError, ValueError, OSError):
            pass
    return ""


def _parse_data(value):
    if isinstance(value, bytes):
        return value
    if isinstance(value, str) and value[:11].lower() == "data:image/":
        header, _, body = value.partition(",")
        if header.lower().endswith(";base64"):
            try:
                return base64.b64decode(body, validate=True)
            except (binascii.Error, ValueError):
                pass
    return None


def _image(data, preview=None):
    """Only in-process raster codecs. Serve locally re-encoded previews for other formats."""
    if not data:
        return None
    try:
        with warnings.catch_warnings():
            warnings.simplefilter("error", Image.DecompressionBombWarning)
            with Image.open(io.BytesIO(data), formats=FORMATS_AVAILABLE) as src:
                fmt = src.format
                if src.width * src.height > MAX_PIXELS:
                    return {"warning": "Limite di 32 megapixel per la decodifica", "format": fmt}
                size = src.size
                if preview == "original" and fmt in WEB_FORMATS:
                    return data, WEB_FORMATS[fmt]
                if preview != "original":
                    src.draft("RGB", (512, 512))
                image = ImageOps.exif_transpose(src)
                if preview is not None:
                    if preview == "thumb":
                        image.thumbnail((360, 280))
                    buffer = io.BytesIO()
                    image.convert("RGBA").save(buffer, format="PNG")
                    return buffer.getvalue(), "image/png"
                reduced = image.convert("RGB")
                sample = reduced.convert("L").resize((9, 8), Image.Resampling.LANCZOS)
                values = sample.tobytes()
                bits = sum((values[y * 9 + x] > values[y * 9 + x + 1]) << (y * 8 + x) for y in range(8) for x in range(8))
                mean = reduced.resize((1, 1), Image.Resampling.BOX).getpixel((0, 0))
                return {"format": fmt, "width": size[0], "height": size[1], "hash": hashlib.sha256(data).hexdigest(),
                        "dhash": bits, "rgb": mean, "size": len(data)}
    except (Image.DecompressionBombWarning, Image.DecompressionBombError):
        return {"warning": "L'immagine supera il limite di decodifica"}
    except (UnidentifiedImageError, ValueError, OSError, SyntaxError, EOFError, OverflowError, IndexError):
        return None


Image.init()
FORMATS_AVAILABLE = tuple(fmt for fmt in FORMATS if fmt in Image.OPEN)


def _assemble(ctx, identifier):
    if not (_has(ctx, FILES, "id", "size", "sha256") and _has(ctx, CHUNKS, "id", "part", "bytes")):
        return None
    meta = ctx.db.execute(f"SELECT size,sha256 FROM {FILES} WHERE id=?", (identifier,)).fetchone()
    if not meta or not isinstance(meta[0], int) or not 0 < meta[0] <= MAX_BYTES:
        return None
    buf = bytearray()
    for i, (part, chunk) in enumerate(ctx.db.execute(f"SELECT part,bytes FROM {CHUNKS} WHERE id=? ORDER BY part", (identifier,))):
        if i != part or not isinstance(chunk, bytes) or len(buf) + len(chunk) > meta[0]:
            return None
        buf.extend(chunk)
    return bytes(buf) if len(buf) == meta[0] and hashlib.sha256(buf).hexdigest() == meta[1] else None


def _media(ctx, p):
    table = p.get("table", "")
    column = p.get("cell", "")
    key = json.loads(p.get("key", "null"))
    if table not in ctx.pk or not isinstance(key, list) or len(key) != len(ctx.pk[table]) or not key:
        raise ValueError("Record immagine non valido")
    if table == FILES and column == ASSEMBLED:
        data = _assemble(ctx, key[0])
    else:
        if column not in ctx.schema[table]:
            raise ValueError("Colonna immagine non presente")
        q = _q(column)
        where = " AND ".join(_q(k) + " IS ?" for k in ctx.pk[table])
        row = ctx.db.execute(f"SELECT {q} FROM {_q(table)} WHERE {where} AND length({q})<=?", (*key, MAX_BYTES)).fetchone()
        data = _parse_data(row[0]) if row else None
    image = _image(data, "thumb" if p.get("thumb") == "1" else "original")
    if not isinstance(image, tuple):
        raise ValueError("Immagine assente, non leggibile o oltre il limite di decodifica")
    return image


def _context(ctx, table, key, row, related):
    # Follow owner references only. Registry rows describe identities and are not owners.
    owners = []
    seen = {(table, _json(key))}
    queue = [(table, row, 0)]
    while queue:
        source, record, depth = queue.pop(0)
        for edge in related(ctx, source, record, incoming=False):
            target, dest = edge["table"], edge.get("key")
            if not dest or target.startswith("hub_entit") or (target, _json(dest)) in seen:
                continue
            seen.add((target, _json(dest)))
            owners.append({"table": target, "key": dest, "label": edge["label"]})
            if depth < 2 and target in (FILES, "finance_attachments", "finance_transactions", "contact_fields"):
                target_row = ctx.fetch(target, dest)
                if target_row is not None:
                    queue.append((target, target_row, depth + 1))
    return owners


def _missing_refs(ctx):
    queries = []
    if _has(ctx, "places", "photo_uri"):
        queries.append(("places", "photo_uri", "typeof(photo_uri)='text' AND trim(photo_uri)<>'' AND lower(substr(photo_uri,1,11))<>'data:image/'"))
    if _has(ctx, "finance_attachments", "kind", "mimeType", "uri"):
        queries.append(("finance_attachments", "uri", "(lower(kind) in ('image','photo') OR lower(mimeType) LIKE 'image/%')"))
    if _has(ctx, "contact_fields", "field_type", "value"):
        queries.append(("contact_fields", "value", "lower(field_type)='photo'"))
    if _has(ctx, "people_photos", "bytes"):
        queries.append(("people_photos", "bytes", "bytes IS NULL OR length(bytes)=0"))
    for table, cell, where in queries:
        keys = ctx.pk.get(table, [])
        if not keys:
            continue
        for row in ctx.db.execute(f"SELECT {','.join(map(_q, keys))} FROM {_q(table)} WHERE {where}"):
            yield table, list(row), cell


def _inventory(ctx, related=None):
    if related is None:
        from .semantics import edges as related
    images, warnings_out, blobs = [], [], {}
    modules = {t["table"]: t.get("module", "Altro") for t in ctx.catalog.get("room_tables", [])}

    def add(table, key, column, data):
        meta = _image(data)
        if not meta:
            return
        if "warning" in meta:
            warnings_out.append({"table": table, "cell": column, "key": key, "reason": meta["warning"]})
            return
        row = ctx.fetch(table, key)
        if row is None:
            return
        owners = _context(ctx, table, key, row, related)
        dates = [_day(row[c]) for c in ("created_at", "createdAt", "occurredAt", "timestamp", "added_at") if c in row.keys()]
        module = modules.get(table, "Altro")
        if module in ("internal", "Altro"):
            module = next((modules[o["table"]] for o in owners if modules.get(o["table"]) not in (None, "internal", "hub")), module)
        meta.update(table=table, key=key, cell=column, owners=owners, day=next(filter(None, dates), ""), module=module)
        images.append(meta)

    for table, columns in ctx.schema.items():
        # Virtual tables project other storage. Shadow tables, when included by the
        # adapter, remain independently accountable for the bytes physically stored.
        is_virtual = ctx.db.execute("SELECT type FROM pragma_table_list WHERE schema='main' AND name=?", (table,)).fetchone()
        if not is_virtual or is_virtual[0] not in ("table", "shadow"):
            continue
        keys = ctx.pk.get(table, [])
        if not columns:
            continue
        # SQLite allows BLOB values in TEXT/INTEGER columns. Inspect actual types.
        fields = []
        candidates = []
        for c in columns:
            q = _q(c)
            match = f"(typeof({q})='blob' OR (typeof({q})='text' AND lower(substr({q},1,11))='data:image/'))"
            candidates.append(match)
            fields.append(f"CASE WHEN {match} THEN length({q}) END")
        query = f"SELECT {','.join([*map(_q, keys), *fields])} FROM {_q(table)} WHERE " + " OR ".join(candidates)
        for row in ctx.db.execute(query):
            key = list(row[:len(keys)])
            for c, length in zip(columns, row[len(keys):]):
                if length is None:
                    continue
                q = _q(c)
                if not keys or any(isinstance(v, bytes) or v is None for v in key):
                    warnings_out.append({"table": table, "cell": c, "reason": "Chiave riga non indirizzabile"})
                    continue
                where = " AND ".join(_q(k) + " IS ?" for k in keys)
                kind, value = ctx.db.execute(
                    f"SELECT typeof({q}),CASE WHEN length({q})<=? THEN {q} END FROM {_q(table)} WHERE {where}", (MAX_BYTES, *key)
                ).fetchone()
                if kind == "blob":
                    blobs[table] = blobs.get(table, 0) + length
                if table == CHUNKS and c == "bytes":
                    continue
                if length > MAX_BYTES:
                    warnings_out.append({"table": table, "cell": c, "key": key, "reason": "Oltre 64 MiB per cella"})
                    continue
                add(table, key, c, _parse_data(value))
    if _has(ctx, FILES, "size", "sha256", "id") and _has(ctx, CHUNKS, "id", "part", "bytes"):
        for (identifier,) in ctx.db.execute(f"SELECT id FROM {FILES}"):
            data = _assemble(ctx, identifier)
            if data is None:
                warnings_out.append({"table": FILES, "key": [identifier], "cell": ASSEMBLED, "reason": "Parti, SHA-256 o dimensione non verificati"})
            else:
                add(FILES, [identifier], ASSEMBLED, data)
    covered = {(img["table"], _json(img["key"])) for img in images}
    for img in images:
        # Only the photo binding and the chunk manifest prove these external
        # references have matching bytes. A linked transaction image at the
        # same place does not supply the place's own missing photo.
        parent = {"people_photos": "contact_fields", FILES: "finance_attachments"}.get(img["table"])
        covered.update((o["table"], _json(o["key"])) for o in img["owners"] if o["table"] == parent)
    missing = [{"table": t, "key": k, "cell": c} for t, k, c in _missing_refs(ctx) if (t, _json(k)) not in covered]
    return dict(images=images, blobs=blobs, missing=missing, warnings=warnings_out)


def _cached(ctx):
    root = Path(ctx.cache_dir)
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    target = root / CACHE
    fd = os.open(root / "atlas.lock", os.O_WRONLY | os.O_CREAT, 0o600)
    with os.fdopen(fd, "w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if target.exists():
            try:
                return json.loads(target.read_bytes())
            except (ValueError, UnicodeDecodeError):
                pass
        inv = _inventory(ctx)
        with tempfile.NamedTemporaryFile("w", encoding="utf-8", delete=False, dir=root) as tmp:
            try:
                json.dump(inv, tmp, ensure_ascii=True, separators=(",", ":"))
                tmp.flush()
                os.replace(tmp.name, target)
            finally:
                Path(tmp.name).unlink(missing_ok=True)
        return inv


def _similar(images):
    # A pair differing in <=6 bits has at least one equal 8-bit band.
    representatives = {i["hash"]: i for i in images}
    buckets = collections.defaultdict(list)
    matches = collections.defaultdict(set)
    for sig, im in representatives.items():
        h = im["dhash"]
        bands = [(i, h >> (i*8) & 255) for i in range(8)]
        for other in {peer for band in bands for peer in buckets[band]}:
            peer = representatives[other]
            ratio = (im["width"] * peer["height"]) / (im["height"] * peer["width"])
            if ((h ^ peer["dhash"]).bit_count() <= 6 and 0.8 <= ratio <= 1.25
                    and max(abs(a - b) for a, b in zip(im["rgb"], peer["rgb"])) <= 36):
                matches[sig].add(other)
                matches[other].add(sig)
        for band in bands:
            buckets[band].append(sig)
    return matches


def _db_size(ctx):
    return ctx.db.execute("PRAGMA page_size").fetchone()[0] * ctx.db.execute("PRAGMA page_count").fetchone()[0]


def _record_context(ctx, p):
    if not (p.get("table") and p.get("key")):
        return None, set(), False
    try:
        selected = json.loads(p["key"])
    except ValueError:
        raise ValueError("Chiave record non valida") from None
    if not isinstance(selected, list) or p["table"] not in ctx.schema:
        raise ValueError("Chiave record non valida")
    table = p["table"]
    root = (table, _json(selected))
    row = ctx.fetch(table, selected)
    if row is None:
        return root, set(), False
    from .semantics import edges
    # Owner links of each image are already indexed. Also include images
    # addressed directly by the selected record (e.g. a purchased item).
    results = list(islice(edges(ctx, table, row), 1001))
    return root, {(r["table"], _json(r["key"])) for r in results[:1000] if r.get("key")}, len(results) > 1000


def _gallery(ctx, p):
    inv = _cached(ctx)
    images = inv["images"]
    matches = _similar(images)
    duplicates = collections.Counter(i["hash"] for i in images)
    groups = {"table": collections.defaultdict(list), "module": collections.defaultdict(list)}
    choices = {"contacts": {}, "places": {}}
    total = sum(i["size"] for i in images)
    db_size = _db_size(ctx)
    rows = []
    root, references, limited = _record_context(ctx, p)
    for img in images:
        for by in groups:
            groups[by][img[by]].append(img["size"])
        entities = {(o["table"], _json(o["key"])): o["label"] for o in img["owners"]}
        entities[(img["table"], _json(img["key"]))] = img["table"]
        for (t, k), label in entities.items():
            if t in choices:
                choices[t][k] = label
        if root and root not in entities and (img["table"], _json(img["key"])) not in references:
            continue
        if any(p.get(k) and p[k] != img[k] for k in ("module", "day")):
            continue
        if p.get("source") and p["source"] != img["table"]:
            continue
        if any(p.get(t) and (t, p[t]) not in entities for t in choices):
            continue
        sig = img["hash"]
        if p.get("match") and p["match"] != sig and sig not in matches[p["match"]]:
            continue
        if p.get("sha") and sig != p["sha"]:
            continue
        if p.get("mode") == "exact" and duplicates[sig] < 2 or p.get("mode") == "similar" and not matches[sig]:
            continue
        rows.append(img)
    rows.sort(key=lambda i: (i["day"], i["table"], _json(i["key"])), reverse=True)
    offset = max(0, int(p.get("offset") or 0))
    stats = {g: [(n, len(sizes), sum(sizes)) for n, sizes in sorted(group.items(), key=lambda x: -sum(x[1]))] for g, group in groups.items()}
    return ctx.render("atlas_gallery.html", images=rows[offset:offset + PAGE], found=len(rows), count=len(images),
                      total=total, db_size=db_size, size=_size, stats=stats, choices=choices, dup=duplicates,
                      similar=matches, missing=inv["missing"], warnings=inv["warnings"], offset=offset, page_size=PAGE,
                      context_limited=limited, json_key=_json, page_url=lambda **kw: ctx.url("gallery", **(dict(p) | kw)))


def _space(ctx, p):
    db_size = _db_size(ctx)
    page_size = ctx.db.execute("PRAGMA page_size").fetchone()[0]
    free = ctx.db.execute("PRAGMA freelist_count").fetchone()[0] * page_size
    types = dict(ctx.db.execute("SELECT name,type FROM sqlite_schema"))
    physical = []
    error = ""
    try:
        for name, size, unused in ctx.db.execute("SELECT name,pgsize,unused FROM dbstat WHERE aggregate=1 ORDER BY pgsize DESC"):
            label = {"table": "Tabelle", "index": "Indici"}.get(types.get(name), "Sistema")
            physical.append({"name": name, "group": label, "size": size, "unused": unused})
    except sqlite3.OperationalError:
        error = "L'estensione dbstat non è disponibile in questa build SQLite."
    if free:
        physical.append({"name": "Pagine libere", "group": "Sistema", "size": free})
    remainder = db_size - sum(x["size"] for x in physical)
    if remainder > 0:
        physical.append({"name": "Pagine non attribuite", "group": "Sistema", "size": remainder})
    inv = _cached(ctx)
    logical = [{"name": t, "size": n, "group": "BLOB"} for t, n in inv["blobs"].items() if n]
    return ctx.render("atlas_space.html", physical=physical, logical=sorted(logical, key=lambda x: -x["size"]),
                      db_size=db_size, size=_size, error=error)


def _timestamp(v):
    if isinstance(v, int) and 0 < v < 253402300800000:
        return v
    return None


def _visit(events):
    ins = [e for e in events if e["type"] == "CHECK_IN"]
    outs = [e for e in events if e["type"] == "CHECK_OUT"]
    anchor = (ins or outs or events)[0]
    start = anchor["time"] if ins else None
    incomplete = len(ins) != 1 or len(outs) > 1 or len({e["place"] for e in events}) != 1 or not start
    end = (next((e["time"] for e in outs if e["time"] and start and e["time"] > start), None)
           or (outs[0]["time"] if outs else None))
    return {"place": anchor["place"], "at": start, "end": end, "records": [("place_events", [e["id"]]) for e in events],
            "issue": incomplete or bool(end and start and end <= start) or len(ins) + len(outs) != len(events), "source": "Places"}


def _hub_visits(ctx):
    required = {"hub_contexts": ["id", "context_type_id"], "hub_context_members": ["context_id", "entity_id"],
                "hub_entity_bindings": ["id", "module_id", "entity_kind", "canonical_id"],
                "sessions": ["canonical_id", "start_ms", "end_ms"]}
    if not all(_has(ctx, t, *cols) for t, cols in required.items()):
        return {}, []
    query = """SELECT c.id,b.module_id,b.entity_kind,b.canonical_id
        FROM hub_contexts c JOIN hub_context_members m ON m.context_id=c.id
        JOIN hub_entity_bindings b ON b.id=m.entity_id
        WHERE c.context_type_id='timer_activity' AND b.module_id IN ('places','timer')
        ORDER BY c.id,m.entity_id"""
    groups = collections.defaultdict(lambda: collections.defaultdict(list))
    for identifier, module, kind, ref in ctx.db.execute(query):
        groups[identifier][(module, kind)].append(ref)
    facts, sessions = [], {}
    for identifier, refs in groups.items():
        timers, places = refs[("timer", "session")], refs[("places", "place")]
        if len(timers) != 1 or len(places) != 1:
            continue
        timer = ctx.db.execute("SELECT start_ms,end_ms FROM sessions WHERE canonical_id=?", (timers[0],)).fetchone()
        if timer and _timestamp(timer[0]):
            facts.append({"place": places[0], "at": timer[0], "end": _timestamp(timer[1]),
                          "records": [("hub_contexts", [identifier])], "issue": False, "source": "Contesto Timer"})
            sessions[timers[0]] = True
    return sessions, facts


def _visits(ctx):
    sessions, visits = _hub_visits(ctx)
    if not _has(ctx, "place_events", "event_type", "id", "place_id", "timestamp"):
        return visits, False
    session = "session_uuid" if _has(ctx, "place_events", "session_uuid") else "NULL"
    explicit, legacy = collections.defaultdict(list), []
    for id_, sid, place, kind, stamp in ctx.db.execute(f"SELECT id,{session},place_id,event_type,timestamp FROM place_events ORDER BY timestamp,id"):
        event = dict(id=id_, place=place, type=kind, time=_timestamp(stamp))
        if sid in sessions:
            continue
        if isinstance(sid, str) and sid.strip():
            explicit[sid].append(event)
        else:
            legacy.append(event)
    visits.extend(_visit(group) for group in explicit.values())
    # Same single-global-visit fallback as Places VisitMapper for pre-session rows.
    pending = []
    for e in legacy:
        if e["type"] == "CHECK_IN":
            pending.append(e)
        elif (pending and e["type"] == "CHECK_OUT" and pending[0]["place"] == e["place"]
              and e["time"] and pending[0]["time"] and e["time"] > pending[0]["time"]):
            visits.append(_visit([*pending, e]))
            pending.clear()
        else:
            visits.append(_visit([e]))
    if pending:
        visits.append(_visit(pending))
    return visits, True


def _period(p, start, end):
    def boundary(key):
        if not p.get(key):
            return None
        try:
            day = dt.date.fromisoformat(p[key])
        except ValueError:
            raise ValueError("Data del periodo non valida") from None
        return (day - dt.date(1970, 1, 1)).days * 86400000
    lo, hi = boundary(start), boundary(end)
    if lo is not None and hi is not None and lo > hi:
        raise ValueError("La data finale precede quella iniziale")
    return lo, hi + 86400000 if hi is not None else None


def _within(at, interval):
    lo, hi = interval
    return at is not None and (lo is None or lo <= at) and (hi is None or at < hi)


def _iso(stamp):
    return dt.datetime.fromtimestamp(stamp / 1000, dt.timezone.utc).strftime("%d/%m/%Y %H:%M") if stamp else "—"


def _places(ctx, p):
    a = _period(p, "from", "to")
    b = _period(p, "bfrom", "bto")
    compare = b != (None, None)
    tags = collections.defaultdict(list)
    if _has(ctx, "place_tag_cross_ref", "place_uuid", "tag_id") and _has(ctx, "place_tags", "id", "name"):
        for k, name in ctx.db.execute("SELECT r.place_uuid,t.name FROM place_tag_cross_ref r JOIN place_tags t ON t.id=r.tag_id ORDER BY t.name"):
            if name:
                tags[k].append(name)
    visits, available = _visits(ctx)
    by_place = collections.defaultdict(list)
    for v in visits:
        by_place[v["place"]].append(v)
    if p.get("show") == "visits":
        pid = p.get("place")
        place = ctx.fetch("places", [pid])
        if place is None:
            raise ValueError("Luogo assente dallo snapshot")
        relevant = sorted((v for v in by_place[pid] if a == (None, None) or _within(v["at"], a)),
                          key=lambda v: v["at"] or v["end"] or 0, reverse=True)
        offset = max(0, int(p.get("offset") or 0))
        return ctx.render("atlas_visits.html", place=place, visits=relevant[offset:offset + 60], count=len(relevant),
                          offset=offset, iso=_iso, page_url=lambda **kw: ctx.url("places", **(dict(p) | kw)))
    markers, unmapped, route = [], [], []
    available_places = _has(ctx, "places", "uuid", "lat", "lon")
    for row in ctx.db.execute("SELECT * FROM places ORDER BY uuid") if available_places else []:
        r = dict(row)
        pid = r["uuid"]
        key = [pid]
        vlist = by_place.get(pid, [])
        vals = [v["at"] for v in vlist if _within(v["at"], a)]
        known = [v["at"] for v in vlist if v["at"] is not None]
        invalid = sum(v["issue"] for v in vlist)
        name = r.get("nickname") or r.get("address") or "Luogo senza nome"
        record = {"name": name, "url": ctx.row_url("places", key)}
        try:
            lat, lon = float(r["lat"]), float(r["lon"])
            valid = math.isfinite(lat) and math.isfinite(lon) and abs(lat) <= 90 and abs(lon) <= 180
        except (TypeError, ValueError, OverflowError):
            valid = False
        if not valid:
            unmapped.append(record)
            continue
        status = "Visite documentate" if vals else ("Nessuna visita nel periodo" if known else "Mai visitato nel registro")
        if not available or (not known and (invalid or r.get("first_check_in_at_place"))):
            status = "Registro visite incompleto"
        cats = tags[pid] or ([r["category"]] if r.get("category") else ["Senza categoria"])
        record.update(lat=lat, lon=lon, tags=cats, count=len(vals), previous=sum(_within(v["at"], b) for v in vlist) if compare else None,
                      status=status, incomplete=invalid, last=_iso(max(vals, default=None)), address=r.get("address") or "",
                      archived=bool(r.get("archived")), visits=ctx.url("places", show="visits", place=pid, **{k: p[k] for k in ("from", "to") if p.get(k)}),
                      row=ctx.url("table", table="places", key=_json(key), cell="nickname"), gallery=ctx.url("gallery", table="places", key=_json(key)))
        if _has(ctx, "finance_transactions", "placeId"):
            record["transactions"] = ctx.url("table", table="finance_transactions", column="placeId", value=pid)
        idx = len(markers)
        markers.append(record)
        route.extend([v["at"], idx] for v in vlist if v["at"] is not None and not v["issue"] and _within(v["at"], a))
    ranked = sorted(range(len(markers)), key=lambda i: (-markers[i]["count"], markers[i]["name"].casefold()))
    return ctx.render("atlas_places.html", markers=markers, route=sorted(route), unmapped=unmapped, ranked=ranked,
                      categories=sorted({tag for m in markers for tag in m["tags"]}), compare=compare,
                      available=available, available_places=available_places, iso=_iso)


def handle(ctx, page, p):
    routes = {"gallery": _gallery, "media": _media, "space": _space, "places": _places}
    return routes[page](ctx, p)
