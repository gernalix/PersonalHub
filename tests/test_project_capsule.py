from contextlib import closing, redirect_stdout
import fnmatch
import importlib.util
import io
import json
from pathlib import Path
import runpy
import sqlite3
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

import yaml

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('project_capsule', ROOT / 'tools/project_capsule.py')
CAPSULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CAPSULE)


class ProjectCapsuleTests(unittest.TestCase):
    def test_schema_rejects_missing_and_unknown_fields(self):
        schema = json.loads((ROOT / 'docs/project-capsule/schema-v1.json').read_text())
        errors = CAPSULE.schema_errors(
            {'schema_version': 'c2.project-capsule.v1', 'unexpected': True}, schema, schema
        )
        self.assertTrue(any('identity: required' in error for error in errors))
        self.assertTrue(any('unexpected: unknown' in error for error in errors))

    def test_all_tracked_files_require_github_actions(self):
        manifest = yaml.safe_load((ROOT / 'project-capsule.yaml').read_text())
        reader = {'argv': ['python3', '-B', 'tools/github_checks.py'], 'cwd': '.'}
        for name in ('build', 'lint', 'test_full', 'test_targeted'):
            self.assertEqual(reader, manifest['commands'][name])
        self.assertEqual({'fast': reader, 'full': reader}, manifest['commands']['verify'])
        self.assertEqual([], manifest['validation_hooks'])
        tracked = subprocess.check_output(['git', 'ls-files', '-z'], cwd=ROOT, text=True)
        remaining = set(tracked.rstrip('\0').split('\0'))
        self.assertIn('project-capsule.yaml', remaining)
        for rule in manifest['change_verification']:
            self.assertTrue(rule['paths'])
            self.assertTrue(rule['commands'])
            for name in rule['commands']:
                self.assertIn(name, ('build', 'lint', 'test_full', 'test_targeted'))
                self.assertTrue(manifest['commands'][name].get('argv'))
            for pattern in rule['paths']:
                remaining.difference_update(fnmatch.filter(remaining, pattern))
        if remaining:
            self.fail(f"{len(remaining)} unmapped paths: {sorted(remaining)[:12]}")

    def test_variant_cannot_import_or_register_a_private_component(self):
        # Exercise the actual gate with in-memory edits, leaving the checkout alone.
        read, parse = Path.read_text, ET.parse
        preview = ROOT / 'app/src/previewB/java/com/gernalix/personalhub/LinkedGalleryAccess.kt'
        overlay = ROOT / 'app/src/play/AndroidManifest.xml'
        private = 'com.supercontacts.app.data.repository.PeoplePhotoBinding'
        resources = 'com.gernalix.personalhub.notifications.R'
        timer = 'com.example.multitimetracker'
        nested = f'{timer}.review.api.ReviewSessions'

        def source(path, *args, **kwargs):
            text = read(path, *args, **kwargs)
            if path == preview:
                text = text.replace('import ', f'import {private}\nimport {resources} as NotificationR\n'
                                    'import com.gernalix.sostanze.data.*\nimport ', 1)
                text = text.replace(f'{timer}.api.ReviewSessions', nested)
            if path.name == 'ReviewSessions.kt' and 'previewB' in path.parts:
                text = text.replace(f'package {timer}.api', f'package {timer}.review.api')
            if path == ROOT / 'feature/soldi/build.gradle.kts':
                text += '\nimplementation(project( path = ":feature:luoghi" ))\n'
            return text

        def manifest(path, *args, **kwargs):
            tree = parse(path, *args, **kwargs)
            if path == overlay:
                service = ET.SubElement(tree.find('application'), 'service')
                service.set('{http://schemas.android.com/apk/res/android}name',
                            'com.gernalix.luoghi.capsules.geofence.ActiveDepartureService')
                activity = ET.SubElement(tree.find('application'), 'activity')
                activity.set('{http://schemas.android.com/apk/res/android}name', '.soldi.SoldiActivity')
            return tree

        output = io.StringIO()
        with patch.object(Path, 'read_text', source), patch.object(ET, 'parse', manifest), redirect_stdout(output):
            with self.assertRaises(SystemExit) as failure:
                runpy.run_path(str(ROOT / 'tools/check_architecture_boundaries.py'))
        self.assertEqual(1, failure.exception.code)
        for forbidden in (private, resources, nested):
            self.assertIn(f'composition root bypasses feature public surface: {forbidden}', output.getvalue())
        self.assertIn('shared feature package: com.gernalix.sostanze.data.*', output.getvalue())
        self.assertIn('app/src/play/AndroidManifest.xml declares feature implementation component '
                      'com.gernalix.luoghi.capsules.geofence.ActiveDepartureService', output.getvalue())
        self.assertIn('declares feature implementation component com.gernalix.personalhub.soldi.SoldiActivity',
                      output.getvalue())
        self.assertIn('feature/soldi/build.gradle.kts depends on feature implementation :feature:luoghi',
                      output.getvalue())

    def test_fast_is_read_only_and_checks_the_declared_changed_file(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            db = Path(temp_dir) / 'registry #1.sqlite'
            manifest = yaml.safe_load((ROOT / 'project-capsule.yaml').read_text())
            canonical_workdir = str(Path(manifest['repository']['canonical_workdir']).expanduser())
            with closing(sqlite3.connect(db)) as conn, conn:
                conn.executescript('''
                    CREATE TABLE projects(project_id INTEGER, slug TEXT);
                    CREATE TABLE repositories(project_id INTEGER, repository_id TEXT, worktree_path TEXT);
                ''')
                conn.execute(
                    'INSERT INTO projects VALUES(?, ?)',
                    (manifest['identity']['project_id'], manifest['identity']['slug']),
                )
                conn.execute(
                    'INSERT INTO repositories VALUES(?, ?, ?)',
                    (manifest['identity']['project_id'], manifest['identity']['repository_id'], canonical_workdir),
                )
            report = CAPSULE.check(ROOT, 'FAST', db, ['project-capsule.yaml'], 5)
            self.assertEqual('PASS', report['status'], report)
            self.assertFalse(any(check['check'].startswith('hook:') for check in report['checks']))
            missing = CAPSULE.check(ROOT, 'FAST', db, ['unmapped.file'], 5)
            self.assertEqual('FAIL', missing['status'], missing)
            self.assertTrue(any(check['check'] == 'change_verification:unmapped.file' for check in missing['checks']))


if __name__ == '__main__':
    unittest.main()
