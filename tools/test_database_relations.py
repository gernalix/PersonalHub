"""Focused regression tests for the portable PH relationship contract."""
import copy
import json
import unittest
from pathlib import Path

import check_database_relations as catalog


class DatabaseRelationsContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.manifest = json.loads(catalog.MANIFEST.read_text())
        cls.schema = json.loads(catalog.ROOM.read_text())
        cls.identities = json.loads(catalog.IDENTITIES.read_text())

    def test_catalog_matches_room(self):
        self.assertEqual([], catalog.validate(self.manifest, self.schema, self.identities))

    def test_documented_reference_counts_match_manifest(self):
        guide = catalog.MANIFEST.with_suffix('.md').read_text()
        for label, key in (
            ('Riferimenti dipendenti da tipo/namespace/tabella', 'typed_references'),
            ('Contenitori o colonne con riferimenti JSON / payload', 'embedded_references'),
        ):
            with self.subTest(section=key):
                self.assertIn(f'| {label} | {len(self.manifest[key])} |', guide.splitlines())

    def test_missing_native_fk_fails(self):
        changed = copy.deepcopy(self.manifest)
        changed['sqlite_foreign_keys'].pop()
        self.assertTrue(any('Native SQL foreign keys' in x for x in
                            catalog.validate(changed, self.schema, self.identities)))

    def test_new_reference_column_must_be_classified(self):
        changed = copy.deepcopy(self.schema)
        changed['database']['entities'][0]['fields'].append({
            'fieldPath':'newForeignId', 'columnName':'newForeignId',
            'affinity':'TEXT', 'notNull':False,
        })
        failures = catalog.validate(self.manifest, changed, self.identities)
        self.assertTrue(any('Unclassified reference-like columns' in x for x in failures), failures)

    def test_wrong_destination_is_rejected(self):
        changed = copy.deepcopy(self.manifest)
        changed['logical_foreign_keys'][0]['target_columns'] = ['currency']
        failures = catalog.validate(changed, self.schema, self.identities)
        self.assertTrue(any('Non-unique logical FK destination' in x for x in failures), failures)


if __name__ == '__main__':
    unittest.main()
