import base64
import io
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch

import ph_data_bridge as bridge


class DataBridgeTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        result = subprocess.run(
            ["/usr/bin/openssl", "genpkey", "-algorithm", "EC", "-pkeyopt",
             "ec_paramgen_curve:prime256v1", "-outform", "DER"], capture_output=True, check=True,
        )
        cls.key = base64.b64encode(result.stdout).decode()

    def test_strict_payload_and_canonical_retry(self):
        options = b'{"id":"test","changes":[{"action":"people.create","name":"synthetic"}]}'
        canonical = bridge.payload("apply", io.BytesIO(options))
        same = b'{"changes":[{"name":"synthetic","action":"people.create"}],"id":"test"}'
        self.assertEqual(canonical, bridge.payload("apply", io.BytesIO(same)))
        for invalid in (b'{"id":1,"id":2}', b'{"cmd":"undo"}', b'{"q":NaN}', b"[]",
                        b" " * (bridge.MAX_REQUEST + 1), b'{"q":"\xff"}'):
            with self.subTest(invalid=invalid[:12]), self.assertRaisesRegex(bridge.BridgeError, "invalid_request"):
                bridge.payload("apply", io.BytesIO(invalid))

    def test_geofence_history_is_a_read_command_with_canonical_parameters(self):
        self.assertIn("geofence_history", bridge.COMMANDS)
        payload = bridge.payload("geofence_history", io.BytesIO(b'{"kind":"coverage","from_ms":100,"to_ms":200,"q":"fixture","limit":5}'))
        self.assertEqual(json.loads(payload), {"cmd": "geofence_history", "kind": "coverage", "from_ms": 100,
                                               "to_ms": 200, "q": "fixture", "limit": 5})

    def test_real_signatures_bind_challenge_and_entire_payload(self):
        with bridge.private_key(self.key) as fd:
            public = base64.b64decode(bridge.public_key(fd)["public_key"])
            proof = bridge.sign(fd, b"x" * 32, b'{"cmd":"status"}')
        with tempfile.TemporaryDirectory() as directory:
            key = Path(directory) / "public"
            key.write_bytes(public)
            signature = Path(directory) / "signature"
            signature.write_bytes(proof)
            for challenge, body, valid in (
                (b"x" * 32, b'{"cmd":"status"}', True),
                (b"y" * 32, b'{"cmd":"status"}', False),
                (b"x" * 32, b'{"cmd":"undo"}', False),
            ):
                check = subprocess.run(
                    ["/usr/bin/openssl", "dgst", "-sha256", "-keyform", "DER",
                     "-verify", str(key), "-signature", str(signature)],
                    input=bridge.DOMAIN + challenge + body, capture_output=True,
                )
                self.assertEqual(check.returncode == 0, valid)

    def test_places_review_needs_no_input(self):
        self.assertIn("places_review", bridge.COMMANDS)
        self.assertEqual(bridge.payload("places_review", None), b'{"cmd":"places_review"}')

    def test_rehearsal_timeout_is_scoped_to_retirement(self):
        for action in ("places.retire_imports", "places.import_history", "places.merge"):
            body = json.dumps({"changes": [{"action": action}]}).encode()
            for cmd in ("preview", "apply", "read"):
                expected = 130 if action == "places.retire_imports" and cmd != "read" else 16
                self.assertEqual(expected, bridge.response_timeout(bridge.payload(cmd, io.BytesIO(body))))

    def test_socket_success_and_disconnection_cleanup(self):
        for disconnect in (False, True):
            with self.subTest(disconnect=disconnect), tempfile.TemporaryDirectory() as directory:
                self.exercise_socket(Path(directory), disconnect)

    def exercise_socket(self, runtime, disconnect):
        worker = None
        removed = []
        received = []
        command = b'{"cmd":"status"}'

        def fake_adb(_prefix, *args, timeout=8):
            nonlocal worker
            if args[0] == "shell":
                return b"Result: Bundle[{socket=ph.bridge.00000000000000000000000000000001}]\n"
            if args[1] == "--remove":
                removed.append(args[2])
                return b""
            listener = socket.socket(socket.AF_UNIX)
            listener.bind(args[2].removeprefix("localfilesystem:"))
            listener.listen(1)

            def server():
                with listener, listener.accept()[0] as peer:
                    peer.sendall(b"x" * 32)
                    for _ in range(2):
                        size = int.from_bytes(bridge.read_exact(peer, 4), "big")
                        received.append(bridge.read_exact(peer, size))
                    if not disconnect:
                        peer.sendall(bridge.frame(b'{"ok":true,"data":{"write":false}}'))

            worker = threading.Thread(target=server)
            worker.start()
            return b""

        with patch.object(bridge, "physical_adb", return_value=["adb", "-s", "test"]), \
             patch.object(bridge, "adb_run", side_effect=fake_adb), \
             patch.object(bridge, "private_runtime", return_value=runtime), \
             bridge.private_key(self.key) as fd:
            if disconnect:
                with self.assertRaisesRegex(bridge.BridgeError, "indeterminate"):
                    bridge.exchange(fd, bridge.APP, command)
            else:
                self.assertFalse(bridge.exchange(fd, bridge.APP, command)["data"]["write"])
        worker.join(timeout=3)
        self.assertFalse(worker.is_alive())
        self.assertEqual(received[1], command)
        self.assertEqual(len(removed), 1)
        self.assertFalse(list(runtime.iterdir()))

    def test_multiple_transports_need_the_same_physical_identity(self):
        devices = [{"kind": "pixel", "state": "device", "serial": route} for route in ("wifi:123", "USB123")]

        def properties(route, *args):
            if args[-1] == "ro.product.device":
                return b"akita"
            return b"same-phone"

        with patch.object(bridge.android, "resolve_tool", return_value="/usr/bin/adb"), \
             patch.object(bridge.android, "list_devices", return_value=(devices, False)), \
             patch.object(bridge, "adb_run", side_effect=properties):
            self.assertEqual(bridge.physical_adb()[-1], "USB123")
        with patch.object(bridge.android, "resolve_tool", return_value="/usr/bin/adb"), \
             patch.object(bridge.android, "list_devices", return_value=(devices, False)), \
             patch.object(bridge, "adb_run", side_effect=[b"akita", b"akita", b"one", b"two"]):
            with self.assertRaisesRegex(bridge.BridgeError, "device_unavailable"):
                bridge.physical_adb()

    def test_client_identity_uses_one_field_and_preserves_input(self):
        inherited = {bridge.FIELD: "stale", "OP_SERVICE_ACCOUNT_TOKEN": "synthetic", "BW_SESSION": "test"}
        with patch.dict(os.environ, inherited), patch.object(bridge.subprocess, "run",
                return_value=subprocess.CompletedProcess([], 0, self.key.encode(), b"")) as call:
            self.assertEqual(bridge.client_identity(), self.key)
            command = call.call_args.args[0]
            self.assertTrue(command[0].endswith("/.local/bin/op-credential"))
            self.assertEqual(command[1:6], ["--ref", bridge.REF, "--var", bridge.FIELD, "--"])
            self.assertFalse(inherited.keys() & call.call_args.kwargs["env"].keys())
            self.assertEqual(call.call_args.kwargs["stdin"], subprocess.DEVNULL)
            self.assertNotIn(self.key, str(command))

    def test_no_inherited_key_on_reader_failure(self):
        with patch.dict(os.environ, {bridge.FIELD: self.key}), patch.object(bridge.subprocess, "run",
                return_value=subprocess.CompletedProcess([], 1, b"private", b"private")) as call:
            with self.assertRaisesRegex(bridge.BridgeError, "^credential_unavailable$"):
                bridge.start(["public-key"])
            call.assert_called_once()

    def test_exit_codes_and_redacted_errors(self):
        out = io.StringIO()
        with patch.object(bridge, "client_identity", return_value=self.key), patch("sys.stdout", out), \
             patch.object(bridge, "exchange", return_value={"ok": False, "error": "authentication"}):
            self.assertEqual(bridge.main(["status"]), 3)
        self.assertEqual(json.loads(out.getvalue()), {"ok": False, "error": "authentication"})


if __name__ == "__main__":
    unittest.main()
