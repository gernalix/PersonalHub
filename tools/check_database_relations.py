#!/usr/bin/env python3
"""Validate the portable PH relationship catalog against Room and optional SQLite export.

Read-only: no DDL, no import, no modification of the user's database.
"""
import argparse
import json
import re
import sqlite3
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / 'docs/DATABASE_RELATIONS.json'
ROOM = ROOT / 'core/database/schemas/com.gernalix.personalhub.core.database.PersonalHubDatabase/30.json'
IDENTITIES = ROOT / 'core/database/src/main/assets/canonical-identities.json'


def looks_like_reference(name):
    if name in ('id', 'uuid', 'canonical_id') or 'inter_key_' in name:
        return False
    return bool(re.search(r'(?:^|_)(?:id|uuid|key|ref|reference|ids)(?:$|_)', name, re.I)
                or re.search(r'(?:Id|UUID|Key|Ref|Reference|Ids)$', name))


def from_room(e):
    return {
        'table': e['tableName'],
        'primary_key': e['primaryKey']['columnNames'],
        'columns': [f['columnName'] for f in e['fields']],
    }


def declared_fk(table, fk):
    return {
        'source': table,
        'columns': fk['columns'],
        'target': fk['table'],
        'target_columns': fk['referencedColumns'],
        'on_delete': fk['onDelete'],
        'on_update': fk['onUpdate'],
    }


def validate(manifest, schema, identities):
    errors = []
    def require(condition, message):
        if not condition:
            errors.append(message)

    db = schema['database']
    entries = db['entities']
    actual = {e['tableName']: e for e in entries}
    require(manifest['room_schema_version'] == db['version'], 'Room schema version mismatch')
    source_db = (ROOT/'core/database/src/main/java/com/gernalix/personalhub/core/database/PersonalHubDatabase.kt').read_text()
    current_version = re.search(r'const val SCHEMA_VERSION\s*=\s*(\d+)', source_db)
    require(current_version is not None and int(current_version.group(1)) == db['version'],
            'PersonalHubDatabase.kt currently targets a different Room schema version')
    require(manifest['room_identity_hash'] == db['identityHash'], 'Room identity hash mismatch')
    require(len(actual) == len(manifest['room_tables']), 'Room table count mismatch')
    table_by_name = {e['table']: e for e in manifest['room_tables']}
    require(len(table_by_name) == len(manifest['room_tables']), 'Duplicate table catalog entries')
    for name, entity in actual.items():
        got = table_by_name.get(name)
        require(got is not None, f'Uncatalogued Room table: {name}')
        if got:
            for k, v in from_room(entity).items():
                require(got.get(k) == v, f'Stale table metadata: {name}.{k}')
    require(set(table_by_name) == set(actual), 'Extra or missing Room tables')
    expected_fk = [declared_fk(e['tableName'], f) for e in entries for f in e.get('foreignKeys', [])]
    sort_fk = lambda fk: (fk['source'], tuple(fk['columns']), fk['target'], tuple(fk['target_columns']))
    require(sorted(manifest['sqlite_foreign_keys'], key=sort_fk) == sorted(expected_fk, key=sort_fk),
            'Native SQL foreign keys differ from Room; refresh manifest explicitly')

    # Classify every FK-like column, including misleading identifiers and correlation IDs.
    declared_sources = {(f['source'], c) for f in expected_fk for c in f['columns']}
    probable = {(table, f['columnName']) for table, e in actual.items() for f in e['fields']
                if looks_like_reference(f['columnName']) and (table, f['columnName']) not in declared_sources}
    classified = set()
    seen_links = set()
    for kind in ('logical_foreign_keys', 'typed_references', 'embedded_references'):
        for item in manifest[kind]:
            pair = (item['source'], tuple(item['columns']))
            location = ()
            if kind == 'embedded_references':
                location = (item['container'], item['json_path'])
            link = (kind, pair, location)
            require(link not in seen_links, f'Duplicate {kind} relationship: {pair} {location}')
            seen_links.add(link)
            source = actual.get(item['source'])
            require(source is not None or item['source'] in manifest['runtime_tables'], f'Unknown source: {pair}')
            if source:
                for col in item['columns']:
                    require(col in {f['columnName'] for f in source['fields']}, f'Unknown source column: {pair}')
                    classified.add((item['source'], col))
            if kind == 'logical_foreign_keys':
                require(item['source'] in actual and item['target'] in actual, f'Logical FK table absent: {pair}')
                if item['target'] in actual:
                    te = actual[item['target']]
                    destination = item['target_columns']
                    unique = destination == te['primaryKey']['columnNames'] or any(
                        idx['unique'] and idx['columnNames'] == destination for idx in te.get('indices', []))
                    require(unique, f'Non-unique logical FK destination: {pair} -> {item["target"]}.{destination}')
                    for c in destination:
                        require(c in {f['columnName'] for f in te['fields']}, f'Missing target field {item["target"]}.{c}')
                require((item['source'], item['columns'][0]) not in declared_sources,
                        f'Native FK improperly duplicated as logical: {pair}')
    # Explicit dispositions: identities, provenance/externals, correlation IDs, local-only scalars.
    reviewed = manifest['reviewed_columns']
    for key, record in reviewed.items():
        require('.' in key, f'Invalid reviewed column: {key}')
        table, col = key.split('.', 1)
        require(table in actual and col in {x['columnName'] for x in actual[table]['fields']},
                f'Unrecognized reviewed column: {key}')
        require(record['kind'] in {'identity', 'provider', 'correlation', 'namespace', 'scalar', 'legacy', 'opaque'},
                f'Missing reviewed classification: {key}')
        require(bool(record.get('explanation')), f'Missing explanation: {key}')
        classified.add((table, col))
    require(not (probable - classified), 'Unclassified reference-like columns: ' + ', '.join(
        f'{t}.{c}' for t,c in sorted(probable-classified)))
    require(not (set(reviewed) & {f'{t}.{c}' for t,c in declared_sources}), 'Reviewed column is native FK')
    require(len(manifest['runtime_tables']) == len(set(manifest['runtime_tables'])), 'Duplicate runtime table name')
    for name, item in manifest['runtime_tables'].items():
        require(name not in actual, f'Runtime table duplicates Room: {name}')
        require((ROOT / item['source_file']).is_file(), f'Missing runtime source: {name}')
        require(bool(item.get('description')), f'Missing runtime explanation: {name}')
    for edge in manifest['snapshot_json_links']:
        require(edge['source'].startswith('snapshot.json.') and edge['target'].startswith('snapshot.json.'),
                f'Invalid embedded snapshot edge: {edge}')
    # As a cross-reference, the historical canonical classifier must not silently lose records.
    ids = {x['table'] for x in identities['tables']}
    require(ids <= set(actual), 'Canonical registry mentions missing Room entities')
    return errors


def validate_export(path, manifest):
    errors = []
    connection = sqlite3.connect(f'file:{path}?mode=ro&immutable=1', uri=True)
    try:
        version = connection.execute('PRAGMA user_version').fetchone()[0]
        if version != manifest['room_schema_version']:
            errors.append(f'Export schema version {version} differs from manifest')
        tables = {r[0] for r in connection.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}
        required = {x['table'] for x in manifest['room_tables']}
        if missing := required-tables:
            errors.append('Room tables absent from export: ' + ', '.join(sorted(missing)))
        # FTS4 produces an index table plus four shadow tables for each index.
        known = required | set(manifest['runtime_tables']) | {'android_metadata', 'room_master_table'}
        unexpected = {t for t in tables-known if not t.startswith('hub_history_fts_')}
        if unexpected:
            errors.append('Undocumented export tables: ' + ', '.join(sorted(unexpected)))
        actual_fk = set()
        for table in tables:
            for f in connection.execute('PRAGMA foreign_key_list("' + table.replace('"','""') + '")'):
                actual_fk.add((table, f[3], f[2], f[4]))
        expected_fk = {(f['source'], src, f['target'], dst) for f in manifest['sqlite_foreign_keys']
                       for src,dst in zip(f['columns'], f['target_columns'])}
        if not expected_fk <= actual_fk:
            errors.append('Export lacks expected Room foreign keys')
        return errors, {'tables':len(tables), 'views':connection.execute("SELECT count(*) FROM sqlite_master WHERE type='view'").fetchone()[0],
                        'sqlite_foreign_keys':len(actual_fk), 'fts_tables':sum(x.startswith('hub_history_fts_') for x in tables)}
    finally:
        connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--snapshot', type=Path, help='Optional local exported SQLite, inspected read-only')
    args = parser.parse_args()
    manifest = json.loads(MANIFEST.read_text())
    schema = json.loads(ROOM.read_text())
    identities = json.loads(IDENTITIES.read_text())
    errors = validate(manifest, schema, identities)
    if args.snapshot:
        problems, stat = validate_export(args.snapshot.resolve(), manifest)
        errors += problems
        print('Export structure:', json.dumps(stat, sort_keys=True))
    if errors:
        for message in errors:
            print('FAIL:', message, file=sys.stderr)
        return 1
    print('PASS_LOCAL: Room tables:',len(manifest['room_tables']),
          'native FK:',len(manifest['sqlite_foreign_keys']),
          'logical direct FK:',len(manifest['logical_foreign_keys']),
          'typed:',len(manifest['typed_references']),
          'embedded:',len(manifest['embedded_references']),
          'runtime tables:',len(manifest['runtime_tables']))
    return 0


if __name__ == '__main__':
    sys.exit(main())
