#!/usr/bin/env python3
"""Host-only cutover safety tests. Never interact with ADB or a real package."""
from __future__ import annotations

import argparse
import json
import subprocess
import tempfile
import unittest
import zipfile
from unittest import mock
from pathlib import Path

from android_paired_cutover_v24 import (
    CutoverBlocked,
    Pixel,
    assert_still_frozen,
    execute,
    require_notification_receipt,
    require_single_profile,
    sha,
    stage_and_swap,
    paired_rollback,
    read_frozen_database,
    require_debug_bridge,
    ensure_private_access_for_rollback,
)


class FakePixel:
    def __init__(self, root: Path, fail_command: str | None = None):
        self.root = root
        self.fail_command = fail_command
        self.active = False
        (root / "databases").mkdir()
        (root / "files").mkdir()

    def frozen(self):
        return not self.active

    def app(self, command: str, input_bytes=None) -> str:
        if self.fail_command and self.fail_command in command:
            raise OSError("injected cutover failure")
        out = subprocess.run(
            ["sh", "-c", command], cwd=self.root, input=input_bytes,
            capture_output=True, check=True,
        )
        return out.stdout.decode().strip()


class PairedCutoverTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="ph-cutover-test-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def baseline(self, fail_command=None):
        fake = FakePixel(self.root, fail_command)
        db = self.root / "databases/personalhub.db"
        wal = self.root / "databases/personalhub.db-wal"
        db.write_bytes(b"old coherent database fixture")
        wal.write_bytes(b"old WAL data")
        return fake, {
            "databases/personalhub.db": sha(db),
            "databases/personalhub.db-wal": sha(wal),
        }

    def prepared(self):
        path = self.root / "prepared-v24.db"
        path.write_bytes(b"fully validated new version fixture")
        return path, {"output_sha256": sha(path)}

    def test_frozen_source_and_wal_must_match_snapshot(self):
        fake, expected = self.baseline()
        assert_still_frozen(fake, expected)
        (self.root / "databases/personalhub.db-wal").write_bytes(b"concurrent write")
        with self.assertRaises(CutoverBlocked):
            assert_still_frozen(fake, expected)

    def test_resumed_process_blocks_cutover(self):
        fake, expected = self.baseline()
        fake.active = True
        with self.assertRaisesRegex(CutoverBlocked, "resumed"):
            assert_still_frozen(fake, expected)

    def test_swap_preserves_original_db_and_wal_for_paired_rollback(self):
        fake, expected = self.baseline()
        prepared, report = self.prepared()
        destination = stage_and_swap(fake, prepared, report, expected, "test123")
        self.assertEqual((self.root / "databases/personalhub.db").read_bytes(), prepared.read_bytes())
        for name in ("personalhub.db", "personalhub.db-wal"):
            self.assertTrue((self.root / destination / name).is_file())
        self.assertFalse((self.root / "databases/personalhub.db-wal").exists())

    def test_v25_publish_failure_restores_original_db_and_wal(self):
        fake, expected = self.baseline("mv databases/.ph-v25-")
        prepared, report = self.prepared()
        with self.assertRaises(OSError):
            stage_and_swap(fake, prepared, report, expected, "testv25", target_version=25)
        assert_still_frozen(fake, expected)

    def test_failure_before_first_move_never_removes_live_db(self):
        fake, expected = self.baseline("mv databases/personalhub.db ")
        prepared, report = self.prepared()
        with self.assertRaises(OSError):
            stage_and_swap(fake, prepared, report, expected, "test124")
        assert_still_frozen(fake, expected)

    def test_failure_during_publish_restores_all_original_files(self):
        fake, expected = self.baseline("mv databases/.ph-v24-")
        prepared, report = self.prepared()
        with self.assertRaises(OSError):
            stage_and_swap(fake, prepared, report, expected, "test125")
        assert_still_frozen(fake, expected)

    def test_staged_hash_is_checked_before_moving_original(self):
        fake, expected = self.baseline()
        prepared, report = self.prepared()
        report["output_sha256"] = "f" * 64
        with self.assertRaisesRegex(CutoverBlocked, "hash mismatch"):
            stage_and_swap(fake, prepared, report, expected, "test126")
        assert_still_frozen(fake, expected)

    def test_paired_rollback_uses_explicit_downgrade_then_verifies_the_old_apk(self):
        old_apk = self.root / "previous.apk"
        old_apk.write_bytes(b"verified previous APK")
        device = mock.Mock(serial="pixel-serial")
        device.installed_apk.return_value = "/data/app/previous/base.apk"
        device.shell.return_value = sha(old_apk) + "  /data/app/previous/base.apk"
        with mock.patch("android_paired_cutover_v24.install_apk") as install:
            paired_rollback(device, "files/rollback", old_apk, "rollback123")
        install.assert_called_once_with(old_apk, "pixel-serial", timeout_s=240, paired_rollback=True)
        device.freeze.assert_called_once()
        device.enable.assert_called_once()

    def test_single_profile_and_unfinished_switch(self):
        with self.assertRaisesRegex(CutoverBlocked, "registry unavailable"):
            require_single_profile(b"")
        xml = (
            b'<map><string name="profiles_json">[{"id":"personal"}]</string>'
            b'<string name="active_profile">personal</string></map>'
        )
        require_single_profile(xml)
        with self.assertRaises(CutoverBlocked):
            require_single_profile(xml.replace(b'personal"}]', b'personal"},{"id":"work"}]'))
        with self.assertRaises(CutoverBlocked):
            require_single_profile(xml.replace(b"</map>", b'<string name="pending_switch_to">work</string></map>'))

    def test_notification_receipt_is_fail_closed(self):
        receipt = self.root / "pre.json"
        for invalid in ({"phase": "post", "fedora": True, "telegram": True},
                        {"phase": "pre", "fedora": True, "telegram": False}):
            receipt.write_text(json.dumps(invalid))
            with self.assertRaises(CutoverBlocked):
                require_notification_receipt(receipt)
        receipt.write_text(json.dumps({"phase": "pre", "fedora": True, "telegram": True}))
        require_notification_receipt(receipt)

    def test_without_both_production_flags_no_device_is_contacted(self):
        receipt = self.root / "pre.json"
        receipt.write_text(json.dumps({"phase": "pre", "fedora": True, "telegram": True}))
        args = argparse.Namespace(
            pre_notification=receipt, execute=False, allow_production=False,
        )
        with self.assertRaisesRegex(CutoverBlocked, "Both --execute"):
            execute(args)


class WidgetPreservingFreezeTests(unittest.TestCase):
    def pixel(self):
        with mock.patch("android_paired_cutover_v24.select_target", return_value={
            "status": "ok", "target": {"serial": "pixel-serial", "kind": "pixel"},
        }), mock.patch("android_paired_cutover_v24.resolve_tool", return_value="adb"):
            pixel = Pixel("pixel-serial")
        pixel.shell = mock.Mock()
        pixel.frozen = mock.Mock(return_value=True)
        return pixel

    def test_freeze_and_restore_preserve_enabled_state_and_widget_providers(self):
        for enabled in (0, 1):
            with self.subTest(enabled=enabled):
                pixel = self.pixel()
                pixel.package_state = mock.Mock(side_effect=[
                    (False, enabled), (True, enabled), (False, enabled),
                ])
                pixel.freeze()
                pixel.enable()
                self.assertEqual(pixel.shell.call_args_list, [
                    mock.call("pm", "suspend", "--user", "0", "com.gernalix.personalhub"),
                    mock.call("am", "force-stop", "com.gernalix.personalhub"),
                    mock.call("pm", "unsuspend", "--user", "0", "com.gernalix.personalhub"),
                ])
                self.assertFalse(pixel._suspension_owned)

    def test_existing_suspension_is_not_cleared_by_failure_cleanup(self):
        pixel = self.pixel()
        pixel.package_state = mock.Mock(return_value=(True, 0))
        with self.assertRaisesRegex(CutoverBlocked, "another operation"):
            pixel.freeze()
        pixel.enable()
        pixel.shell.assert_not_called()

    def test_preexisting_disabled_state_is_not_overridden(self):
        pixel = self.pixel()
        pixel.package_state = mock.Mock(return_value=(False, 3))
        with self.assertRaisesRegex(CutoverBlocked, "already disabled"):
            pixel.freeze()
        pixel.enable()
        pixel.shell.assert_not_called()

    def test_failed_suspension_verification_is_fail_closed(self):
        pixel = self.pixel()
        pixel.package_state = mock.Mock(side_effect=[(False, 0), (False, 0)])
        with self.assertRaisesRegex(CutoverBlocked, "not verified"):
            pixel.freeze()
        self.assertTrue(pixel._suspension_owned)

    def test_lost_suspend_response_still_allows_owned_cleanup(self):
        pixel = self.pixel()
        pixel.package_state = mock.Mock(return_value=(False, 0))
        pixel.shell.side_effect = [OSError("response lost after applying suspension"), ""]
        with self.assertRaises(OSError):
            pixel.freeze()
        pixel.enable()
        self.assertFalse(pixel._suspension_owned)

    def test_running_process_blocks_cutover_even_when_suspended(self):
        pixel = self.pixel()
        pixel.package_state = mock.Mock(side_effect=[(False, 0), (True, 0)])
        pixel.frozen.return_value = False
        with self.assertRaisesRegex(CutoverBlocked, "not verified"):
            pixel.freeze()

    def test_failed_unsuspend_does_not_claim_restoration(self):
        pixel = self.pixel()
        pixel.package_state = mock.Mock(side_effect=[(False, 0), (True, 0), (True, 0)])
        pixel.freeze()
        with self.assertRaisesRegex(CutoverBlocked, "restoration"):
            pixel.enable()
        self.assertTrue(pixel._suspension_owned)

    def test_readback_uses_user_zero_and_rejects_missing_state(self):
        pixel = self.pixel()
        pixel.shell.return_value = (
            "  User 0: installed=true suspended=false stopped=true enabled=1\n"
            "  User 10: installed=true suspended=true stopped=true enabled=3\n"
        )
        self.assertEqual((False, 1), pixel.package_state())
        for invalid in ("User 10: suspended=false enabled=0\n", "User 0: installed=true\n"):
            pixel.shell.return_value = invalid
            with self.assertRaises(CutoverBlocked):
                pixel.package_state()


class SoldiResetAuthorizationTest(unittest.TestCase):
    def test_missing_reset_opt_in_never_opens_device(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            receipt = root / "pre.json"
            receipt.write_text(json.dumps(dict(phase="pre", fedora=True, telegram=True)))
            args = argparse.Namespace(pre_notification=receipt, execute=True, allow_production=True,
                output_dir=root / "out", schema_upgrade="26-to-27", discard_soldi_test_data=False)
            with mock.patch("android_paired_cutover_v24.Pixel") as pixel:
                with self.assertRaisesRegex(CutoverBlocked, "authorization"):
                    execute(args)
                pixel.assert_not_called()


class MaintenanceBridgeTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.root = Path(self.folder.name)
        self.reference = self.artifact("old.apk",26)
        self.bridge = self.artifact("maintenance.apk",26)
        self.manifest = {"application-id":"com.gernalix.personalhub","version-code":"81","version-name":"81","debuggable":"true"}
    def tearDown(self): self.folder.cleanup()
    def artifact(self,name,version,identity=None):
        from migrate_personalhub_v21_to_v23 import schema
        path=self.root/name
        payload={"database":{"identityHash":identity or schema(version)["identityHash"]}}
        with zipfile.ZipFile(path,"w") as archive:
            archive.writestr("assets/com.gernalix.personalhub.core.database.PersonalHubDatabase/"+str(version)+".json",json.dumps(payload))
        return path
    def validate(self,manifest=None,bridge=None):
        with mock.patch("android_paired_cutover_v24.apk_manifest",return_value=manifest or self.manifest):
            return require_debug_bridge(bridge or self.bridge,self.reference,26,self.manifest)
    def test_same_version_and_schema_are_accepted(self):
        self.assertEqual(sha(self.bridge),self.validate())
    def test_version_change_is_refused(self):
        with self.assertRaisesRegex(CutoverBlocked,"version"):
            self.validate(dict(self.manifest,**{"version-code":"82"}))
    def test_foreign_package_is_refused(self):
        with self.assertRaisesRegex(CutoverBlocked,"package"):
            self.validate(dict(self.manifest,**{"application-id":"other.app"}))
    def test_non_debuggable_bridge_is_refused(self):
        with self.assertRaisesRegex(CutoverBlocked,"debuggable"):
            self.validate(dict(self.manifest,debuggable="false"))
    def test_incompatible_schema_is_refused(self):
        with self.assertRaisesRegex(CutoverBlocked,"schema"):
            self.validate(bridge=self.artifact("wrong-schema.apk",27))
    def test_noncanonical_schema_identity_is_refused(self):
        with self.assertRaisesRegex(CutoverBlocked,"identity"):
            self.validate(bridge=self.artifact("wrong-identity.apk",26,"different"))
    def test_corrupt_archive_is_refused(self):
        self.bridge.write_bytes(b"not an apk")
        with self.assertRaisesRegex(CutoverBlocked,"contract"):self.validate()
    def test_minified_final_requires_recovery_before_device_access(self):
        receipt=self.root/"pre.json";receipt.write_text(json.dumps(dict(phase="pre",fedora=True,telegram=True)))
        args=argparse.Namespace(pre_notification=receipt,execute=True,allow_production=True,
            output_dir=self.root/"out",schema_upgrade="26-to-27",discard_soldi_test_data=True,
            new_apk=self.reference,maintenance_apk=None,recovery_apk=None)
        with mock.patch("android_paired_cutover_v24.verify_final_apk",return_value={"version-code":"82"}), \
             mock.patch("android_paired_cutover_v24.apk_manifest",return_value=dict(self.manifest,debuggable="false")), \
             mock.patch("android_paired_cutover_v24.Pixel") as device:
            with self.assertRaisesRegex(CutoverBlocked,"recovery APK"):execute(args)
            device.assert_not_called()
    def test_existing_private_access_needs_no_recovery_install(self):
        device=mock.Mock();device.run.return_value=b"uid=app"
        with mock.patch("android_paired_cutover_v24.install_apk") as install:
            ensure_private_access_for_rollback(device,None)
            install.assert_not_called()
    def test_private_access_denied_without_recovery_stays_blocked(self):
        device=mock.Mock();device.run.side_effect=subprocess.CalledProcessError(1,["run-as"])
        with self.assertRaisesRegex(CutoverBlocked,"frozen"):ensure_private_access_for_rollback(device,None)
        device.enable.assert_not_called()
    def test_matching_recovery_restores_access_while_frozen(self):
        device=mock.Mock(serial="pixel");device.run.side_effect=[subprocess.CalledProcessError(1,["run-as"]),b"uid=app"]
        device.shell.return_value=sha(self.bridge)+"  base.apk"
        with mock.patch("android_paired_cutover_v24.install_apk") as install:
            ensure_private_access_for_rollback(device,self.bridge)
            install.assert_called_once_with(self.bridge,"pixel",timeout_s=240,paired_rollback=True)
        device.freeze.assert_called_once();device.enable.assert_not_called()
    def test_recovery_hash_mismatch_never_unfreezes(self):
        device=mock.Mock(serial="pixel");device.run.side_effect=subprocess.CalledProcessError(1,["run-as"])
        device.shell.return_value="different  base.apk"
        with mock.patch("android_paired_cutover_v24.install_apk"):
            with self.assertRaisesRegex(CutoverBlocked,"hash mismatch"):ensure_private_access_for_rollback(device,self.bridge)
        device.enable.assert_not_called()


class MinifiedPairExecutionTest(unittest.TestCase):
    artifact=MaintenanceBridgeTest.artifact
    def tearDown(self): MaintenanceBridgeTest.tearDown(self)
    def setUp(self):
        MaintenanceBridgeTest.setUp(self)
        self.final=self.artifact("final.apk",27);self.recovery=self.artifact("recovery.apk",27)
        self.pre=self.root/"pre.json";self.pre.write_text(json.dumps(dict(phase="pre",fedora=True,telegram=True)))
        self.args=argparse.Namespace(pre_notification=self.pre,execute=True,allow_production=True,
            output_dir=self.root/"cutover",schema_upgrade="26-to-27",discard_soldi_test_data=True,
            new_apk=self.final,maintenance_apk=self.bridge,recovery_apk=self.recovery,serial="pixel")
        self.events=[];self.current=self.reference;self.frozen=False
        self.device=mock.Mock(serial="pixel")
        self.device.installed_apk.side_effect=lambda:str(self.current)
        def run(*args):
            if args[0]=="pull":
                Path(args[2]).write_bytes(self.current.read_bytes());self.events.append("backup-original")
            elif args[:3]==("shell","run-as","com.gernalix.personalhub"):
                if self.current not in (self.bridge,self.recovery):raise subprocess.CalledProcessError(1,["run-as"])
            return b"uid=app"
        self.device.run.side_effect=run
        self.device.shell.side_effect=lambda *args:sha(self.current)+"  base.apk"
        self.device.freeze.side_effect=self.freeze
        self.device.enable.side_effect=self.enable
        self.device.frozen.side_effect=lambda:self.frozen
    def freeze(self): self.frozen=True;self.events.append("freeze")
    def enable(self): self.frozen=False;self.events.append("enable")
    def manifest_for(self,path):
        current=Path(path)
        target=current in (self.final,self.recovery)
        return {"application-id":"com.gernalix.personalhub","version-code":"82" if target else "81",
            "version-name":"82" if target else "81","debuggable":"true" if current in (self.bridge,self.recovery) else "false"}
    def install(self,path,serial,**kwargs):
        self.assertTrue(self.frozen);self.current=Path(path);self.events.append("install-"+Path(path).name)
    def snapshot(self,device,folder,source_version):
        self.assertTrue(self.frozen);self.assertEqual(self.bridge,self.current)
        self.events.append("snapshot");source=folder/"source.db";source.write_bytes(b"coherent source")
        return source,{}
    def migrate(self,source,target,**kwargs):
        self.assertTrue(kwargs["discard_soldi_test_data"]);target.write_bytes(b"validated migrated fixture")
        return dict(status="PASS",source_version=26,target_version=27,source_snapshot_sha256=sha(source),output_sha256=sha(target))
    def rollback(self,device,rollback,old,token):
        self.assertTrue(self.frozen);self.assertEqual(self.recovery,self.current)
        self.events.append("restore-old-pair");self.current=old;self.enable()
    def execute_with(self,snapshot=None,enable=None,install=None):
        from contextlib import ExitStack
        with ExitStack() as stack:
            stack.enter_context(mock.patch("android_paired_cutover_v24.Pixel",return_value=self.device))
            stack.enter_context(mock.patch("android_paired_cutover_v24.verify_final_apk",return_value=self.manifest_for(self.final)))
            stack.enter_context(mock.patch("android_paired_cutover_v24.apk_manifest",side_effect=self.manifest_for))
            stack.enter_context(mock.patch("android_paired_cutover_v24.install_apk",side_effect=install or self.install))
            stack.enter_context(mock.patch("android_paired_cutover_v24.read_frozen_database",side_effect=snapshot or self.snapshot))
            stack.enter_context(mock.patch("migrate_personalhub_v26_to_v27.migrate",side_effect=self.migrate))
            stage=stack.enter_context(mock.patch("android_paired_cutover_v24.stage_and_swap",return_value="files/rollback"))
            stack.enter_context(mock.patch("android_paired_cutover_v24.paired_rollback",side_effect=self.rollback))
            return execute(self.args),stage
    def test_original_backup_precedes_bridge_and_snapshot_and_final_install(self):
        result,_=self.execute_with()
        self.assertEqual("PAIR_INSTALLED_QA_PENDING",result["status"])
        self.assertEqual(self.reference.read_bytes(),Path(result["previous_apk"]).read_bytes())
        self.assertLess(self.events.index("backup-original"),self.events.index("install-maintenance.apk"))
        self.assertLess(self.events.index("install-maintenance.apk"),self.events.index("snapshot"))
        self.assertEqual(self.final,self.current);self.assertFalse(self.frozen)
    def test_people_schema_upgrade_uses_its_own_migrator_without_soldi_reset(self):
        self.reference=self.artifact("old.apk",28);self.current=self.reference
        self.bridge=self.artifact("maintenance.apk",28)
        self.final=self.artifact("final.apk",29);self.recovery=self.artifact("recovery.apk",29)
        self.args.schema_upgrade="28-to-29";self.args.discard_soldi_test_data=False
        def people(source,target):
            target.write_bytes(b"validated people fixture")
            return dict(status="PASS_LOCAL",source_version=28,target_version=29,
                        source_file_sha256=sha(source),source_snapshot_sha256=sha(source),output_sha256=sha(target))
        with mock.patch("migrate_personalhub_v28_to_v29.migrate",side_effect=people) as migration:
            result,stage=self.execute_with()
        migration.assert_called_once()
        self.assertEqual("PAIR_INSTALLED_QA_PENDING",result["status"])
        self.assertEqual(29,stage.call_args.args[-1])
        self.assertEqual(self.final,self.current)
        self.assertFalse(self.frozen)
    def test_sesso_schema_upgrade_uses_its_own_migrator_without_soldi_reset(self):
        self.reference=self.artifact("old.apk",29);self.current=self.reference
        self.bridge=self.artifact("maintenance.apk",29)
        self.final=self.artifact("final.apk",30);self.recovery=self.artifact("recovery.apk",30)
        self.args.schema_upgrade="29-to-30";self.args.discard_soldi_test_data=False
        def sesso(source,target):
            target.write_bytes(b"validated sesso fixture")
            return dict(status="PASS_LOCAL",source_version=29,target_version=30,
                        source_file_sha256=sha(source),source_snapshot_sha256=sha(source),output_sha256=sha(target))
        with mock.patch("migrate_personalhub_v29_to_v30.migrate",side_effect=sesso) as migration:
            result,stage=self.execute_with()
        migration.assert_called_once()
        self.assertEqual("PAIR_INSTALLED_QA_PENDING",result["status"])
        self.assertEqual(30,stage.call_args.args[-1])
        self.assertEqual(self.final,self.current)
        self.assertFalse(self.frozen)
    def test_snapshot_failure_restores_original_apk_without_db_swap(self):
        def fail(*args,**kwargs):raise RuntimeError("snapshot rejected")
        with self.assertRaisesRegex(RuntimeError,"snapshot rejected"):self.execute_with(snapshot=fail)
        self.assertEqual(self.reference.read_bytes(),self.current.read_bytes());self.assertFalse(self.frozen)
        self.assertNotIn("install-final.apk",self.events)
    def test_failure_after_minified_install_uses_matching_recovery_before_rollback(self):
        attempts=[]
        def enable():
            attempts.append(1)
            if len(attempts)==1:raise RuntimeError("unfreeze verification failed")
            self.enable()
        self.device.enable.side_effect=enable
        with self.assertRaisesRegex(RuntimeError,"unfreeze verification failed"):self.execute_with()
        self.assertIn("install-recovery.apk",self.events);self.assertIn("restore-old-pair",self.events)
        self.assertLess(self.events.index("install-recovery.apk"),self.events.index("restore-old-pair"))
        self.assertEqual(self.reference.read_bytes(),self.current.read_bytes());self.assertFalse(self.frozen)
    def test_recovery_failure_keeps_app_frozen_and_preserves_original_backup(self):
        self.device.enable.side_effect=RuntimeError("unfreeze failed")
        def install(path,serial,**kwargs):
            if path==self.recovery:raise RuntimeError("recovery install failed")
            self.install(path,serial,**kwargs)
        with self.assertRaisesRegex(CutoverBlocked,"rollback failed"):self.execute_with(install=install)
        self.assertTrue(self.frozen);self.assertEqual(self.final,self.current)
        self.assertEqual(self.reference.read_bytes(),(self.args.output_dir/"previous.apk").read_bytes())
    def test_unknown_replacement_does_not_get_overwritten_during_failure_cleanup(self):
        foreign=self.artifact("foreign.apk",26,"foreign identity")
        def install(path,serial,**kwargs):
            self.assertTrue(self.frozen);self.current=foreign
        with self.assertRaisesRegex(CutoverBlocked,"outside maintenance"):self.execute_with(install=install)
        self.assertTrue(self.frozen);self.assertEqual(foreign,self.current)


class PendingImportCutoverTest(unittest.TestCase):
    def test_pending_or_damaged_import_blocks_before_any_snapshot_or_marker_mutation(self):
        device=mock.Mock();device.frozen.return_value=True;device.app.return_value=""
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(CutoverBlocked,"import must be recovered"):
                read_frozen_database(device,Path(folder),26)
            self.assertEqual([],list(Path(folder).iterdir()))
        device.run.assert_not_called()
        command=device.app.call_args.args[0]
        self.assertIn("personalhub-import.pending",command)
        self.assertIn("personalhub-import.pending.damaged",command)


if __name__ == "__main__":
    unittest.main()
