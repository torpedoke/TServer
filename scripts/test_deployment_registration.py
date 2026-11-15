"""Packet 110 probe regressions; no server, Gradle, credentials or network."""
import ast
import importlib.util
import io
from pathlib import Path
import struct
import unittest
from unittest import mock


def load_probe(filename):
    spec = importlib.util.spec_from_file_location(filename, Path(__file__).with_name(filename))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


deployment = load_probe("test-room-deployment.py")
entry_wait = load_probe("test-entry-wait.py")
cluster_recovery = load_probe("test-cluster-recovery.py")


class RegistrationFrameTest(unittest.TestCase):
    def test_packet_header_and_official_schema_fields_are_complete(self):
        packet = deployment.registration_frame()
        size, kind = struct.unpack(">ii", packet[:8])
        self.assertEqual(110, kind)
        self.assertEqual(len(packet) - 8, size)
        self.assertGreater(size, 0)
        self.assertLessEqual(size, 10000)
        body = io.BytesIO(packet[8:])

        def read_utf():
            length = struct.unpack(">H", body.read(2))[0]
            encoded = body.read(length)
            self.assertEqual(length, len(encoded))
            return encoded.decode("ascii")

        self.assertEqual("com.corrodinggames.rts", read_utf())
        self.assertEqual((5, 176, 176), struct.unpack(">iii", body.read(12)))
        self.assertEqual("TServerProbe", read_utf())
        self.assertEqual(b"\x00", body.read(1))
        self.assertEqual("com.corrodinggames.rts.java", read_utf())
        self.assertEqual("tserver-probe-fingerprint", read_utf())
        self.assertEqual(0, struct.unpack(">i", body.read(4))[0])
        self.assertEqual("", read_utf())
        self.assertEqual("", read_utf())
        self.assertEqual(b"", body.read())

    def test_wire_bytes_match_java_write_utf_ascii_and_no_password_layout(self):
        expected_body = (
            b"\x00\x16com.corrodinggames.rts"
            b"\x00\x00\x00\x05\x00\x00\x00\xb0\x00\x00\x00\xb0"
            b"\x00\x0cTServerProbe\x00"
            b"\x00\x1bcom.corrodinggames.rts.java"
            b"\x00\x19tserver-probe-fingerprint"
            b"\x00\x00\x00\x00\x00\x00\x00\x00"
        )
        expected = struct.pack(">ii", len(expected_body), 110) + expected_body
        self.assertEqual(expected, deployment.registration_frame())

    def test_identity_is_fixed_across_calls_and_all_probe_imports(self):
        expected = deployment.registration_frame()
        for helper in (deployment, entry_wait.d, cluster_recovery.d):
            with self.subTest(module=helper.__file__):
                self.assertEqual(expected, helper.registration_frame())
                self.assertEqual(expected, helper.registration_frame())

    def test_entry_connect_sends_preregistration_then_populated_registration(self):
        client = mock.Mock()
        with mock.patch.object(entry_wait.socket, "create_connection", return_value=client) as connect, \
                mock.patch.object(entry_wait.d, "receive", return_value=(161, b"")) as receive:
            self.assertIs(client, entry_wait.connect(5123))
        connect.assert_called_once_with(("127.0.0.1", 5123), timeout=5)
        client.settimeout.assert_called_once_with(20)
        receive.assert_called_once_with(client)
        self.assertEqual([
            mock.call(deployment.frame(160, deployment.utf("com.corrodinggames.rts") + struct.pack(">i", 4))),
            mock.call(deployment.registration_frame()),
        ], client.sendall.call_args_list)

    def test_all_three_send_sites_use_helper_and_never_empty_packet_110(self):
        for filename in ("test-room-deployment.py", "test-entry-wait.py", "test-cluster-recovery.py"):
            with self.subTest(filename=filename):
                tree = ast.parse(Path(__file__).with_name(filename).read_text(encoding="utf-8"))
                registrations = []
                for node in ast.walk(tree):
                    if not isinstance(node, ast.Call):
                        continue
                    name = node.func.id if isinstance(node.func, ast.Name) else getattr(node.func, "attr", None)
                    if name == "frame" and node.args and isinstance(node.args[0], ast.Constant) and node.args[0].value == 110:
                        self.assertEqual(2, len(node.args), "Packet 110 must have a body")
                        self.assertFalse(isinstance(node.args[1], ast.Constant) and node.args[1].value == b"")
                    if name == "sendall" and node.args and isinstance(node.args[0], ast.Call):
                        target = node.args[0].func
                        called = target.id if isinstance(target, ast.Name) else getattr(target, "attr", None)
                        if called == "registration_frame":
                            registrations.append(node)
                self.assertEqual(1, len(registrations))


if __name__ == "__main__":
    unittest.main(verbosity=2)
