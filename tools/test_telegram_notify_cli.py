"""Exercise the PersonalHub delivery CLI at its public transport boundary."""
import contextlib
import io
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

import deliver_personalhub_apk as delivery


class DeliveryCliTests(unittest.TestCase):
    def setUp(self):
        folder = self.enterContext(tempfile.TemporaryDirectory())
        self.apk = Path(folder) / 'fixture.apk'
        self.provider = mock.Mock(spec=['send_file'])
        self.enterContext(mock.patch.dict(sys.modules, telegram_notify=self.provider))
        self.channel = self.enterContext(mock.patch.object(delivery, '_channel_id', return_value=123))
        self.verify = self.enterContext(mock.patch.object(delivery, 'verify_final_apk'))

    def invoke(self, *args):
        argv = ['deliver_personalhub_apk.py', str(self.apk), '--version', '5', *args]
        with mock.patch.object(sys, 'argv', argv), contextlib.redirect_stderr(io.StringIO()), \
                contextlib.redirect_stdout(io.StringIO()):
            return delivery.main()

    def test_missing_file_stops_before_verification_and_transport(self):
        self.assertEqual(1, self.invoke())
        self.verify.assert_not_called()
        self.channel.assert_not_called()
        self.provider.send_file.assert_not_called()

    def test_default_and_explicit_titles(self):
        self.apk.touch()
        for options, title in (([], 'PersonalHub APK'), (['--telegram-title', 'Custom'], 'Custom')):
            with self.subTest(title=title):
                self.assertEqual(0, self.invoke(*options))
                self.verify.assert_called_once_with(self.apk, declared_version='5')
                self.provider.send_file.assert_called_once_with(
                    self.apk, title, 'PersonalHub APK 5', chat_id=123)
                self.verify.reset_mock()
                self.provider.reset_mock()

    def test_transport_failure_cannot_report_success(self):
        self.apk.touch()
        self.provider.send_file.side_effect = RuntimeError('unavailable')
        self.assertEqual(1, self.invoke())
        self.provider.send_file.assert_called_once()
