"""Private, content-addressed storage for standalone PersonalHub SAF exports."""
import fcntl
import hashlib
import json
import os
import re
import sqlite3
import tempfile
from contextlib import closing, contextmanager
from pathlib import Path

from .vendor.analyzer.header import DbHeader

ROOT = Path(__file__).resolve().parents[1]
CATALOG = json.loads((ROOT / "docs/DATABASE_RELATIONS.json").read_text())
STATE = Path(os.environ.get("PH_EXPLORER_STATE", Path.home()/".local/share/ph-explorer"))
SHA = re.compile("[0-9a-f]{64}")


def quote(name):
    return '"' + name.replace('"', '""') + '"'


def connect(path):
    db = sqlite3.connect(path.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)
    db.row_factory = sqlite3.Row
    db.execute("pragma query_only=on")
    db.execute("pragma trusted_schema=off")
    return db


def validate(path):
    with path.open("rb") as f:
        header = DbHeader.parse(f.read(100))
    if header.signature_damaged or path.stat().st_size != header.page_count(path.stat().st_size) * header.page_size:
        raise ValueError("Intestazione o lunghezza del database incoerente")
    with closing(connect(path)) as db:
        version = db.execute("pragma user_version").fetchone()[0]
        room_file = (ROOT / CATALOG["room_schema_path"]).with_name(f"{version}.json")
        if not room_file.exists():
            raise ValueError("Versione Room senza schema di riferimento")
        room = json.loads(room_file.read_text())["database"]
        identity = db.execute("select identity_hash from room_master_table where id=42").fetchone()
        if not identity or identity[0] != room["identityHash"]:
            raise ValueError("Firma dello schema Room inattesa")
        for entity in room["entities"]:
            columns = {r["name"] for r in db.execute("select name from pragma_table_info(?)", (entity["tableName"],))}
            if not {f["columnName"] for f in entity["fields"]} <= columns:
                raise ValueError("Export incompleto rispetto allo schema Room")
        if db.execute("pragma integrity_check").fetchone()[0] != "ok":
            raise ValueError("integrity_check fallito")
        violations = sum(1 for _ in db.execute("pragma foreign_key_check"))
        return {"schema": version, "room_tables": len(room["entities"]), "fk_violations": violations,
                "bytes": path.stat().st_size, "page_size": header.page_size, "free_pages": header.freelist_count}


def syncdir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def standalone(path):
    if any(Path(str(path)+s).exists() for s in ("-wal", "-shm", "-journal")):
        raise ValueError("Selezionare un export SAF chiuso e autonomo")


def install(source, state=STATE):
    source = source.resolve(strict=True)
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    if state.stat().st_uid != os.getuid() or state.stat().st_mode & 0o077:
        raise ValueError("La directory privata deve appartenere all’utente ed essere 0700")
    with (state / "import.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        with tempfile.NamedTemporaryFile(dir=state, prefix=".incoming-", delete=False) as tmp:
            path = Path(tmp.name)
            try:
                standalone(source)
                before = source.stat()
                digest = hashlib.sha256()
                with source.open("rb") as f:
                    while chunk := f.read(1024*1024):
                        tmp.write(chunk)
                        digest.update(chunk)
                tmp.flush()
                os.fsync(tmp.fileno())
                after = source.stat()
                if (before.st_ino,before.st_size,before.st_mtime_ns) != (after.st_ino,after.st_size,after.st_mtime_ns):
                    raise ValueError("Il file è cambiato durante la copia")
                standalone(source)
                meta = validate(path)
                sha = digest.hexdigest()
                os.chmod(path,0o400)
                path.replace(state / (sha + ".db"))
                for dest, content in ((sha+".json", json.dumps(meta)), ("current",sha)):
                    with tempfile.NamedTemporaryFile(mode="w", dir=state,delete=False) as pointer:
                        pointer.write(content)
                        pointer.flush()
                        os.fsync(pointer.fileno())
                    os.replace(pointer.name, state / dest)
                    syncdir(state)
                return sha, meta
            finally:
                path.unlink(missing_ok=True)


def current(state=STATE):
    return (state / "current").read_text().strip()


def db_path(state, sha):
    if not SHA.fullmatch(sha):
        raise ValueError("Identificatore snapshot non valido")
    path = state / (sha+".db")
    if not path.is_file():
        raise FileNotFoundError
    return path
