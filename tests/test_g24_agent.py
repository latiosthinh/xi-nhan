"""G24: the snapshot carries the PC's LAN IPv4 (`lanAddress`, DHCP story).

`detect_lan_address()` (UDP-socket trick) is best-effort: any failure yields
"" and `AgentCore.assemble()` then omits the field entirely (offline machines
must not crash). The phone learns the new address from any snapshot it
receives, typically over USB.
"""

from __future__ import annotations

import unittest
from unittest import mock

from agent.server import AgentCore, detect_lan_address
from agent.store import Store

from tests.helpers import make_config

TOKEN = "g24-test-token"


class DetectLanAddressTests(unittest.TestCase):
    def test_returns_udp_socket_local_address(self) -> None:
        sock = mock.MagicMock()
        sock.getsockname.return_value = ("192.168.1.50", 54321)
        with mock.patch("agent.server.socket.socket", return_value=sock) as ctor:
            self.assertEqual(detect_lan_address(), "192.168.1.50")
        ctor.assert_called_once()
        sock.connect.assert_called_once_with(("8.8.8.8", 53))
        sock.settimeout.assert_called_once_with(1.0)
        sock.close.assert_called_once()

    def test_connect_failure_returns_empty(self) -> None:
        sock = mock.MagicMock()
        sock.connect.side_effect = OSError("no route to host")
        with mock.patch("agent.server.socket.socket", return_value=sock):
            self.assertEqual(detect_lan_address(), "")
        sock.close.assert_called_once()

    def test_socket_failure_returns_empty(self) -> None:
        with mock.patch("agent.server.socket.socket",
                        side_effect=OSError("no sockets")):
            self.assertEqual(detect_lan_address(), "")

    def test_getsockname_failure_returns_empty(self) -> None:
        sock = mock.MagicMock()
        sock.getsockname.side_effect = OSError("not bound")
        with mock.patch("agent.server.socket.socket", return_value=sock):
            self.assertEqual(detect_lan_address(), "")


class SnapshotLanAddressTests(unittest.TestCase):
    def _core(self) -> AgentCore:
        store = Store(":memory:")
        self.addCleanup(store.close)
        cfg = make_config(pairingToken=TOKEN, lan={"enabled": False})
        return AgentCore(cfg, store, [], absorb_history=False)

    def test_assemble_includes_detected_lan_address(self) -> None:
        with mock.patch("agent.server.detect_lan_address",
                        return_value="192.168.1.50"):
            body = self._core().assemble()
        self.assertEqual(body["lanAddress"], "192.168.1.50")

    def test_assemble_omits_lan_address_when_undetectable(self) -> None:
        with mock.patch("agent.server.detect_lan_address", return_value=""):
            body = self._core().assemble()
        self.assertNotIn("lanAddress", body)

    def test_assemble_lan_address_present_in_real_detection_path(self) -> None:
        # No patching: either the field is absent (undetectable here) or it is
        # a plain IPv4 string — never crashes either way.
        body = self._core().assemble()
        addr = body.get("lanAddress")
        if addr is not None:
            self.assertIsInstance(addr, str)
            self.assertTrue(addr)


if __name__ == "__main__":
    unittest.main()
