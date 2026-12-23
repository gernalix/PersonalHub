from __future__ import annotations

import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import deliver_personalhub_apk as delivery


class DeliverPersonalHubApkTest(unittest.TestCase):
    def setUp(self) -> None:
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        home_patch = mock.patch.object(Path, "home", return_value=Path(home.name))
        home_patch.start()
        self.addCleanup(home_patch.stop)
        self.channel = Path(home.name) / ".config/personalhub/telegram-channel-id"
        self.channel.parent.mkdir(parents=True)
        self.synthetic_channel = "-100" + "0" * 10
        self.channel.write_text(self.synthetic_channel + "\n")
        self.channel.chmod(0o600)
        gate_patch = mock.patch.object(delivery, "verify_final_apk")
        self.version_gate = gate_patch.start()
        self.addCleanup(gate_patch.stop)

    def test_malformed_or_accessible_channel_file_is_rejected(self) -> None:
        self.channel.chmod(0o644)
        with self.assertRaises(RuntimeError):
            delivery._channel_id()
        self.channel.chmod(0o600)
        self.channel.write_text("invalid")
        with self.assertRaises(RuntimeError):
            delivery._channel_id()
        self.channel.unlink()
        with self.assertRaises(FileNotFoundError):
            delivery._channel_id()
        self.channel.symlink_to(Path.home() / "other")
        with self.assertRaises(OSError):
            delivery._channel_id()

    def test_public_or_ambiguous_destination_prevents_release_mutations(self) -> None:
        for response in ('{"isPrivate": false, "visibility": "PUBLIC"}',
                         '{"isPrivate": true, "visibility": "PUBLIC"}',
                         '{"isPrivate": "false", "visibility": "PRIVATE"}'):
            with self.subTest(response=response), mock.patch.object(
                delivery, "_run", return_value=mock.Mock(stdout=response)
            ) as run, mock.patch.object(delivery, "_ensure_release") as create:
                with self.assertRaisesRegex(RuntimeError, "verified private destination"):
                    delivery.publish_release_asset(Path("example.apk"), "1")
                create.assert_not_called()
                run.assert_called_once()

    def test_version_mismatch_blocks_delivery_before_side_effects(self) -> None:
        with tempfile.NamedTemporaryFile(suffix=".apk") as handle:
            apk = Path(handle.name)
            self.version_gate.side_effect = RuntimeError("APK version mismatch")
            with mock.patch.dict("sys.modules", {"telegram_notify": mock.Mock()}):
                import telegram_notify
                with self.assertRaisesRegex(RuntimeError, "APK version mismatch"):
                    delivery.deliver(apk, "63", telegram_title="PH")
                telegram_notify.send_file.assert_not_called()
                telegram_notify.send_message.assert_not_called()
            self.version_gate.assert_called_once_with(apk, declared_version="63")

    def test_small_and_large_apks_are_attached_to_the_personal_hub_channel(self) -> None:
        for size in (1, 60 * 1024 * 1024):
            with self.subTest(size=size), tempfile.NamedTemporaryFile(suffix=".apk") as handle:
                apk = Path(handle.name)
                handle.truncate(size)
                notifier = mock.Mock()
                with mock.patch.dict("sys.modules", {"telegram_notify": notifier}):
                    with mock.patch.object(delivery, "publish_release_asset") as publish:
                        self.assertEqual("telegram_file", delivery.deliver(apk, "42", telegram_title="PH"))
                notifier.send_file.assert_called_once_with(
                    apk, "PH", "PersonalHub APK 42", chat_id=int(self.synthetic_channel),
                )
                notifier.send_message.assert_not_called()
                publish.assert_not_called()

    def test_send_failure_stays_a_delivery_failure(self) -> None:
        notifier = mock.Mock()
        notifier.send_file.side_effect = RuntimeError("chat not found")
        with tempfile.NamedTemporaryFile(suffix=".apk") as handle:
            with mock.patch.dict("sys.modules", {"telegram_notify": notifier}):
                with mock.patch.object(delivery, "publish_release_asset") as publish:
                    with self.assertRaisesRegex(RuntimeError, "chat not found"):
                        delivery.deliver(Path(handle.name), "42", telegram_title="PH")
        notifier.send_file.assert_called_once()
        notifier.send_message.assert_not_called()
        publish.assert_not_called()

    def test_new_release_targets_exact_full_commit(self) -> None:
        calls: list[list[str]] = []

        def fake_run(args: list[str]) -> mock.Mock:
            calls.append(args)
            return mock.Mock(stdout="")

        with mock.patch.object(delivery, "_release_exists", return_value=False):
            with mock.patch.object(delivery, "_run", side_effect=fake_run):
                delivery._ensure_release("42", "abc123def4567890")

        create = next(call for call in calls if call[:3] == ["gh", "release", "create"])
        target_index = create.index("--target")
        self.assertEqual("abc123def4567890", create[target_index + 1])

    def test_custom_release_tag_is_used_for_smoke_path(self) -> None:
        calls: list[list[str]] = []

        def fake_run(args: list[str]) -> mock.Mock:
            calls.append(args)
            if args[:3] == ["gh", "repo", "view"]:
                return mock.Mock(stdout='{"isPrivate": true, "visibility": "PRIVATE"}')
            if args[:4] == ["git", "-C", str(delivery.REPO_ROOT), "rev-parse"]:
                return mock.Mock(stdout="abc123def4567890\n")
            if args[-1] == "assets":
                return mock.Mock(stdout='{"assets":[]}')
            if args[-1] == "url":
                return mock.Mock(stdout='{"url":"https://example.test/release"}')
            return mock.Mock(stdout="")

        with tempfile.NamedTemporaryFile(suffix=".apk") as handle:
            with mock.patch.object(delivery, "_run", side_effect=fake_run):
                with mock.patch.object(delivery, "_release_exists", return_value=True):
                    delivery.publish_release_asset(
                        Path(handle.name),
                        "42",
                        release_tag="personalhub-dev-apk-smoke",
                        release_title="Smoke",
                    )

        tagged_calls = [
            call for call in calls
            if call[:3] == ["gh", "release", "upload"] or call[:3] == ["gh", "release", "edit"]
        ]
        self.assertTrue(tagged_calls)
        self.assertTrue(all("personalhub-dev-apk-smoke" in call for call in tagged_calls))

    def test_release_upload_precedes_old_asset_deletion_and_metadata_update(self) -> None:
        with tempfile.NamedTemporaryFile(suffix=".apk") as handle:
            calls: list[list[str]] = []

            def fake_run(args: list[str]) -> mock.Mock:
                calls.append(args)
                if args[:3] == ["gh", "repo", "view"]:
                    return mock.Mock(stdout='{"isPrivate": true, "visibility": "PRIVATE"}')
                if args[:4] == ["git", "-C", str(delivery.REPO_ROOT), "rev-parse"]:
                    return mock.Mock(stdout="abc123def4567890\n")
                if args[-1] == "assets":
                    return mock.Mock(stdout='{"assets":[{"name":"old.apk"}]}')
                if args[-1] == "url":
                    return mock.Mock(stdout='{"url":"https://example.test/release"}')
                return mock.Mock(stdout="")

            with mock.patch.object(delivery, "_run", side_effect=fake_run):
                with mock.patch.object(delivery, "_release_exists", return_value=True):
                    delivery.publish_release_asset(Path(handle.name), "42")

        upload_index = next(i for i, call in enumerate(calls) if call[:3] == ["gh", "release", "upload"])
        delete_index = next(i for i, call in enumerate(calls) if call[:3] == ["gh", "release", "delete-asset"])
        edit_index = next(i for i, call in enumerate(calls) if call[:3] == ["gh", "release", "edit"])
        self.assertLess(upload_index, delete_index)
        self.assertLess(delete_index, edit_index)
        upload = calls[upload_index]
        self.assertEqual(Path(upload[4]).name, "PersonalHub-42-abc123def456.apk")
        self.assertNotIn("#", upload[4])

    def test_failed_upload_keeps_previous_asset_and_does_not_update_metadata(self) -> None:
        with tempfile.NamedTemporaryFile(suffix=".apk") as handle:
            calls: list[list[str]] = []

            def fake_run(args: list[str]) -> mock.Mock:
                calls.append(args)
                if args[:3] == ["gh", "repo", "view"]:
                    return mock.Mock(stdout='{"isPrivate": true, "visibility": "PRIVATE"}')
                if args[:4] == ["git", "-C", str(delivery.REPO_ROOT), "rev-parse"]:
                    return mock.Mock(stdout="abc123def4567890\n")
                if args[-1] == "assets":
                    return mock.Mock(stdout='{"assets":[{"name":"old.apk"}]}')
                if args[:3] == ["gh", "release", "upload"]:
                    raise subprocess.CalledProcessError(1, args)
                return mock.Mock(stdout="")

            with mock.patch.object(delivery, "_run", side_effect=fake_run):
                with mock.patch.object(delivery, "_release_exists", return_value=True):
                    with self.assertRaises(subprocess.CalledProcessError):
                        delivery.publish_release_asset(Path(handle.name), "42")

        self.assertFalse(any(call[:3] == ["gh", "release", "delete-asset"] for call in calls))
        self.assertFalse(any(call[:3] == ["gh", "release", "edit"] for call in calls))


if __name__ == "__main__":
    unittest.main()
