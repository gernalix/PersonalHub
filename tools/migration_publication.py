"""Publish and resume validated migration artifacts on a single filesystem."""

import fcntl
import hashlib
import json
import os
import stat
from pathlib import Path


def _hash(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def _exists(path: Path) -> bool:
    return os.path.lexists(path)


def _private(path: Path, *, directory: bool = False) -> None:
    info = path.lstat()
    kind = stat.S_ISDIR if directory else stat.S_ISREG
    if not kind(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise ValueError(f"Untrusted publication artifact: {path.name}")


def _sync_directory(path: Path) -> None:
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def _pending(output: Path) -> Path:
    return Path(str(output) + ".publication-pending.json")


def _source_fingerprint(source: Path) -> dict:
    wal = Path(str(source) + "-wal")
    return {"source_sha256": _hash(source), "wal_sha256": _hash(wal) if wal.is_file() else None}


def publication_request(
    source: Path, output: Path, backup: Path, receipt: Path, *, stage_prefix: str,
    intent: dict | None = None, metadata: tuple[Path, ...] = (),
) -> tuple[dict, dict | None]:
    """Validate the requested source and resume only an attributable publication."""
    destinations = (backup, output, *metadata, receipt)
    pending = _pending(output)
    if not source.is_file() or source in (*destinations, pending):
        raise ValueError("Source missing or overlapping publication paths")
    request = {
        "source": str(source), **_source_fingerprint(source), "output": str(output),
        "stage_prefix": stage_prefix, "intent": intent or {},
        "destinations": [path.name for path in destinations],
    }
    if _exists(pending):
        return request, _resume(output, destinations, request)
    if _exists(receipt):
        _private(receipt)
        report = json.loads(receipt.read_text(encoding="utf-8"))
        return request, _completed(report, request, destinations)
    if any(_exists(path) for path in destinations):
        raise ValueError("Destination artifact exists without publication proof")
    return request, None


def _proof(report: dict, request: dict) -> dict:
    proof = report.get("publication") if isinstance(report, dict) else None
    if not isinstance(proof, dict) or proof.get("version") != 1 or proof.get("request") != request:
        raise ValueError("Destination artifact exists without matching publication proof")
    entries = proof.get("inputs")
    names = ["backup.db", "target.db", *(
        f"publication-{index}.json" for index in range(len(request["destinations"]) - 3)
    )]
    if (not isinstance(entries, list) or len(entries) != len(names)
            or any(not isinstance(item, dict) or item.get("name") != name
                   or not isinstance(item.get("sha256"), str)
                   for item, name in zip(entries, names, strict=True))):
        raise ValueError("Invalid publication input inventory")
    return proof


def _check_hash(path: Path, expected: str) -> None:
    _private(path)
    if _hash(path) != expected:
        raise ValueError(f"Publication artifact changed: {path.name}")


def _completed(report: dict, request: dict, destinations: tuple[Path, ...]) -> dict:
    proof = _proof(report, request)
    for path, item in zip(destinations[:-1], proof["inputs"], strict=True):
        _check_hash(path, item["sha256"])
    return report


def _resume(output: Path, destinations: tuple[Path, ...], request: dict) -> dict:
    pending = _pending(output)
    receipt = destinations[-1]
    # Open without following a foreign symlink and serialize publication on this inode.
    try:
        fd = os.open(pending, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        if not _exists(receipt):
            raise ValueError("Pending publication disappeared") from None
        _private(receipt)
        report = json.loads(receipt.read_text(encoding="utf-8"))
        return _completed(report, request, destinations)
    with os.fdopen(fd, encoding="utf-8") as stream:
        fcntl.flock(stream, fcntl.LOCK_EX)
        marker = pending if _exists(pending) else receipt
        _private(marker)
        if not os.path.samestat(os.fstat(stream.fileno()), marker.lstat()):
            raise ValueError("Publication marker changed")
        report = json.load(stream)
        proof = _proof(report, request)
        if _exists(receipt) and os.path.samestat(os.fstat(stream.fileno()), receipt.lstat()):
            _completed(report, request, destinations)
            _sync_directory(output.parent)
            if marker == pending:
                pending.unlink()
                _sync_directory(output.parent)
            return report

        folder = proof.get("stage")
        if not isinstance(folder, str) or Path(folder).name != folder or not folder.startswith(request["stage_prefix"]):
            raise ValueError("Invalid publication staging directory")
        stage = output.parent / folder
        _private(stage, directory=True)
        staged_receipt = stage / f"publication-{len(destinations) - 3}.json"
        _private(staged_receipt)
        if not os.path.samestat(os.fstat(stream.fileno()), staged_receipt.lstat()):
            raise ValueError("Pending receipt does not belong to staging")
        inputs = []
        for destination, item in zip(destinations[:-1], proof["inputs"], strict=True):
            staged = stage / item["name"]
            _check_hash(staged, item["sha256"])
            inputs.append((staged, destination))
        inputs.append((staged_receipt, receipt))
        for staged, destination in inputs:
            if _exists(destination):
                _private(destination)
                if not os.path.samestat(staged.lstat(), destination.lstat()):
                    raise ValueError(f"Foreign publication artifact: {destination.name}")
        if any(request[key] != value for key, value in _source_fingerprint(Path(request["source"])).items()):
            raise ValueError("Source changed before publication recovery")
        _sync_directory(output.parent)
        _link(inputs)
        pending.unlink()
        _sync_directory(output.parent)
        return report


def _link(inputs: list[tuple[Path, Path]], published: list[Path] | None = None) -> None:
    parent = inputs[-1][1].parent
    for index, (staged, destination) in enumerate(inputs):
        last = index == len(inputs) - 1
        if last:
            _sync_directory(parent)
        try:
            os.link(staged, destination)
        except FileExistsError:
            if published is not None:
                raise
            _private(destination)
            if not os.path.samestat(staged.lstat(), destination.lstat()):
                raise ValueError(f"Foreign publication artifact: {destination.name}") from None
        else:
            if published is not None and not last:
                published.append(destination)
    _sync_directory(parent)


def publish_validated_migration(
    frozen: Path, stage: Path, backup: Path, output: Path, receipt: Path, report: dict,
    *, request: dict, metadata: tuple[tuple[Path, dict], ...] = (),
) -> None:
    """Persist provenance before linking inputs and link the receipt last."""
    inputs = [(frozen, backup), (stage, output)]
    for index, (destination, payload) in enumerate(metadata):
        staged_json = stage.parent / f"publication-{index}.json"
        with staged_json.open("x", encoding="utf-8") as stream:
            json.dump(payload, stream, indent=2, sort_keys=True)
            stream.write("\n")
        inputs.append((staged_json, destination))

    report["publication"] = {
        "version": 1, "request": request, "stage": stage.parent.name,
        "inputs": [{"name": path.name, "sha256": _hash(path)} for path, _ in inputs],
    }
    staged_receipt = stage.parent / f"publication-{len(metadata)}.json"
    with staged_receipt.open("x", encoding="utf-8") as stream:
        json.dump(report, stream, indent=2, sort_keys=True)
        stream.write("\n")
    inputs.append((staged_receipt, receipt))
    if [path.name for _, path in inputs] != request["destinations"]:
        raise ValueError("Publication destinations changed")
    for path, _ in inputs:
        path.chmod(0o600)
        with path.open("rb") as stream:
            os.fsync(stream.fileno())
    _sync_directory(stage.parent)

    if any(request[key] != value for key, value in _source_fingerprint(Path(request["source"])).items()):
        raise ValueError("Source changed before migration publication")
    pending = _pending(output)
    published = []
    with staged_receipt.open("rb") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        os.link(staged_receipt, pending)
        try:
            _sync_directory(output.parent)
            _link(inputs, published)
        except Exception:
            # A complete receipt remains usable after an uncertain final sync.
            if not _exists(receipt) or not os.path.samestat(staged_receipt.lstat(), receipt.lstat()):
                for destination in reversed(published):
                    destination.unlink()
                pending.unlink()
                _sync_directory(output.parent)
                raise
            # Normal unwinding removes staging, so retain the complete receipt as proof.
            pending.unlink()
            raise
        pending.unlink()
        _sync_directory(output.parent)
