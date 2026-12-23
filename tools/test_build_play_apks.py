import contextlib
import io
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import build_play_apks as build


class SigningBoundaryTest(unittest.TestCase):
    def exercise(self, returncode):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            output = root / 'out.apks'
            paths = []
            signing = {'ANDROID_SHARED_STORE_FILE': str(root / 'encrypted.jks'),
                       'ANDROID_SHARED_KEY_ALIAS': 'upload',
                       'ANDROID_SHARED_STORE_PASSWORD': 'synthetic-store-secret',
                       'ANDROID_SHARED_KEY_PASSWORD': 'synthetic-key-secret'}

            def child(command, **kwargs):
                self.assertNotIn('synthetic-store-secret', repr(command))
                self.assertNotIn('synthetic-key-secret', repr(command))
                self.assertNotIn('BWS_ACCESS_TOKEN', kwargs['env'])
                for flag, secret in (('--ks-pass=file:', 'synthetic-store-secret'),
                                     ('--key-pass=file:', 'synthetic-key-secret')):
                    path = Path(next(arg[len(flag):] for arg in command if arg.startswith(flag)))
                    paths.append(path)
                    self.assertEqual(0o600, path.stat().st_mode & 0o777)
                    self.assertEqual(secret, path.read_text().strip())
                if returncode == 0:
                    output.write_bytes(b'synthetic apks fixture')
                return subprocess.CompletedProcess(command, returncode, b'', b'')

            args = ['build_play_apks.py', '--bundle', str(root/'input.aab'), '--bundletool', str(root/'tool.jar'),
                    '--certificate', str(root/'public.pem'), '--output', str(output), '--universal']
            with (patch('sys.argv', args), patch.dict(os.environ, {'XDG_RUNTIME_DIR': directory, 'BWS_ACCESS_TOKEN': 'synthetic-bootstrap'}),
                  patch.object(build, 'validate'), patch.object(build, 'read_signing', return_value=signing),
                  patch.object(build.subprocess, 'run', side_effect=child), contextlib.redirect_stdout(io.StringIO())):
                if returncode:
                    with self.assertRaisesRegex(ValueError, 'diagnostic suppressed'):
                        build.main()
                else:
                    build.main()
            self.assertEqual(2, len(paths))
            self.assertTrue(all(not path.exists() for path in paths))

    def test_passwords_are_ephemeral_and_never_argv_or_child_environment(self):
        self.exercise(0)

    def test_failure_also_removes_password_files(self):
        self.exercise(1)


if __name__ == '__main__':
    unittest.main()
