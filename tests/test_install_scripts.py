"""Provisioning/ops scripts: WhatIf safety, hooks merge, autostart, adapter.

Drives the real .ps1 files under Windows PowerShell 5.1 with disposable
fake profiles (USERPROFILE / XPX_STARTUP_DIR under TEMP) and a stub adb.cmd
first on PATH, asserting:

- Install-Dock -WhatIf prints the plan (incl. device-owner + set-home
  command strings) with zero side effects;
- Install-Dock source embeds the exact dpm/set-home commands;
- a stubbed real run issues install / run-as / set-device-owner /
  set-home-activity / reverse and never prints the token;
- the extracted helper (Push-DockSettings.ps1) builds ONE correctly quoted
  remote run-as command per private file (single `sh -c` argument,
  `mkdir ... && cat > ...`, content fed via stdin, never on the command
  line) and verifies existence without echoing contents;
- Install-Dock.ps1 delegates BOTH private-file writes to the helper;
- Test-Dock.ps1 no longer invokes a token-printing Python subprocess and
  carries the hard failure gates (missing capture / no matching event /
  reverse recovery / nan jank / zero rendered frames);
- no script echoes a token/credential variable;
- hooks install is idempotent, preserves foreign keys, creates a backup;
- hooks uninstall removes only dock entries and is safe to rerun;
- autostart install is idempotent, uninstall is clean, WhatIf writes
  nothing;
- hook_adapter posts allowlisted metadata only and always exits 0.
"""

from __future__ import annotations

import contextlib
import http.client
import http.server
import importlib.util
import json
import os
import re
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

REPO = Path(__file__).resolve().parents[1]
SCRIPTS = REPO / "scripts"
POWERSHELL = "powershell"


def run_ps1(script: str, *args: str, env_extra: dict | None = None,
            timeout: int = 120) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    # Keep config.json writes out of the repo (G24): the provisioning scripts
    # honor XPX_CONFIG like agent.config.resolve_config_path.
    env.setdefault("XPX_CONFIG", os.path.join(tempfile.gettempdir(),
                                              "xpx-test-config.json"))
    # Hermetic: a developer's XINHAN_ADB_SERIAL must never pick the device.
    env.pop("XINHAN_ADB_SERIAL", None)
    if env_extra:
        env.update({k: str(v) for k, v in env_extra.items()})
    cmd = [POWERSHELL, "-NoProfile", "-ExecutionPolicy", "Bypass",
           "-File", str(SCRIPTS / script), *args]
    return subprocess.run(
        cmd, capture_output=True, timeout=timeout, env=env,
        cwd=str(REPO), stdin=subprocess.DEVNULL,
    )


def decode(proc: subprocess.CompletedProcess) -> tuple[str, str]:
    out = proc.stdout.decode("utf-8", errors="replace")
    err = proc.stderr.decode("utf-8", errors="replace")
    return out, err


def plausible_settings_xml(token: str = "stub-prev", address: str = "10.0.0.2",
                           port: int = 8765, pin: str = "1234",
                           extra: str = "") -> str:
    """A plausible aidock_settings.xml (<map> root + server_port, R3)."""
    return (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
        "<map>\n"
        f'    <string name="server_address">{address}</string>\n'
        f'    <int name="server_port" value="{port}" />\n'
        f'    <string name="token">{token}</string>\n'
        f'    <string name="exit_pin">{pin}</string>\n'
        f"{extra}"
        "</map>\n"
    )


def make_stub_adb(directory: Path, fail_dpm: bool = False,
                  fail_runas: bool = False, read_mode: str = "ok",
                  read_xml: str | None = None,
                  devices: tuple[str, ...] = ("TESTSERIAL01",)) -> Path:
    """adb.cmd that logs every invocation to <dir>/adb_calls.log.

    Also: echoes the PUSHED marker for the helper's `test -s` existence
    probe, appends stdin bytes to <dir>/adb_stdin.log for commands that
    feed file content through stdin (the `cat >` writes), and answers
    `adb devices` with the `devices` serials each in state `device` (the
    scripts' single-device serial auto-resolution; pass `devices=()` for
    no device, several entries for the ambiguous case).

    fail_runas: every `run-as` invocation exits non-zero (simulates a
    non-debuggable build / broken private-file write).
    read_mode: how the `test -f` existence probe and the `cat
    shared_prefs/aidock_settings.xml` pull answer - 'ok' (PRESENT + the
    read_xml fixture, plausible by default), 'empty' (PRESENT, no bytes),
    'error' (ABSENT + adb failure - the file does not exist), 'partial'
    (PRESENT + writes the read_xml fixture - truncated content - and then
    fails, simulating adb writing partial output before a nonzero status)
    or 'failread' (PRESENT + adb read failure - transient error with the
    file still on the phone).
    """
    log = directory / "adb_calls.log"
    stdin_log = directory / "adb_stdin.log"
    resp_file = directory / "read_response.xml"
    resp_file.write_text(
        plausible_settings_xml() if read_xml is None else read_xml,
        encoding="utf-8")
    dev_echo = (" & ".join(f"echo {s} device" for s in devices) + " & "
                if devices else "")
    lines = [
        "@echo off",
        f'echo %* >> "{log}"',
        'echo(%*| findstr /x /c:"devices" >nul && (echo List of devices '
        f'attached & {dev_echo}exit /b 0)',
    ]
    if fail_runas:
        lines += [
            'echo %* | findstr /c:"run-as" >nul',
            "if not errorlevel 1 (",
            "  echo run-as: package not debuggable",
            "  exit /b 1",
            ")",
        ]
    if fail_dpm:
        lines += [
            'echo %* | findstr /i "set-device-owner" >nul',
            "if not errorlevel 1 (",
            "  echo Failed: not allowed to set device owner or already set",
            "  exit /b 1",
            ")",
        ]
    probe_line = {
        "ok": 'echo %* | findstr /c:"test -f shared_prefs" >nul && echo PRESENT',
        "empty": 'echo %* | findstr /c:"test -f shared_prefs" >nul && echo PRESENT',
        "error": 'echo %* | findstr /c:"test -f shared_prefs" >nul && echo ABSENT',
        "partial": 'echo %* | findstr /c:"test -f shared_prefs" >nul && echo PRESENT',
        "failread": 'echo %* | findstr /c:"test -f shared_prefs" >nul && echo PRESENT',
    }[read_mode]
    read_line = {
        "ok": f'echo %* | findstr /c:"cat shared_prefs" >nul && type "{resp_file}"',
        "empty": 'echo %* | findstr /c:"cat shared_prefs" >nul && type nul',
        "error": 'echo %* | findstr /c:"cat shared_prefs" >nul && exit /b 1',
        "partial": f'echo %* | findstr /c:"cat shared_prefs" >nul && '
                   f'type "{resp_file}" && exit /b 1',
        "failread": 'echo %* | findstr /c:"cat shared_prefs" >nul && exit /b 1',
    }[read_mode]
    lines += [
        probe_line,
        read_line,
        'echo %* | findstr /c:"test -s" >nul && echo PUSHED',
        'echo %* | findstr /c:"cat >" >nul && '
        f'findstr /v /c:"__xpx_no_match__" >> "{stdin_log}"',
        "exit /b 0",
    ]
    stub = directory / "adb.cmd"
    stub.write_text("\r\n".join(lines) + "\r\n", encoding="ascii")
    return log


def adb_log_path(directory: Path) -> Path:
    return directory / "adb_calls.log"


def path_with_stub(stub_dir: Path) -> str:
    return str(stub_dir) + os.pathsep + os.environ.get("PATH", "")


def write_foreign_settings(home: Path) -> Path:
    claude = home / ".claude"
    claude.mkdir(parents=True, exist_ok=True)
    settings = claude / "settings.json"
    settings.write_text(json.dumps({
        "model": "opus",
        "permissions": {"allow": ["Bash"]},
        "hooks": {
            "Stop": [{"hooks": [{"type": "command", "command": "echo foreign"}]}],
            "SessionStart": [{"hooks": [{"type": "command", "command": "echo other"}]}],
        },
    }, indent=2), encoding="utf-8")
    return settings


def dock_entries(settings: dict, event: str) -> list:
    hooks = settings.get("hooks") or {}
    entries = hooks.get(event) or []
    if isinstance(entries, dict):
        entries = [entries]
    out = []
    for entry in entries:
        for h in entry.get("hooks") or []:
            if "hook_adapter.py" in str(h.get("command", "")):
                out.append(entry)
                break
    return out


class InstallDockWhatIfTests(unittest.TestCase):
    def test_whatif_prints_plan_and_touches_nothing(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-adb-") as td:
            stub = Path(td)
            log = make_stub_adb(stub)
            env = {"PATH": path_with_stub(stub), "STUB_LOG": str(log)}
            proc = run_ps1("Install-Dock.ps1", "-WhatIf", env_extra=env)
            out, err = decode(proc)
            self.assertEqual(proc.returncode, 0, err)
            # plan contains the exact device-owner and set-home commands
            self.assertIn(
                "dpm set-device-owner dev.xperia.aidock/.kiosk.DeviceAdminReceiver",
                out,
            )
            self.assertIn(
                "cmd package set-home-activity dev.xperia.aidock/.ui.HomeActivity",
                out,
            )
            self.assertIn("reverse tcp:8765 tcp:8765", out)
            # zero side effects: stub adb never invoked
            self.assertFalse(
                log.exists(),
                "WhatIf invoked adb: "
                + (log.read_text(encoding="utf-8", errors="replace")
                   if log.exists() else ""),
            )

    def test_source_embeds_device_owner_and_set_home_commands(self) -> None:
        src = (SCRIPTS / "Install-Dock.ps1").read_text(encoding="utf-8")
        self.assertIn(
            "dpm set-device-owner dev.xperia.aidock/.kiosk.DeviceAdminReceiver",
            src,
        )
        self.assertIn(
            "cmd package set-home-activity dev.xperia.aidock/.ui.HomeActivity",
            src,
        )
        uninstall_src = (SCRIPTS / "Uninstall-Dock.ps1").read_text(encoding="utf-8")
        self.assertIn("uninstall dev.xperia.aidock", uninstall_src)
        self.assertIn("reverse --remove", uninstall_src)


class InstallDockStubRunTests(unittest.TestCase):
    TOKEN = "UNIQUE_SECRET_TOKEN_XYZ"

    def test_stubbed_run_issues_all_commands_without_token_leak(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-adb-") as td:
            stub = Path(td)
            log = make_stub_adb(stub)
            env = {"PATH": path_with_stub(stub), "STUB_LOG": str(log)}
            proc = run_ps1(
                "Install-Dock.ps1", "-SkipBuild",
                "-Token", self.TOKEN, "-ServerAddress", "192.168.1.50",
                "-Pin", "4242",
                env_extra=env,
            )
            out, err = decode(proc)
            self.assertEqual(proc.returncode, 0, err)
            self.assertTrue(log.exists(), "stub adb never called")
            calls = log.read_text(encoding="utf-8", errors="replace")
            self.assertIn("install -r", calls)
            self.assertIn("run-as dev.xperia.aidock", calls)
            self.assertIn(
                "dpm set-device-owner dev.xperia.aidock/.kiosk.DeviceAdminReceiver",
                calls,
            )
            self.assertIn(
                "cmd package set-home-activity dev.xperia.aidock/.ui.HomeActivity",
                calls,
            )
            self.assertIn("reverse tcp:8765 tcp:8765", calls)
            # token never printed
            self.assertNotIn(self.TOKEN, out)
            self.assertNotIn(self.TOKEN, err)

    def test_device_owner_failure_prints_fallback(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-adb-") as td:
            stub = Path(td)
            log = make_stub_adb(stub, fail_dpm=True)
            env = {"PATH": path_with_stub(stub), "STUB_LOG": str(log)}
            proc = run_ps1("Install-Dock.ps1", "-SkipBuild", env_extra=env)
            out, err = decode(proc)
            self.assertEqual(proc.returncode, 0, err)
            # adb output reported verbatim
            self.assertIn("Failed: not allowed to set device owner", out)
            # fallback message
            self.assertIn("Fallback: launcher mode", out)
            # remaining steps still ran
            self.assertIn("set-home-activity", log.read_text(encoding="utf-8"))


class InstallDockCertPushTests(unittest.TestCase):
    """Step (c2): push the PUBLIC LAN cert to files/lan_cert.pem (finding 3)."""

    def _run(self, *args: str) -> tuple[subprocess.CompletedProcess, str, str]:
        with tempfile.TemporaryDirectory(prefix="xpx-adb-") as td:
            stub = Path(td)
            log = make_stub_adb(stub)
            env = {"PATH": path_with_stub(stub), "STUB_LOG": str(log)}
            proc = run_ps1("Install-Dock.ps1", "-SkipBuild", *args,
                           env_extra=env)
            out, err = decode(proc)
            calls = (log.read_text(encoding="utf-8", errors="replace")
                     if log.exists() else "")
            return proc, out + err, calls

    def test_whatif_plan_mentions_cert_push(self) -> None:
        proc, out, calls = self._run("-WhatIf")
        self.assertEqual(proc.returncode, 0, out)
        self.assertIn("lan_cert.pem", out)
        # cert path resolved like the agent config default (repo certs/lan.pem)
        self.assertIn(
            str(REPO / "certs" / "lan.pem").replace("\\", "/"),
            out.replace("\\", "/"),
        )
        self.assertEqual(calls, "", "WhatIf invoked adb")

    def test_stubbed_run_pushes_public_cert_via_run_as(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-cert-") as td:
            cert = Path(td) / "lan.pem"
            cert.write_text(
                "-----BEGIN CERTIFICATE-----\nMIIBfakefixture==\n"
                "-----END CERTIFICATE-----\n", encoding="ascii")
            proc, out, calls = self._run(
                "-CertPath", str(cert),
                "-Token", "UNIQUE_SECRET_TOKEN_XYZ",
                "-ServerAddress", "192.168.1.50",
            )
            self.assertEqual(proc.returncode, 0, out)
            self.assertIn("run-as dev.xperia.aidock", calls)
            self.assertIn("files/lan_cert.pem", calls)
            self.assertIn("LAN cert pushed", out)
            # token still never printed
            self.assertNotIn("UNIQUE_SECRET_TOKEN_XYZ", out)

    def test_missing_cert_is_generated_and_install_continues(self) -> None:
        # R2: a missing cert is GENERATED (agent ensure_lan_certs) and the
        # public cert is pushed - the install no longer skips it.
        with tempfile.TemporaryDirectory(prefix="xpx-gencert-") as td:
            missing = Path(td) / "xpx-no-such-lan.pem"
            proc, out, calls = self._run("-CertPath", str(missing))
            self.assertEqual(proc.returncode, 0, out)
            self.assertTrue(missing.exists(), "cert not generated at -CertPath")
            self.assertTrue(
                Path(td).joinpath("xpx-no-such-lan.key").exists(),
                "key not generated next to the cert")
            self.assertIn("lan_cert.pem", calls)
            self.assertIn("LAN cert pushed", out)
            # the rest of the run still happened
            self.assertIn("install -r", calls)
            self.assertIn(
                "cmd package set-home-activity dev.xperia.aidock/.ui.HomeActivity",
                calls,
            )
            self.assertIn("reverse tcp:8765 tcp:8765", calls)


class InstallDockDefaultConfigTests(unittest.TestCase):
    """R2: the DEFAULT path provisions the generated config's real material.

    No -Token/-Port/-ServerAddress/-CertPath: everything comes from the
    XPX_CONFIG config.json that Enable-Wifi.ps1 -ConfigOnly maintains.
    """

    TOKEN = "z" * 43  # real-looking 43-char value
    CERT_BODY = ("-----BEGIN CERTIFICATE-----\nMIIBdefaultfixture==\n"
                 "-----END CERTIFICATE-----\n")

    def _run(self, td: Path, cfg: dict, *args: str,
             fail_runas: bool = False):
        stub = make_stub_adb(td, fail_runas=fail_runas)
        cfg_path = td / "config.json"
        cfg_path.write_text(json.dumps(cfg), encoding="utf-8")
        env = {"PATH": path_with_stub(td), "XPX_CONFIG": str(cfg_path)}
        proc = run_ps1("Install-Dock.ps1", "-SkipBuild",
                       "-Adb", str(td / "adb.cmd"), "-Serial", "TESTSERIAL01",
                       *args, env_extra=env)
        out, err = decode(proc)
        calls = (stub.read_text(encoding="utf-8", errors="replace")
                 if stub.exists() else "")
        stdin = ((td / "adb_stdin.log")
                 .read_text(encoding="utf-8", errors="replace")
                 if (td / "adb_stdin.log").exists() else "")
        return proc, out + err, calls, stdin, cfg_path

    def test_default_invocation_pushes_config_material(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-r2a-") as td_s:
            td = Path(td_s)
            cert = td / "lan.pem"
            cert.write_text(self.CERT_BODY, encoding="ascii")
            (td / "lan.key").write_text(  # pair complete: no regeneration
                "-----BEGIN PRIVATE KEY-----\nMIIBstubkey==\n"
                "-----END PRIVATE KEY-----\n", encoding="ascii")
            proc, out, calls, stdin, cfg_path = self._run(td, {
                "port": 9876,
                "pairingToken": self.TOKEN,
                "lan": {"enabled": False, "token": self.TOKEN, "address": "",
                        "certPath": str(cert)},
            })
            self.assertEqual(proc.returncode, 0, out)
            self.assertIn("install -r", calls)
            self.assertIn("dpm set-device-owner", calls)
            # the settings XML on stdin carries the CONFIG's material
            tok = re.search(r'<string name="token">([^<]*)</string>', stdin)
            self.assertIsNotNone(tok, "no settings XML on stdin")
            self.assertEqual(tok.group(1), self.TOKEN)  # exact equality
            port = re.search(r'<int name="server_port" value="(\d+)"', stdin)
            self.assertIsNotNone(port)
            self.assertEqual(port.group(1), "9876")  # config port
            cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
            self.assertTrue(cfg["lan"].get("address"),
                            "Enable-Wifi -ConfigOnly persisted no lan.address")
            addr = re.search(
                r'<string name="server_address">([^<]*)</string>', stdin)
            self.assertIsNotNone(addr)
            self.assertEqual(addr.group(1), cfg["lan"]["address"])
            # cert bytes (from the config certPath) pushed
            self.assertIn("MIIBdefaultfixture", stdin)
            self.assertIn("files/lan_cert.pem", calls)
            # token never printed
            self.assertNotIn(self.TOKEN, out)

    def test_default_install_maps_the_effective_port_not_the_parameter_default(self) -> None:
        # V6: config port != parameter default, -Port omitted => the phone is
        # told to dial the config port and the final adb reverse must map
        # EXACTLY that port (not the 8765 parameter default).
        with tempfile.TemporaryDirectory(prefix="xpx-r2d-") as td_s:
            td = Path(td_s)
            cert = td / "lan.pem"
            cert.write_text(self.CERT_BODY, encoding="ascii")
            (td / "lan.key").write_text(  # pair complete: no regeneration
                "-----BEGIN PRIVATE KEY-----\nMIIBstubkey==\n"
                "-----END PRIVATE KEY-----\n", encoding="ascii")
            proc, out, calls, stdin, _ = self._run(td, {
                "port": 9876,
                "pairingToken": self.TOKEN,
                "lan": {"enabled": False, "token": self.TOKEN,
                        "address": "192.168.77.55",
                        "certPath": str(cert)},
            })
            self.assertEqual(proc.returncode, 0, out)
            reverse_lines = [ln.strip() for ln in calls.splitlines()
                             if "reverse" in ln]
            self.assertEqual(
                reverse_lines, ["-s TESTSERIAL01 reverse tcp:9876 tcp:9876"],
                "adb reverse must map the effective port exactly")
            port = re.search(r'<int name="server_port" value="(\d+)"', stdin)
            self.assertIsNotNone(port, "no settings XML on stdin")
            self.assertEqual(port.group(1), "9876")  # same port as the mapping

    def test_provisioning_failure_aborts_before_owner_home_reverse(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-r2b-") as td_s:
            td = Path(td_s)
            cert = td / "lan.pem"
            cert.write_text(self.CERT_BODY, encoding="ascii")
            (td / "lan.key").write_text("stub-key\n", encoding="ascii")
            proc, out, calls, stdin, _ = self._run(td, {
                "port": 8765,
                "pairingToken": self.TOKEN,
                "lan": {"enabled": False, "token": self.TOKEN,
                        "address": "192.168.77.55",
                        "certPath": str(cert)},
            }, fail_runas=True)
            self.assertNotEqual(proc.returncode, 0, out)
            self.assertNotIn("dpm set-device-owner", calls)
            self.assertNotIn("set-home-activity", calls)
            self.assertNotIn("reverse", calls)

    def test_clean_install_generates_missing_cert_then_pushes_it(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-r2c-") as td_s:
            td = Path(td_s)
            cert = td / "missing-lan.pem"  # not created: clean install
            proc, out, calls, stdin, _ = self._run(td, {
                "port": 8765,
                "pairingToken": self.TOKEN,
                "lan": {"enabled": False, "token": self.TOKEN,
                        "address": "192.168.77.55",
                        "certPath": str(cert)},
            })
            self.assertEqual(proc.returncode, 0, out)
            self.assertTrue(cert.exists(), "cert not generated")
            self.assertTrue((td / "missing-lan.key").exists(), "key not generated")
            generated = cert.read_text(encoding="ascii")
            self.assertIn("BEGIN CERTIFICATE", generated)
            # the GENERATED public cert bytes were pushed (via stdin)
            self.assertIn("files/lan_cert.pem", calls)
            for line in generated.strip().splitlines():
                self.assertIn(line.strip(), stdin,
                              "generated cert line not pushed")


class InstallDockUninstallWhatIfTests(unittest.TestCase):
    def test_uninstall_whatif_side_effect_free(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-adb-") as td:
            stub = Path(td)
            log = make_stub_adb(stub)
            env = {"PATH": path_with_stub(stub), "STUB_LOG": str(log)}
            proc = run_ps1("Uninstall-Dock.ps1", "-WhatIf", env_extra=env)
            out, err = decode(proc)
            self.assertEqual(proc.returncode, 0, err)
            self.assertIn("reverse --remove tcp:8765", out)
            self.assertIn("uninstall dev.xperia.aidock", out)
            self.assertFalse(log.exists(), "WhatIf invoked adb")


class SerialResolutionTests(unittest.TestCase):
    """-Serial > XINHAN_ADB_SERIAL > the single adb device in state 'device'.

    With 0 or several devices and no serial named the script fails with a
    clear error (how to fix is in the message) BEFORE touching the phone.
    """

    def _run_push(self, devices: tuple[str, ...], *args: str,
                  env_extra: dict | None = None):
        with tempfile.TemporaryDirectory(prefix="xpx-serial-") as td_s:
            td = Path(td_s)
            log = make_stub_adb(td, devices=devices)
            cert = td / "lan.pem"
            cert.write_text(
                "-----BEGIN CERTIFICATE-----\nX\n-----END CERTIFICATE-----\n",
                encoding="ascii")
            env = {"PATH": path_with_stub(td), "STUB_LOG": str(log)}
            if env_extra:
                env.update({k: str(v) for k, v in env_extra.items()})
            proc = run_ps1("Push-DockSettings.ps1", "-CertPath", str(cert),
                           *args, env_extra=env)
            out, err = decode(proc)
            calls = (log.read_text(encoding="utf-8", errors="replace")
                     if log.exists() else "")
            return proc, out + err, calls

    def test_single_attached_device_used_when_no_serial_given(self) -> None:
        proc, out, calls = self._run_push(("TESTSERIAL01",))
        self.assertEqual(proc.returncode, 0, out)
        self.assertIn("-s TESTSERIAL01 shell", calls)

    def test_explicit_serial_beats_the_attached_device(self) -> None:
        proc, out, calls = self._run_push(("TESTSERIAL01",),
                                          "-Serial", "PASSED01")
        self.assertEqual(proc.returncode, 0, out)
        self.assertIn("-s PASSED01 shell", calls)
        self.assertNotIn("-s TESTSERIAL01", calls)

    def test_env_serial_beats_the_attached_device(self) -> None:
        proc, out, calls = self._run_push(
            ("TESTSERIAL01",), env_extra={"XINHAN_ADB_SERIAL": "ENVTEST01"})
        self.assertEqual(proc.returncode, 0, out)
        self.assertIn("-s ENVTEST01 shell", calls)
        self.assertNotIn("-s TESTSERIAL01", calls)

    def test_zero_devices_fail_with_fix_hint_and_touch_nothing(self) -> None:
        proc, out, calls = self._run_push(())
        self.assertNotEqual(proc.returncode, 0, out)
        self.assertIn("XINHAN_ADB_SERIAL", out)
        self.assertIn("-Serial", out)
        self.assertNotIn("run-as", calls, "phone touched without a serial")

    def test_two_devices_fail_with_fix_hint_and_touch_nothing(self) -> None:
        proc, out, calls = self._run_push(("TESTSERIAL01", "TESTSERIAL02"))
        self.assertNotEqual(proc.returncode, 0, out)
        self.assertIn("XINHAN_ADB_SERIAL", out)
        self.assertIn("-Serial", out)
        self.assertNotIn("run-as", calls, "phone touched without a serial")


class HooksInstallTests(unittest.TestCase):
    def setUp(self) -> None:
        self._td = tempfile.mkdtemp(prefix="xpx-fake-home-")
        self.home = Path(self._td)
        self.addCleanup(shutil.rmtree, self._td, ignore_errors=True)
        self.settings_path = write_foreign_settings(self.home)

    def _run(self, script: str, *args: str) -> tuple[int, str, str]:
        proc = run_ps1(script, *args,
                       env_extra={"USERPROFILE": str(self.home),
                                  "HOME": str(self.home)})
        out, err = decode(proc)
        return proc.returncode, out, err

    def test_install_merges_preserves_foreign_and_backs_up(self) -> None:
        code, out, err = self._run("Install-Hooks.ps1")
        self.assertEqual(code, 0, err)
        data = json.loads(self.settings_path.read_text(encoding="utf-8"))
        # foreign top-level keys preserved
        self.assertEqual(data["model"], "opus")
        self.assertEqual(data["permissions"]["allow"], ["Bash"])
        # foreign hook entries preserved
        stop_cmds = [h["command"]
                     for e in data["hooks"]["Stop"]
                     for h in e["hooks"]]
        self.assertIn("echo foreign", stop_cmds)
        session_cmds = [h["command"]
                        for e in data["hooks"]["SessionStart"]
                        for h in e["hooks"]]
        self.assertIn("echo other", session_cmds)
        # exactly one dock entry per managed event
        for event in ("Notification", "Stop", "UserPromptSubmit", "PreToolUse"):
            entries = dock_entries(data, event)
            self.assertEqual(len(entries), 1,
                             f"{event}: {len(entries)} dock entries")
        # backup created
        backups = list(self.settings_path.parent.glob("settings.json.bak-*"))
        self.assertEqual(len(backups), 1, f"backups: {backups}")

    def test_install_rerun_is_idempotent(self) -> None:
        self._run("Install-Hooks.ps1")
        before = self.settings_path.read_bytes()
        backups_before = list(
            self.settings_path.parent.glob("settings.json.bak-*"))
        code, out, err = self._run("Install-Hooks.ps1")
        self.assertEqual(code, 0, err)
        self.assertIn("no changes", out)
        after = self.settings_path.read_bytes()
        self.assertEqual(before, after, "rerun modified settings.json")
        backups_after = list(
            self.settings_path.parent.glob("settings.json.bak-*"))
        self.assertEqual(len(backups_before), len(backups_after),
                         "rerun created an extra backup")
        data = json.loads(after.decode("utf-8"))
        for event in ("Notification", "Stop", "UserPromptSubmit", "PreToolUse"):
            self.assertEqual(len(dock_entries(data, event)), 1,
                             f"{event} not idempotent")

    def test_whatif_install_writes_nothing(self) -> None:
        before = self.settings_path.read_bytes()
        code, out, err = self._run("Install-Hooks.ps1", "-WhatIf")
        self.assertEqual(code, 0, err)
        self.assertEqual(self.settings_path.read_bytes(), before,
                         "WhatIf modified settings.json")
        backups = list(self.settings_path.parent.glob("settings.json.bak-*"))
        self.assertEqual(backups, [], "WhatIf created a backup")
        # plan mentions the events
        self.assertIn("Notification", out)
        self.assertIn("PreToolUse", out)


class HooksUninstallTests(unittest.TestCase):
    def setUp(self) -> None:
        self._td = tempfile.mkdtemp(prefix="xpx-fake-home-")
        self.home = Path(self._td)
        self.addCleanup(shutil.rmtree, self._td, ignore_errors=True)
        self.settings_path = write_foreign_settings(self.home)

    def _run(self, script: str, *args: str) -> tuple[int, str, str]:
        proc = run_ps1(script, *args,
                       env_extra={"USERPROFILE": str(self.home),
                                  "HOME": str(self.home)})
        out, err = decode(proc)
        return proc.returncode, out, err

    def test_uninstall_removes_only_dock_entries_then_safe_rerun(self) -> None:
        code, _, err = self._run("Install-Hooks.ps1")
        self.assertEqual(code, 0, err)
        code, out, err = self._run("Uninstall-Hooks.ps1")
        self.assertEqual(code, 0, err)
        data = json.loads(self.settings_path.read_text(encoding="utf-8"))
        # no dock entries anywhere
        for event, entries in (data.get("hooks") or {}).items():
            self.assertEqual(dock_entries(data, event), [],
                             f"dock entry left under {event}")
        # foreign everything preserved
        self.assertEqual(data["model"], "opus")
        self.assertEqual(data["permissions"]["allow"], ["Bash"])
        stop_cmds = [h["command"]
                     for e in data["hooks"]["Stop"]
                     for h in e["hooks"]]
        self.assertEqual(stop_cmds, ["echo foreign"])
        self.assertIn("SessionStart", data["hooks"])
        # rerun: still exit 0, no further modification
        before = self.settings_path.read_bytes()
        code, out, err = self._run("Uninstall-Hooks.ps1")
        self.assertEqual(code, 0, err)
        self.assertIn("nothing changed", out)
        self.assertEqual(self.settings_path.read_bytes(), before)

    def test_uninstall_never_installed_is_safe(self) -> None:
        # fresh profile, no settings.json at all
        self.settings_path.unlink()
        code, out, err = self._run("Uninstall-Hooks.ps1")
        self.assertEqual(code, 0, err)
        self.assertIn("nothing to uninstall", out)
        self.assertFalse(self.settings_path.exists())


class AutostartTests(unittest.TestCase):
    def setUp(self) -> None:
        self._td = tempfile.mkdtemp(prefix="xpx-startup-")
        self.startup = Path(self._td)
        self.addCleanup(shutil.rmtree, self._td, ignore_errors=True)
        self.entry = self.startup / "XperiaDockAgent.vbs"
        self.env = {"XPX_STARTUP_DIR": str(self.startup)}

    def _run(self, script: str, *args: str) -> tuple[int, str, str]:
        proc = run_ps1(script, *args, env_extra=self.env)
        out, err = decode(proc)
        return proc.returncode, out, err

    def test_install_idempotent_and_uninstall_clean(self) -> None:
        code, out, err = self._run("Install-Autostart.ps1")
        self.assertEqual(code, 0, err)
        self.assertTrue(self.entry.exists())
        content = self.entry.read_text(encoding="utf-8")
        # G21: the real interpreter, not the WindowsApps `py` alias (which
        # cannot read %LOCALAPPDATA%\xperia-dock).
        self.assertIn("Python\\bin\\python.exe", content)
        self.assertIn("-m agent", content)
        self.assertIn(str(REPO), content)
        self.assertIn("WScript.Shell", content)
        # G25.5: hidden run with stdout/stderr appended to the agent logs
        self.assertIn("agent.out.log", content)
        self.assertIn("agent.err.log", content)
        self.assertIn("xperia-dock", content)
        # cmd /c strips the first and last quote when the command starts with
        # a quote, so the emitted command after "cmd /c " must be wrapped in
        # one extra pair of quotes (VBS doubles each quote: 4 = two quotes).
        self.assertIn('sh.Run("cmd /c """"%LOCALAPPDATA%', content)
        self.assertIn('agent.err.log""""", 0, True)', content)

        # idempotent rerun: same content, no churn
        code, out, err = self._run("Install-Autostart.ps1")
        self.assertEqual(code, 0, err)
        self.assertIn("already installed", out)
        self.assertEqual(self.entry.read_text(encoding="utf-8"), content)

        # uninstall removes it
        code, out, err = self._run("Uninstall-Autostart.ps1")
        self.assertEqual(code, 0, err)
        self.assertFalse(self.entry.exists())

        # rerun uninstall on empty dir: safe
        code, out, err = self._run("Uninstall-Autostart.ps1")
        self.assertEqual(code, 0, err)
        self.assertIn("nothing to remove", out)

    def test_whatif_writes_nothing(self) -> None:
        code, out, err = self._run("Install-Autostart.ps1", "-WhatIf")
        self.assertEqual(code, 0, err)
        self.assertIn("-m agent", out)
        self.assertFalse(self.entry.exists(), "WhatIf created the entry")
        code, out, err = self._run("Uninstall-Autostart.ps1", "-WhatIf")
        self.assertEqual(code, 0, err)


class HookAdapterTests(unittest.TestCase):
    def _run_adapter(self, payload: str, port: int,
                     token: str = "test-token",
                     cert: str | None = None) -> subprocess.CompletedProcess:
        env = os.environ.copy()
        env["XPX_HOOK_PORT"] = str(port)
        env["XPX_HOOK_TOKEN"] = token
        if cert is not None:
            env["XPX_HOOK_CERT"] = cert
        return subprocess.run(
            [sys.executable, str(SCRIPTS / "hook_adapter.py")],
            input=payload, capture_output=True, text=True, timeout=30,
            env=env, cwd=str(REPO),
        )

    def _hook_module(self):
        """scripts/hook_adapter.py imported in-process (pin-unit tests)."""
        spec = importlib.util.spec_from_file_location(
            "xpx_hook_adapter", SCRIPTS / "hook_adapter.py")
        assert spec is not None and spec.loader is not None
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod

    def _make_self_signed(self, directory: Path,
                          name: str = "cert") -> tuple[str, str]:
        cert = directory / f"{name}.pem"
        key = directory / f"{name}.key"
        subprocess.run(
            ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
             "-keyout", str(key), "-out", str(cert), "-days", "1",
             "-subj", "/CN=127.0.0.1"],
            check=True, capture_output=True)
        return str(cert), str(key)

    def _serve(self, certfile: str | None = None,
               keyfile: str | None = None) -> tuple[http.server.HTTPServer, dict]:
        captured: dict = {}

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_POST(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length", 0))
                captured["body"] = self.rfile.read(length).decode("utf-8")
                captured["auth"] = self.headers.get("Authorization")
                captured["path"] = self.path
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"ok":true}')

            def log_message(self, *args: object) -> None:
                pass

        server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        if certfile:
            # R4: the agent's loopback listener serves HTTPS with the
            # provisioned self-signed cert.
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(certfile, keyfile)
            server.socket = ctx.wrap_socket(server.socket, server_side=True)

        def _serve() -> None:
            try:
                server.serve_forever()
            except Exception:
                pass  # server_close() wakes select() with an OSError on Windows

        threading.Thread(target=_serve, daemon=True).start()
        self.addCleanup(server.server_close)
        return server, captured

    def test_posts_allowlisted_metadata_only(self) -> None:
        # End-to-end over the pinned-HTTPS path: TLS listener + the pin
        # provisioned via XPX_HOOK_CERT (matching => the bearer goes out).
        with tempfile.TemporaryDirectory(prefix="xpx-hook-e2e-") as td:
            cert, key = self._make_self_signed(Path(td))
            server, captured = self._serve(certfile=cert, keyfile=key)
            port = server.server_address[1]
            payload = json.dumps({
                "hook_event_name": "Stop",
                "session_id": "sess-abc",
                "cwd": "/home/u/projects/MyProj",
                "prompt": "SECRETPROMPT",
                "transcript": "SECRETTRANS",
                "tool_input": {"cmd": "SECRETTOOL"},
                "message": "SECRETMSG",
            })
            proc = self._run_adapter(payload, port, cert=cert)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertIn("body", captured, "no POST received")
            body_text = captured["body"]
            for secret in ("SECRETPROMPT", "SECRETTRANS", "SECRETTOOL", "SECRETMSG"):
                self.assertNotIn(secret, body_text, f"{secret} leaked")
            body = json.loads(body_text)
            self.assertEqual(
                sorted(body.keys()),
                ["eventId", "occurredAt", "project", "providerId",
                 "sessionId", "state"],
            )
            self.assertEqual(body["sessionId"], "sess-abc")
            self.assertEqual(body["project"], "MyProj")
            self.assertEqual(body["state"], "done")
            self.assertEqual(body["providerId"], "claude")
            self.assertEqual(captured["auth"], "Bearer test-token")
            self.assertEqual(captured["path"], "/v1/hooks/claude")

    def test_matching_pin_posts_over_tls_with_bearer(self) -> None:
        # V5: matching pin => the request proceeds over TLS with the bearer
        # (call recorder: exactly one pinned HTTPS attempt, request sent).
        with tempfile.TemporaryDirectory(prefix="xpx-hook-pin-ok-") as td:
            cert, key = self._make_self_signed(Path(td))
            server, captured = self._serve(certfile=cert, keyfile=key)
            port = server.server_address[1]
            ha = self._hook_module()
            attempts: list[str] = []
            sent: list[str] = []
            with self._recording_transport(ha, attempts, sent):
                ha.post({"sessionId": "s"}, port, "test-token",
                        Path(cert).read_text(encoding="ascii"))
            self.assertEqual(attempts, [("127.0.0.1", port)])
            self.assertEqual(sent, ["https"])
            self.assertEqual(captured.get("auth"), "Bearer test-token")

    def test_pin_mismatch_fails_closed_without_bearer_fallback(self) -> None:
        # V5: listener cert does NOT match the pin => the request fails (no
        # unverified TLS accept) and NO fallback attempt with the bearer
        # occurs (fake transport call recorder below).
        with tempfile.TemporaryDirectory(prefix="xpx-hook-pin-bad-") as td:
            served_cert, served_key = self._make_self_signed(Path(td), "served")
            pin_cert, _ = self._make_self_signed(Path(td), "pin")
            server, captured = self._serve(certfile=served_cert,
                                           keyfile=served_key)
            port = server.server_address[1]
            ha = self._hook_module()
            attempts: list[str] = []
            sent: list[str] = []
            with self._recording_transport(ha, attempts, sent):
                with self.assertRaises((ssl.SSLError, OSError, ValueError)):
                    ha.post({"sessionId": "s"}, port, "test-token",
                            Path(pin_cert).read_text(encoding="ascii"))
            self.assertEqual(captured, {}, "impostor saw the request")
            self.assertEqual(attempts, [("127.0.0.1", port)],
                             "exactly one attempt, no plain-HTTP fallback")
            self.assertEqual(sent, [], "the bearer reached a transport")

    def test_plain_http_fallback_with_bearer_is_forbidden(self) -> None:
        # V5: against a plain-HTTP listener the bearer-bearing request must
        # fail closed - the recording listener below would capture the old
        # code's HTTP fallback; it must see NOTHING.
        with tempfile.TemporaryDirectory(prefix="xpx-hook-plain-") as td:
            cert, _ = self._make_self_signed(Path(td))
            server, captured = self._serve()
            port = server.server_address[1]
            ha = self._hook_module()
            attempts: list[str] = []
            sent: list[str] = []
            with self._recording_transport(ha, attempts, sent):
                with self.assertRaises((ssl.SSLError, OSError, ValueError)):
                    ha.post({"sessionId": "s"}, port, "test-token",
                            Path(cert).read_text(encoding="ascii"))
            self.assertEqual(captured, {}, "plain-HTTP listener saw the bearer")
            self.assertEqual(sent, [], "the bearer reached a transport")
            self.assertEqual(attempts, [("127.0.0.1", port)])

    def test_missing_pin_withholds_bearer_entirely(self) -> None:
        ha = self._hook_module()
        attempts: list[str] = []
        sent: list[str] = []
        with self._recording_transport(ha, attempts, sent):
            with self.assertRaises(ValueError):
                ha.post({"sessionId": "s"}, 1, "test-token", None)
        self.assertEqual(attempts, [], "no connection without a pin")
        self.assertEqual(sent, [])

    def _recording_transport(self, ha, attempts: list, sent: list):
        """Fake transport: records every connection attempt (HTTP or HTTPS)
        and every request handed to a socket."""
        real_https = ha.HTTPSConnection
        real_create = socket.create_connection

        class RecHTTPS(real_https):
            def request(self, *args, **kwargs):
                sent.append("https")
                return super().request(*args, **kwargs)

        def rec_create(address, *args, **kwargs):
            attempts.append(tuple(address))
            return real_create(address, *args, **kwargs)

        stack = contextlib.ExitStack()
        stack.enter_context(mock.patch.object(ha, "HTTPSConnection", RecHTTPS))
        stack.enter_context(mock.patch("socket.create_connection", rec_create))
        return stack

    def test_unknown_event_exits_zero_without_post(self) -> None:
        server, captured = self._serve()
        port = server.server_address[1]
        payload = json.dumps({
            "hook_event_name": "SessionStart",
            "session_id": "s1",
            "cwd": "/x/y",
        })
        proc = self._run_adapter(payload, port)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertNotIn("body", captured)

    def test_malformed_input_exits_zero(self) -> None:
        server, captured = self._serve()
        port = server.server_address[1]
        proc = self._run_adapter("this is not json", port)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertNotIn("body", captured)

    def test_agent_down_still_exits_zero(self) -> None:
        # nothing listening on this port
        proc = self._run_adapter(
            json.dumps({"hook_event_name": "Stop", "session_id": "s"}),
            port=1,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)


class LoopbackHttpsFallbackTests(unittest.TestCase):
    """R4: device test scripts try HTTPS first, fall back to HTTP (they run
    against the agent's no-cert plain-HTTP PC-local fallback). V5: the
    bearer-bearing production clients do the OPPOSITE - pinned HTTPS only,
    fail closed (BearerPinnedSourceGuardTests)."""

    def test_device_test_scripts_speak_https_first_with_fallback(self) -> None:
        for name in ("Test-OpenOnPC.py", "Test-EndOnPC.py"):
            src = (SCRIPTS / name).read_text(encoding="utf-8")
            self.assertIn('("https", "http")', src, name)
            self.assertIn("_create_unverified_context", src, name)
            self.assertNotIn('f"http://127.0.0.1', src, name)

    def test_test_dock_loopback_probes_https_first(self) -> None:
        src = (SCRIPTS / "Test-Dock.ps1").read_text(encoding="utf-8")
        self.assertIn("$Uri -replace '^http://', 'https://'", src)
        self.assertIn("[XperiaDockProbe]::RunGet", src)
        self.assertIn("loopback self-talk", src)
        self.assertNotIn("Invoke-WebRequest", src)


class BearerPinnedSourceGuardTests(unittest.TestCase):
    """V5 source regression: bearer-bearing PC clients authenticate the
    listener with the provisioned cert pin and fail closed - never plain
    HTTP with the bearer, never disable-cert-verification."""

    def _src(self, rel: str) -> str:
        return (REPO / rel).read_text(encoding="utf-8")

    def test_python_clients_fail_closed_no_http_bearer_no_unverified(self) -> None:
        for rel in ("scripts/hook_adapter.py", "agent/__main__.py"):
            src = self._src(rel)
            # no disabled/absent certificate verification anywhere
            self.assertNotIn("_create_unverified_context", src, rel)
            self.assertNotIn("CERT_NONE", src, rel)
            self.assertNotIn("_self_talk_ssl_context", src, rel)
            # no plain-HTTP fallback carrying the bearer
            self.assertNotIn('("https", "http")', src, rel)
            self.assertNotIn('f"http://', src, rel)
            self.assertNotIn("urlopen", src, rel)
            # the pin is enforced: exact leaf match against the provisioned
            # cert before the Authorization header leaves the process
            self.assertIn("load_verify_locations", src, rel)
            self.assertIn("PEM_cert_to_DER_cert", src, rel)
            self.assertIn("getpeercert", src, rel)
            self.assertIn("Authorization", src, rel)
            self.assertIn("Bearer", src, rel)
        # the hook adapter builds no URL at all (bare 127.0.0.1 connection)
        self.assertNotIn("http://", self._src("scripts/hook_adapter.py"))

    def test_test_dock_bearer_probes_pin_and_fail_closed(self) -> None:
        src = (SCRIPTS / "Test-Dock.ps1").read_text(encoding="utf-8")
        # a bearer ($Auth / $script:Pairing) is NEVER sent with an empty pin
        self.assertNotIn(", $Auth, '')", src)
        self.assertNotIn("$script:Pairing, '')", src)
        # bearer-bearing probes are pinned against the provisioned cert
        self.assertIn("$Auth, $script:LanPinB64)", src)
        self.assertIn("$script:Pairing, $script:LanPinB64)", src)
        # fail closed when no pin is armed
        self.assertIn("bearer withheld (fail closed)", src)
        # the pin is armed BEFORE the first bearer-bearing probe
        self.assertLess(src.index("Load-LanPin $lanCfg.cert"),
                        src.index('Invoke-Probe "http://127.0.0.1:$Port/v1/snapshot" $script:Pairing'))


RUN_AS_ARG_RE = re.compile(r'shell "(run-as [^"]*)"')
SH_C_BODY_RE = re.compile(r"sh -c '([^']+)'")
WRITE_CMD_RE = re.compile(r"^mkdir -p \S+ && cat > \S+$")


def split_run_as_command(line: str) -> tuple[str, str]:
    """(inner adb argument, sh -c body) from one generated run-as command."""
    m = RUN_AS_ARG_RE.search(line)
    assert m is not None, f"no single quoted run-as argument in: {line!r}"
    inner = m.group(1)
    body_m = SH_C_BODY_RE.search(inner)
    assert body_m is not None, f"no single-quoted sh -c body in: {line!r}"
    return inner, body_m.group(1)


class PushDockSettingsHelperTests(unittest.TestCase):
    """The extracted private-file write helper.

    One correctly quoted remote run-as command per file (single `sh -c`
    argument holding `mkdir ... && cat > ...`), content fed through stdin
    (never on the command line), exit + existence checks without echoing
    contents.
    """

    TOKEN = "UNIQUE_SECRET_TOKEN_XYZ"
    CERT_BODY = "-----BEGIN CERTIFICATE-----\nMIIBfakefixture==\n-----END CERTIFICATE-----\n"

    def _run(self, *args: str, cert_text: str | None = None,
             cert_path: str | None = None):
        with tempfile.TemporaryDirectory(prefix="xpx-push-") as td:
            stub = Path(td)
            log = make_stub_adb(stub)
            stdin_log = stub / "adb_stdin.log"
            if cert_path is None:
                cert = stub / "lan.pem"
                cert.write_text(self.CERT_BODY if cert_text is None else cert_text,
                                encoding="ascii")
                cert_path = str(cert)
            env = {"PATH": path_with_stub(stub), "STUB_LOG": str(log)}
            proc = run_ps1("Push-DockSettings.ps1", "-CertPath", cert_path,
                           *args, env_extra=env)
            out, err = decode(proc)
            calls = (log.read_text(encoding="utf-8", errors="replace")
                     if log.exists() else "")
            stdin = (stdin_log.read_text(encoding="utf-8", errors="replace")
                     if stdin_log.exists() else "")
            return proc, out + err, calls, stdin

    def test_whatif_builds_one_quoted_remote_command_per_file(self) -> None:
        proc, out, calls, _ = self._run("-WhatIf")
        self.assertEqual(proc.returncode, 0, out)
        self.assertEqual(calls, "", "WhatIf invoked adb")
        lines = [ln for ln in out.splitlines() if "run-as" in ln]
        self.assertEqual(len(lines), 2, out)
        for line in lines:
            self.assertEqual(line.count("sh -c"), 1,
                             f"not a single sh -c argument: {line}")
            inner, body = split_run_as_command(line)
            self.assertRegex(body, WRITE_CMD_RE, line)
            self.assertIn(" < ", line, f"content not fed via stdin: {line}")

    def test_run_feeds_content_via_stdin_not_command_line(self) -> None:
        proc, out, calls, stdin = self._run(
            "-Token", self.TOKEN, "-Pin", "4242",
            "-ServerAddress", "192.168.1.50",
        )
        self.assertEqual(proc.returncode, 0, out)
        write_lines = [ln for ln in calls.splitlines() if "cat >" in ln]
        self.assertEqual(len(write_lines), 2, calls)
        for line in write_lines:
            self.assertEqual(line.count("sh -c"), 1,
                             f"not a single sh -c argument: {line}")
            inner, body = split_run_as_command(line)
            self.assertRegex(body, WRITE_CMD_RE, line)
            self.assertTrue(
                inner.startswith("run-as dev.xperia.aidock sh -c '"),
                f"remote command not one quoted run-as argument: {line}")
        # content travels on stdin, never on the command line
        self.assertIn(self.TOKEN, stdin)
        self.assertIn("MIIBfakefixture", stdin)
        self.assertNotIn(self.TOKEN, calls, "token embedded in remote command")
        self.assertNotIn("MIIBfakefixture", calls, "cert bytes on the command line")
        self.assertNotIn(self.TOKEN, out, "token echoed")
        self.assertIn("settings pushed", out)
        self.assertIn("LAN cert pushed", out)

    def test_exit_status_and_existence_checked_without_echoing_contents(self) -> None:
        proc, out, calls, stdin = self._run("-Token", self.TOKEN)
        self.assertEqual(proc.returncode, 0, out)
        probes = [ln for ln in calls.splitlines() if "test -s" in ln]
        self.assertEqual(len(probes), 2, calls)
        for line in probes:
            self.assertEqual(line.count("sh -c"), 1, line)
            inner, body = split_run_as_command(line)
            self.assertIn("test -s", body, line)
            self.assertNotIn(self.TOKEN, line)
        self.assertNotIn("MIIBfakefixture", out)
        helper = (SCRIPTS / "Push-DockSettings.ps1").read_text(encoding="utf-8")
        self.assertIn("test -s", helper)
        self.assertIn("PUSHED", helper)

    def test_missing_cert_warns_and_pushes_settings_only(self) -> None:
        missing = str(Path(tempfile.gettempdir()) / "xpx-no-such-lan.pem")
        proc, out, calls, _ = self._run(cert_path=missing)
        self.assertEqual(proc.returncode, 0, out)
        self.assertIn("LAN cert not found", out)
        self.assertIn("shared_prefs/aidock_settings.xml", calls)
        self.assertNotIn("files/lan_cert.pem", calls)

    def test_save_previous_saves_raw_bytes_never_prints_contents(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-save-") as td:
            save_path = Path(td) / "prev.xml"
            proc, out, calls, _ = self._run("-Token", self.TOKEN,
                                            "-SavePrevious", str(save_path))
            self.assertEqual(proc.returncode, 0, out)
            # raw bytes saved verbatim; only byte counts + exit codes reported
            self.assertIn(b"stub-prev", save_path.read_bytes())
            self.assertNotIn("stub-prev", out, "save echoed the settings contents")
            self.assertRegex(out, r"previous settings saved: \d+ bytes \(exit=0\)")
            self.assertIn("cat shared_prefs/aidock_settings.xml", calls)
            # save-then-write: the normal settings write still ran after
            self.assertIn("settings pushed", out)
            self.assertIn("cat >", calls)

    def test_restore_pushes_saved_raw_bytes_back(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-restore-") as td:
            backup = Path(td) / "prev.xml"
            backup.write_text(
                plausible_settings_xml(token="prev-bytes"), encoding="utf-8")
            proc, out, calls, stdin = self._run("-Restore", str(backup))
            self.assertEqual(proc.returncode, 0, out)
            self.assertIn("settings restored", out)
            self.assertIn("prev-bytes", stdin, "saved bytes not fed back via stdin")
            self.assertIn("cat >", calls)
            self.assertIn("test -s", calls)
            # restore-only mode: no normal write / cert push
            self.assertNotIn("lan_cert.pem", calls)

    def test_restore_refuses_empty_or_missing_backup(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-restore2-") as td:
            empty = Path(td) / "empty.xml"
            empty.write_bytes(b"")
            proc, out, calls, _ = self._run("-Restore", str(empty))
            self.assertEqual(proc.returncode, 1, out)
            self.assertIn("empty", out)
            self.assertNotIn("cat >", calls, "empty backup overwrote phone settings")
            proc, out, calls, _ = self._run("-Restore", str(Path(td) / "nope.xml"))
            self.assertEqual(proc.returncode, 1, out)
            self.assertNotIn("cat >", calls)


class PushDockBackupSafetyTests(unittest.TestCase):
    """R3: backup/restore must be safe - invalid means NO settings change."""

    def _run(self, *args: str, read_mode: str = "ok", read_xml: str | None = None,
             fail_runas: bool = False):
        with tempfile.TemporaryDirectory(prefix="xpx-r3-") as td_s:
            td = Path(td_s)
            # relative *.xml arguments land in the temp dir, never the repo
            args = tuple(str(td / a) if (a.endswith(".xml") and not os.path.isabs(a))
                         else a for a in args)
            stub = make_stub_adb(td, fail_runas=fail_runas,
                                 read_mode=read_mode, read_xml=read_xml)
            cert = td / "lan.pem"
            cert.write_text("stub-cert\n", encoding="ascii")
            stdin_log = td / "adb_stdin.log"
            env = {"PATH": path_with_stub(td), "STUB_LOG": str(stub)}
            proc = run_ps1("Push-DockSettings.ps1", "-CertPath", str(cert),
                           "-Token", "UNIQUE_SECRET_TOKEN_XYZ", *args,
                           env_extra=env)
            out, err = decode(proc)
            calls = (stub.read_text(encoding="utf-8", errors="replace")
                     if stub.exists() else "")
            stdin = (stdin_log.read_text(encoding="utf-8", errors="replace")
                     if stdin_log.exists() else "")
            return proc, out + err, calls, stdin

    def test_backup_failure_means_no_settings_write(self) -> None:
        # stub returns an adb error for the pull
        proc, out, calls, stdin = self._run("-SavePrevious", "prev.xml",
                                            read_mode="error")
        self.assertNotEqual(proc.returncode, 0, out)
        self.assertNotIn("cat >", calls, "write ran despite the failed backup")
        self.assertNotIn("<map", stdin, "settings XML written despite failed backup")
        # stub returns an EMPTY pull
        proc, out, calls, stdin = self._run("-SavePrevious", "prev.xml",
                                            read_mode="empty")
        self.assertNotEqual(proc.returncode, 0, out)
        self.assertNotIn("cat >", calls)
        self.assertNotIn("<map", stdin)

    def test_invalid_backup_content_blocks_save_and_restore(self) -> None:
        # pull content without a server_port entry (spec example: a <map>
        # root is not enough) -> save-then-write refused, nothing written
        proc, out, calls, stdin = self._run(
            "-SavePrevious", "prev.xml",
            read_xml="<map>only a map root here</map>\n")
        self.assertNotEqual(proc.returncode, 0, out)
        self.assertNotIn("cat >", calls)
        self.assertNotIn("server_address", stdin)
        # restore from an implausible backup is REFUSED
        with tempfile.TemporaryDirectory(prefix="xpx-r3bad-") as td:
            bad = Path(td) / "bad.xml"
            bad.write_text("<map>prev-bytes</map>\n", encoding="utf-8")
            proc, out, calls, stdin = self._run("-Restore", str(bad))
            self.assertNotEqual(proc.returncode, 0, out)
            self.assertIn("REFUSED", out)
            self.assertNotIn("cat >", calls, "garbage backup overwrote phone settings")

    def test_restore_failure_retains_backup_file(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-r3keep-") as td_s:
            td = Path(td_s)
            stub = make_stub_adb(td, fail_runas=True)
            backup = td / "prev.xml"
            backup.write_text(plausible_settings_xml(token="prev-bytes"),
                              encoding="utf-8")
            env = {"PATH": path_with_stub(td), "STUB_LOG": str(stub)}
            proc = run_ps1("Push-DockSettings.ps1", "-Restore", str(backup),
                           env_extra=env)
            out, err = decode(proc)
            self.assertNotEqual(proc.returncode, 0, out + err)
            self.assertTrue(backup.exists(), "backup deleted on restore failure")
            self.assertEqual(
                backup.read_text(encoding="utf-8"),
                plausible_settings_xml(token="prev-bytes"),
                "backup modified on restore failure")

    def test_valid_backup_still_save_then_write(self) -> None:
        proc, out, calls, stdin = self._run("-SavePrevious", "prev.xml")
        self.assertEqual(proc.returncode, 0, out)
        self.assertIn("previous settings saved", out)
        self.assertIn("settings pushed", out)
        self.assertIn("cat >", calls)

    # V2: a truncated document containing the substrings '<map' and
    # 'server_port' must NEVER pass validation (save refused / restore
    # refused), and a failed backup run must leave nothing restorable.
    TRUNCATED = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
        "<map>\n"
        '    <int name="server_port" value="8765" />\n'
        '    <string name="token">par'
    )  # no closing tags - the old substring check passed this

    def test_truncated_backup_substrings_rejected_for_save_and_restore(self) -> None:
        # save: the pull returns a truncated document -> refused, no write
        proc, out, calls, stdin = self._run("-SavePrevious", "prev.xml",
                                            read_xml=self.TRUNCATED)
        self.assertNotEqual(proc.returncode, 0, out)
        self.assertNotIn("cat >", calls, "write ran on a truncated backup")
        self.assertNotIn("<map", stdin, "settings written on a truncated backup")
        # restore: a truncated backup on disk is REFUSED (phone untouched)
        with tempfile.TemporaryDirectory(prefix="xpx-v2trunc-") as td:
            bad = Path(td) / "trunc.xml"
            bad.write_text(self.TRUNCATED, encoding="utf-8")
            proc, out, calls, stdin = self._run("-Restore", str(bad))
            self.assertNotEqual(proc.returncode, 0, out)
            self.assertIn("REFUSED", out)
            self.assertNotIn("cat >", calls,
                             "truncated backup overwrote phone settings")

    def test_failed_backup_pull_leaves_no_restorable_file(self) -> None:
        # adb writes partial output (the truncated document) and then fails:
        # the partial must NOT be left at the backup path - neither the
        # helper nor a harness finally block may ever see it as restorable.
        with tempfile.TemporaryDirectory(prefix="xpx-v2part-") as td_s:
            td = Path(td_s)
            stub = make_stub_adb(td, read_mode="partial", read_xml=self.TRUNCATED)
            cert = td / "lan.pem"
            cert.write_text("stub-cert\n", encoding="ascii")
            save_path = td / "prev.xml"
            env = {"PATH": path_with_stub(td), "STUB_LOG": str(stub)}
            proc = run_ps1("Push-DockSettings.ps1", "-CertPath", str(cert),
                           "-Token", "UNIQUE_SECRET_TOKEN_XYZ",
                           "-SavePrevious", str(save_path), env_extra=env)
            out, err = decode(proc)
            self.assertNotEqual(proc.returncode, 0, out + err)
            self.assertFalse(save_path.exists(),
                             "partial backup left at the save path (restorable-looking)")
            self.assertFalse(Path(str(save_path) + ".part").exists(),
                             "partial backup fragment left behind")
            calls = stub.read_text(encoding="utf-8", errors="replace")
            self.assertNotIn("cat >", calls, "write ran despite the failed backup")

    def test_failed_read_followed_by_available_write_never_writes(self) -> None:
        # V4: a FAILED read (file confirmed present by the probe, then the
        # adb read errors) must abort the push - the subsequent write is
        # available and would succeed, but must NEVER run: the phone's
        # maintenance PIN and project pins must survive instead of being
        # replaced by fresh defaults.
        proc, out, calls, stdin = self._run(read_mode="failread")
        self.assertNotEqual(proc.returncode, 0, out)
        self.assertIn("read FAILED", out)
        self.assertNotIn("cat >", calls,
                         "write ran despite the failed preferences read")
        self.assertNotIn("PUSHED", calls, "a push probe ran after the failed read")
        self.assertNotIn("<map", stdin, "settings XML written despite failed read")


class PushDockMergeTests(unittest.TestCase):
    """R5: the normal settings push MERGES - only connection fields change."""

    SEEDED_EXTRA = (
        '    <set name="pinned_projects">\n'
        "        <string>BedTimeStories</string>\n"
        "    </set>\n"
        '    <boolean name="sound_on" value="false" />\n'
        '    <boolean name="night_dim_enabled" value="true" />\n'
        '    <string name="night_dim_start">23:00</string>\n'
        '    <string name="night_dim_end">07:00</string>\n'
        '    <float name="night_dim_level" value="0.3" />\n'
        '    <string name="unknown_future_key">keep-me</string>\n'
    )
    SEEDED = plausible_settings_xml(token="OLD-TOKEN-VALUE", address="10.0.0.2",
                                    port=8765, pin="4242", extra=SEEDED_EXTRA)

    @staticmethod
    def _expected(seeded: str, *, address: str, port: int, token: str,
                  pin: str | None = None) -> str:
        out = re.sub(r'<string name="server_address">[^<]*</string>',
                     f'<string name="server_address">{address}</string>',
                     seeded, count=1)
        out = re.sub(r'<int name="server_port"[^>]*/>',
                     f'<int name="server_port" value="{port}" />',
                     out, count=1)
        out = re.sub(r'<string name="token">[^<]*</string>',
                     f'<string name="token">{token}</string>', out, count=1)
        if pin is not None:
            out = re.sub(r'<string name="exit_pin">[^<]*</string>',
                         f'<string name="exit_pin">{pin}</string>', out, count=1)
        return out

    @staticmethod
    def _written_xml(stdin: str) -> str:
        end = stdin.index("</map>") + len("</map>")
        return stdin[:end].replace("\r\n", "\n")

    def _run(self, *args: str):
        with tempfile.TemporaryDirectory(prefix="xpx-r5-") as td_s:
            td = Path(td_s)
            stub = make_stub_adb(td, read_xml=self.SEEDED)
            cert = td / "lan.pem"
            cert.write_text("stub-cert\n", encoding="ascii")
            stdin_log = td / "adb_stdin.log"
            env = {"PATH": path_with_stub(td), "STUB_LOG": str(stub)}
            proc = run_ps1("Push-DockSettings.ps1", "-CertPath", str(cert),
                           "-ServerAddress", "192.168.55.55", "-Port", "9999",
                           "-Token", "NEW-TOKEN-VALUE-0123456789abcdef",
                           *args, env_extra=env)
            out, err = decode(proc)
            stdin = (stdin_log.read_text(encoding="utf-8", errors="replace")
                     if stdin_log.exists() else "")
            return proc, out + err, stdin

    def test_without_pin_preserves_everything_but_connection_fields(self) -> None:
        proc, out, stdin = self._run()  # NO -Pin
        self.assertEqual(proc.returncode, 0, out)
        written = self._written_xml(stdin)
        expected = self._expected(
            self.SEEDED, address="192.168.55.55", port=9999,
            token="NEW-TOKEN-VALUE-0123456789abcdef")
        self.assertEqual(written, expected.replace("\r\n", "\n").rstrip("\n"),
                         "merge changed more than the connection fields")
        # explicit spot checks (readability of the failure message)
        self.assertIn("pinned_projects", written)
        self.assertIn("BedTimeStories", written)
        self.assertIn('name="exit_pin">4242<', written)  # custom pin survives
        self.assertIn("night_dim_start", written)
        self.assertIn("keep-me", written)

    def test_with_pin_only_exit_pin_changes(self) -> None:
        proc, out, stdin = self._run("-Pin", "9876")
        self.assertEqual(proc.returncode, 0, out)
        written = self._written_xml(stdin)
        expected = self._expected(
            self.SEEDED, address="192.168.55.55", port=9999,
            token="NEW-TOKEN-VALUE-0123456789abcdef", pin="9876")
        self.assertEqual(written, expected.replace("\r\n", "\n").rstrip("\n"),
                         "merge changed more than connection fields + exit_pin")
        self.assertIn('name="exit_pin">9876<', written)
        self.assertIn("BedTimeStories", written)

    def test_no_existing_settings_fresh_defaults_with_1234(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-r5fresh-") as td_s:
            td = Path(td_s)
            stub = make_stub_adb(td, read_mode="error")  # phone has no file
            cert = td / "lan.pem"
            cert.write_text("stub-cert\n", encoding="ascii")
            stdin_log = td / "adb_stdin.log"
            env = {"PATH": path_with_stub(td), "STUB_LOG": str(stub)}
            proc = run_ps1("Push-DockSettings.ps1", "-CertPath", str(cert),
                           "-ServerAddress", "192.168.55.55", "-Port", "9999",
                           "-Token", "NEW-TOKEN-VALUE-0123456789abcdef",
                           env_extra=env)
            out, err = decode(proc)
            self.assertEqual(proc.returncode, 0, out + err)
            stdin = stdin_log.read_text(encoding="utf-8", errors="replace")
            self.assertIn('name="exit_pin">1234<', stdin)
            self.assertIn("192.168.55.55", stdin)

    # V4: a valid preferences map WITHOUT connection fields must be MERGED,
    # never replaced by fresh defaults.
    NO_CONN = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
        "<map>\n"
        '    <string name="exit_pin">4242</string>\n'
        '    <set name="pinned_projects">\n'
        "        <string>BedTimeStories</string>\n"
        "    </set>\n"
        '    <string name="unknown_future_key">keep-me</string>\n'
        "</map>\n"
    )

    def test_map_without_connection_fields_is_merged_not_replaced(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-v4merge-") as td_s:
            td = Path(td_s)
            stub = make_stub_adb(td, read_xml=self.NO_CONN)
            cert = td / "lan.pem"
            cert.write_text("stub-cert\n", encoding="ascii")
            stdin_log = td / "adb_stdin.log"
            env = {"PATH": path_with_stub(td), "STUB_LOG": str(stub)}
            proc = run_ps1("Push-DockSettings.ps1", "-CertPath", str(cert),
                           "-ServerAddress", "192.168.55.55", "-Port", "9999",
                           "-Token", "NEW-TOKEN-VALUE-0123456789abcdef",
                           env_extra=env)
            out, err = decode(proc)
            self.assertEqual(proc.returncode, 0, out + err)
            stdin = stdin_log.read_text(encoding="utf-8", errors="replace")
            written = self._written_xml(stdin)
            # existing map merged: pins / project pins / unknown keys survive
            self.assertIn('name="exit_pin">4242<', written,
                          "maintenance PIN lost (fresh defaults used)")
            self.assertNotIn('name="exit_pin">1234<', written,
                             "map without connection fields replaced by defaults")
            self.assertIn("BedTimeStories", written)
            self.assertIn("keep-me", written)
            self.assertEqual(written.count("exit_pin"), 1)
            # connection fields added by the merge
            self.assertIn('name="server_address">192.168.55.55<', written)
            self.assertIn('name="server_port" value="9999"', written)
            self.assertIn("NEW-TOKEN-VALUE-0123456789abcdef", written)


class EnableWifiPushFailureTests(unittest.TestCase):
    """R5: a failed provisioning push fails Enable-Wifi.ps1 (no warn-and-go)."""

    def test_enable_wifi_exits_nonzero_when_push_fails(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-r5ew-") as td_s:
            td = Path(td_s)
            stub = make_stub_adb(td, fail_runas=True)
            cfg_path = td / "config.json"
            cfg_path.write_text(json.dumps({
                "port": 8765,
                "pairingToken": "z" * 43,
                "lan": {"enabled": False, "token": "z" * 43},
            }), encoding="utf-8")
            proc = run_ps1("Enable-Wifi.ps1", "-Adb", str(td / "adb.cmd"),
                           "-Serial", "TESTSERIAL01",
                           env_extra={"PATH": path_with_stub(td),
                                      "XPX_CONFIG": str(cfg_path)})
            out, err = decode(proc)
            self.assertNotEqual(proc.returncode, 0, out + err)
            self.assertIn("phone provisioning FAILED", out + err)


class InstallDockHelperDelegationTests(unittest.TestCase):
    """Install-Dock.ps1 delegates BOTH private-file writes to the helper."""

    def test_install_calls_helper_for_both_private_files(self) -> None:
        install = (SCRIPTS / "Install-Dock.ps1").read_text(encoding="utf-8")
        helper = (SCRIPTS / "Push-DockSettings.ps1").read_text(encoding="utf-8")
        self.assertIn("Push-DockSettings.ps1", install)
        self.assertIn("-Token", install)
        self.assertIn("-CertPath", install)
        # no private-file writes left inline in the installer
        self.assertNotIn("cat >", install)
        self.assertNotIn("run-as dev.xperia.aidock sh -c", install)
        self.assertNotIn("shared_prefs/aidock_settings.xml", install)
        self.assertNotIn("files/lan_cert.pem", install)
        # both private files are written by the helper
        self.assertIn("shared_prefs/aidock_settings.xml", helper)
        self.assertIn("files/lan_cert.pem", helper)

    def test_stubbed_run_pushes_both_private_files_via_helper(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-adb-") as td:
            stub = Path(td)
            log = make_stub_adb(stub)
            cert = stub / "lan.pem"
            cert.write_text(
                "-----BEGIN CERTIFICATE-----\nMIIBfakefixture==\n"
                "-----END CERTIFICATE-----\n", encoding="ascii")
            env = {"PATH": path_with_stub(stub), "STUB_LOG": str(log)}
            proc = run_ps1("Install-Dock.ps1", "-SkipBuild",
                           "-CertPath", str(cert),
                           "-Token", "UNIQUE_SECRET_TOKEN_XYZ",
                           env_extra=env)
            out, err = decode(proc)
            self.assertEqual(proc.returncode, 0, err)
            calls = log.read_text(encoding="utf-8", errors="replace")
            self.assertIn("shared_prefs/aidock_settings.xml", calls)
            self.assertIn("files/lan_cert.pem", calls)
            self.assertNotIn("UNIQUE_SECRET_TOKEN_XYZ", calls)


class TestDockHarnessTests(unittest.TestCase):
    """Test-Dock.ps1: no token-printing Python subprocess, failure gates."""

    GATE_PHRASES = ("missing capture", "no matching event", "reverse recovery",
                    "nan jank", "zero rendered frames")

    def _src(self) -> str:
        return (SCRIPTS / "Test-Dock.ps1").read_text(encoding="utf-8")

    def test_no_token_printing_python_subprocess(self) -> None:
        src = self._src()
        self.assertNotIn("print(load_config", src)
        self.assertNotIn("py -c", src)
        self.assertNotIn("python -c", src)
        self.assertNotRegex(src, r"print\(.*[Tt]oken")

    def test_failure_gates_present(self) -> None:
        src = self._src()
        for phrase in self.GATE_PHRASES:
            self.assertIn(phrase, src, f"missing gate: {phrase}")

    def test_exercises_shared_private_file_helper(self) -> None:
        self.assertIn("Push-DockSettings.ps1", self._src())

    def test_am_start_w_and_status_parse(self) -> None:
        src = self._src()
        self.assertIn("'am', 'start', '-W'", src)
        self.assertIn("Status:", src)
        self.assertIn("Complete", src)

    def test_binary_safe_screencap_stream(self) -> None:
        src = self._src()
        self.assertIn("exec-out screencap -p", src)
        self.assertIn("cmd /c", src)

    def test_reverse_recovery_is_serial_targeted_and_reads_agent_log(self) -> None:
        src = self._src()
        self.assertIn("'-s', $Serial, 'reconnect'", src)
        self.assertIn("adb reverse tcp:", src)
        self.assertIn("reverse', '--list'", src)

    def test_harness_stops_only_processes_it_started(self) -> None:
        src = self._src()
        self.assertIn("Stop-OwnAgents", src)
        self.assertIn("ownedPids", src)
        self.assertNotIn("Remove-Item $lockFile", src)

    def test_g251_settings_saved_restored_and_end_state_hash_checked(self) -> None:
        src = self._src()
        # save-then-write, restore in finally (even on failure or Ctrl+C)
        self.assertIn("-SavePrevious", src)
        self.assertIn("-Restore", src)
        self.assertIn("finally", src)
        # end-state check prints the port and the SHA256 verdict only
        self.assertIn("phone ends on port 8765, token matches config (sha256 ok)", src)
        self.assertIn("SHA256", src)

    def test_r3_backup_safety_restore_verification_and_retention(self) -> None:
        src = self._src()
        # R3.1: a failed/invalid backup means no settings change + hard fail
        self.assertIn("no test settings written", src)
        self.assertIn("invalid backup refused; phone untouched", src)
        # R3.3: the RUNNING app reloads (force-stop + relaunch) and must
        # reconnect to the production agent - a fresh request line in the
        # agent log after the relaunch, not just the XML on disk
        self.assertIn("'am', 'force-stop', 'dev.xperia.aidock'", src)
        self.assertIn("'am', 'start', '-W', '-c', 'HOME'", src)
        self.assertIn("Confirm-AppReloadAndReconnect", src)
        self.assertIn("agent.err.log", src)
        self.assertIn("agent.out.log", src)
        self.assertIn("/v1/(snapshot|events)", src)
        self.assertIn("LOCALAPPDATA", src)
        # R3.2: a restore failure is a hard FAIL and the backup is RETAINED
        self.assertIn("backup RETAINED at", src)
        self.assertIn("restore FAILED", src)
        # the backup is deleted ONLY inside the verified-restore branch
        self.assertEqual(src.count("Remove-Item -LiteralPath $backupPath"), 1, src)
        self.assertGreater(src.index("Remove-Item -LiteralPath $backupPath"),
                           src.index("restore verified"),
                           "backup deleted outside the verified-restore branch")

    def test_finally_classifies_backup_by_complete_parse_not_substrings(self) -> None:
        # V2: the finally block must parse the COMPLETE XML and validate the
        # expected settings - the old '<map' + 'server_port' substring pair
        # classified a truncated/partial file as restorable.
        src = self._src()
        self.assertNotIn("$backupText -match '<map'", src)
        self.assertNotIn("$backupText -match 'server_port'", src)
        self.assertIn("Test-RestorableSettingsXml", src)
        self.assertIn("[xml]$Text", src, "no complete XML parse in the harness")


class TestDockBackupRetentionTests(unittest.TestCase):
    """V3: outstanding backups survive across runs; deletion only when the
    restored settings AND the production-listener reconnect are verified,
    after the final port + pairing check."""

    def _src(self) -> str:
        return (SCRIPTS / "Test-Dock.ps1").read_text(encoding="utf-8")

    def _confirm_fn(self) -> str:
        src = self._src()
        start = src.index("function Confirm-AppReloadAndReconnect")
        end = src.index("Test-RestorableSettingsXml")
        return src[start:end]

    def test_outstanding_backup_survives_into_the_next_run(self) -> None:
        # (i) a run that leaves a backup then fails/retries must not see it
        # erased at the next harness invocation
        src = self._src()
        self.assertNotIn("Remove-Item -LiteralPath $settingsBackup", src,
                         "startup deletes the fixed backup path")
        self.assertIn("outstanding settings backup preserved across runs", src)
        # the new save is skipped while a backup is outstanding - a save
        # would overwrite the production copy with the phone's current state
        self.assertIn("if (-not $outstandingBackup) { $pushArgs += @('-SavePrevious', $settingsBackup) }",
                      src)

    def test_cleanup_without_production_reconnect_keeps_backup(self) -> None:
        # (ii) a 200 from the harness-owned agent must NOT count as a
        # production reconnect, and without a verified one the backup stays
        src = self._src()
        fn = self._confirm_fn()
        self.assertIn("LOCALAPPDATA", fn)
        self.assertIn("agent.err.log", fn)
        self.assertIn("agent.out.log", fn)
        self.assertNotIn("realAgent", fn,
                         "harness-owned agent logs consulted as production evidence")
        self.assertIn("/v1/(snapshot|events)", fn)
        # deletion is gated on the production-reconnect verdict
        del_idx = src.index("Remove-Item -LiteralPath $backupPath")
        branch = src[max(0, del_idx - 600):del_idx + 300]
        self.assertIn("$prodReconnected", branch,
                      "deletion not gated on the production reconnect")
        self.assertIn("$restoreVerified", branch,
                      "deletion not gated on the restored-settings verdict")

    def test_backup_deleted_only_in_verified_branch_after_port_pairing(self) -> None:
        # (iii) delete happens only in the verified branch, after the final
        # port and pairing check - never before
        src = self._src()
        del_idx = src.index("Remove-Item -LiteralPath $backupPath")
        self.assertGreater(del_idx, src.index("phone end state (G25)"),
                           "backup deleted before the final port/pairing check")
        self.assertGreater(del_idx, src.index("$portOk = "),
                           "backup deleted before the port verdict exists")
        # the retained path stays for the unverified case
        self.assertIn("it survives into the next run", src)


ECHO_LEAK_RE = re.compile(
    r"Write-(?:Host|Output|Warning|Error|Verbose|Information)\b[^\n]*"
    r"(?:\$[Tt]oken|\$[Pp]in\b|\$Pairing|\$LanAuth|\$script:Pairing)")


class PushDockLanguageTests(unittest.TestCase):
    """-Language alone changes only the `language` key (like -KeepScreenOn)."""

    SEEDED = PushDockMergeTests.SEEDED

    def _run(self, *args: str):
        with tempfile.TemporaryDirectory(prefix="xpx-lang-") as td_s:
            td = Path(td_s)
            stub = make_stub_adb(td, read_xml=self.SEEDED)
            cert = td / "lan.pem"
            cert.write_text("stub-cert\n", encoding="ascii")
            stdin_log = td / "adb_stdin.log"
            env = {"PATH": path_with_stub(td), "STUB_LOG": str(stub)}
            proc = run_ps1("Push-DockSettings.ps1", "-CertPath", str(cert),
                           *args, env_extra=env)
            out, err = decode(proc)
            stdin = (stdin_log.read_text(encoding="utf-8", errors="replace")
                     if stdin_log.exists() else "")
            return proc, out + err, stdin

    def test_language_only_adds_the_key_and_keeps_the_rest(self) -> None:
        proc, out, stdin = self._run("-Language", "vi")
        self.assertEqual(proc.returncode, 0, out)
        written = PushDockMergeTests._written_xml(stdin)
        self.assertIn('<string name="language">vi</string>', written)
        without = written.replace('<string name="language">vi</string>\n', "")
        self.assertEqual(without, self.SEEDED.replace("\r\n", "\n").rstrip("\n"),
                         "language-only push changed more than the language key")
        self.assertIn("LAN cert left unchanged", out)
        self.assertNotIn("stub-cert", stdin)

    def test_language_rejects_unknown_values(self) -> None:
        proc, out, stdin = self._run("-Language", "fr")
        self.assertNotEqual(proc.returncode, 0, out)
        self.assertNotIn("<map", stdin)


class ScriptSecretHygieneTests(unittest.TestCase):
    def test_no_script_echoes_a_token_or_credential_variable(self) -> None:
        for name in ("Install-Dock.ps1", "Push-DockSettings.ps1",
                     "Test-Dock.ps1", "Enable-Wifi.ps1"):
            src = (SCRIPTS / name).read_text(encoding="utf-8")
            m = ECHO_LEAK_RE.search(src)
            self.assertIsNone(m, f"{name} echoes a credential variable: "
                                 f"{m.group(0) if m else ''}")


class EnableWifiStaticChecks(unittest.TestCase):
    """Enable-Wifi.ps1 (G24): shared-token rule, cert reuse, firewall safety."""

    def _src(self) -> str:
        return (SCRIPTS / "Enable-Wifi.ps1").read_text(encoding="utf-8")

    def test_whatif_and_configonly_switches(self) -> None:
        src = self._src()
        self.assertIn("[switch]$WhatIf", src)
        self.assertIn("[switch]$ConfigOnly", src)

    def test_header_documents_one_shared_secret(self) -> None:
        src = self._src()
        self.assertIn("one shared secret", src.lower())
        self.assertIn("pairingToken", src)
        self.assertIn("lan.token", src)
        self.assertIn("NEVER", src)  # tokens never printed (lengths only)
        self.assertIn("preserved", src.lower())  # phone already holds it

    def test_cert_via_agent_ensure_lan_certs_not_handrolled(self) -> None:
        src = self._src()
        self.assertIn("py -c", src)
        self.assertIn("agent.server", src)
        self.assertIn("ensure_lan_certs", src)
        # no hand-rolled cert generation
        self.assertNotIn("openssl", src)
        self.assertNotIn("-x509", src)

    def test_provisions_phone_via_push_dock_settings(self) -> None:
        src = self._src()
        self.assertIn("Push-DockSettings.ps1", src)
        for flag in ("-ServerAddress", "-Port", "-Token", "-CertPath"):
            self.assertIn(flag, src)

    def test_lan_ip_is_detected_never_hardcoded(self) -> None:
        src = self._src()
        self.assertIn("Get-LanIPv4", src)
        self.assertIn("8.8.8.8", src)  # UDP-socket trick
        self.assertIn("Get-NetIPAddress", src)  # fallback
        self.assertNotIn("192.168.1.50", src)

    def test_firewall_rule_detected_and_skipped(self) -> None:
        src = self._src()
        self.assertIn("Get-NetFirewallRule", src)
        self.assertIn("XiNhan agent (Wi-Fi, TCP 8765)", src)
        self.assertIn("firewall rule already present — skipping", src)
        # the pre-rename rule is cleaned up on upgrades (no stale duplicate)
        self.assertIn("Remove-NetFirewallRule", src)
        self.assertIn("LegacyRuleName", src)

    def test_firewall_rule_printed_but_never_executed(self) -> None:
        src = self._src()
        self.assertIn("New-NetFirewallRule", src)
        # never a bare invocation (no code line may start with the cmdlet)
        self.assertNotRegex(src, r"(?m)^\s*New-NetFirewallRule\b")
        # the exact command is built as a string and printed
        self.assertRegex(src, r"\$fwCmd\s*=\s*\"New-NetFirewallRule ")
        self.assertIn('Write-Host "  $fwCmd"', src)
        for part in ("-Direction Inbound", "-Protocol TCP", "-LocalPort 8765",
                     "-Profile Private", "-RemoteAddress LocalSubnet"):
            self.assertIn(part, src)


class InstallDockConfigStepTests(unittest.TestCase):
    """Install-Dock.ps1 reuses Enable-Wifi.ps1 -ConfigOnly (no duplication)."""

    def test_install_delegates_config_to_enable_wifi(self) -> None:
        install = (SCRIPTS / "Install-Dock.ps1").read_text(encoding="utf-8")
        self.assertIn("Enable-Wifi.ps1", install)
        self.assertIn("-ConfigOnly", install)
        # the config logic itself must not be duplicated here
        self.assertNotIn("ConvertTo-Json", install)
        self.assertNotIn("Add-Member", install)
        self.assertNotIn("config.example.json", install)


class EnableWifiConfigStepTests(unittest.TestCase):
    """Enable-Wifi.ps1 -ConfigOnly: real runs, isolated via XPX_CONFIG.

    Provisioning config only - no device, no adb, no network listener.
    """

    def _run(self, config_path: Path, *args: str) -> tuple[int, str]:
        proc = run_ps1("Enable-Wifi.ps1", "-ConfigOnly", *args,
                       env_extra={"XPX_CONFIG": str(config_path)})
        out, err = decode(proc)
        return proc.returncode, out + err

    def test_creates_from_example_and_generates_shared_token(self) -> None:
        example = json.loads(
            (REPO / "config.example.json").read_text(encoding="utf-8"))
        with tempfile.TemporaryDirectory(prefix="xpx-cfg-") as td:
            cfg_path = Path(td) / "config.json"
            code, out = self._run(cfg_path)
            self.assertEqual(code, 0, out)
            self.assertTrue(cfg_path.exists(), "config.json not created")
            cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
            # the example's placeholder is NOT usable: a fresh token is
            # generated and shared on BOTH listeners (one shared secret)
            shared = cfg["pairingToken"]
            self.assertEqual(cfg["lan"]["token"], shared)
            self.assertIs(cfg["lan"]["enabled"], True)
            self.assertNotEqual(shared, example["pairingToken"])
            self.assertFalse(shared.startswith("REPLACE_"))
            self.assertRegex(shared, r"^[A-Za-z0-9_-]+$")  # URL-safe
            self.assertGreaterEqual(len(shared), 32)
            # never printed - lengths only
            self.assertNotIn(example["pairingToken"], out)
            self.assertNotIn(shared, out)

    def test_replace_prefixed_pairing_token_is_rotated(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-cfg-") as td:
            cfg_path = Path(td) / "config.json"
            cfg_path.write_text(json.dumps({
                "port": 8765,
                "pairingToken": "REPLACE_WITH_PAIRING_TOKEN",
                "lan": {"enabled": False, "token": "REPLACE_WITH_LAN_TOKEN"},
            }), encoding="utf-8")
            code, out = self._run(cfg_path)
            self.assertEqual(code, 0, out)
            cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
            shared = cfg["pairingToken"]
            self.assertEqual(cfg["lan"]["token"], shared)
            self.assertFalse(shared.startswith("REPLACE_"))
            self.assertGreaterEqual(len(shared), 32)
            self.assertNotIn("REPLACE_WITH_PAIRING_TOKEN", shared)
            self.assertNotIn("REPLACE_WITH_PAIRING_TOKEN", out)
            self.assertNotIn(shared, out)

    def test_preserves_existing_pairing_token_into_both_keys(self) -> None:
        # R8: a VALID token (>= 32 chars, not a placeholder) is preserved
        # byte-identical - the phone already holds it.
        valid = "PRESERVE_ME_EXACTLY_0123456789abcdefghijklm"  # 43 chars
        self.assertEqual(len(valid), 43)
        with tempfile.TemporaryDirectory(prefix="xpx-cfg-") as td:
            cfg_path = Path(td) / "config.json"
            cfg_path.write_text(json.dumps({
                "port": 8765,
                "pairingToken": valid,
                "lan": {"enabled": False, "token": "DIFFERENT_OLD_VALUE"},
            }), encoding="utf-8")
            code, out = self._run(cfg_path)
            self.assertEqual(code, 0, out)
            cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
            self.assertEqual(cfg["pairingToken"], valid)  # byte-identical
            self.assertEqual(cfg["lan"]["token"], valid)
            self.assertIs(cfg["lan"]["enabled"], True)
            self.assertNotIn(valid, out)

    def test_short_token_is_rotated_like_the_listener(self) -> None:
        # R8: the listener (token_problem) rejects trimmed length < 32 as
        # "short" - Enable-Wifi must rotate it instead of preserving it.
        short = "SHORT-10ch"
        self.assertEqual(len(short), 10)
        with tempfile.TemporaryDirectory(prefix="xpx-cfg-") as td:
            cfg_path = Path(td) / "config.json"
            cfg_path.write_text(json.dumps({
                "port": 8765,
                "pairingToken": short,
                "lan": {"enabled": False, "token": short},
            }), encoding="utf-8")
            code, out = self._run(cfg_path)
            self.assertEqual(code, 0, out)
            cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
            shared = cfg["pairingToken"]
            self.assertEqual(cfg["lan"]["token"], shared)
            self.assertNotEqual(shared, short, "short token preserved")
            self.assertFalse(shared.startswith("REPLACE_"))
            self.assertRegex(shared, r"^[A-Za-z0-9_-]+$")  # URL-safe
            self.assertGreaterEqual(len(shared), 32)
            self.assertNotIn(short, out)  # never printed
            self.assertNotIn(shared, out)

    def test_whitespace_short_token_is_rotated(self) -> None:
        # the rule trims first: "  abc  " is short after trimming
        with tempfile.TemporaryDirectory(prefix="xpx-cfg-") as td:
            cfg_path = Path(td) / "config.json"
            cfg_path.write_text(json.dumps({
                "port": 8765,
                "pairingToken": "  abc  ",
                "lan": {"enabled": False, "token": ""},
            }), encoding="utf-8")
            code, out = self._run(cfg_path)
            self.assertEqual(code, 0, out)
            cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
            self.assertGreaterEqual(len(cfg["pairingToken"]), 32)
            self.assertEqual(cfg["lan"]["token"], cfg["pairingToken"])

    def test_empty_pairing_token_generates_shared_urlsafe_token(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-cfg-") as td:
            cfg_path = Path(td) / "config.json"
            cfg_path.write_text(json.dumps({
                "port": 8765,
                "pairingToken": "",
                "lan": {"enabled": False, "token": ""},
            }), encoding="utf-8")
            code, out = self._run(cfg_path)
            self.assertEqual(code, 0, out)
            cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
            shared = cfg["pairingToken"]
            self.assertTrue(shared, "no token generated")
            self.assertEqual(cfg["lan"]["token"], shared)
            self.assertRegex(shared, r"^[A-Za-z0-9_-]+$")  # URL-safe
            self.assertGreaterEqual(len(shared), 32)
            self.assertNotIn(shared, out)  # never printed

    def test_rerun_is_idempotent(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-cfg-") as td:
            cfg_path = Path(td) / "config.json"
            code, out = self._run(cfg_path)
            self.assertEqual(code, 0, out)
            first = cfg_path.read_bytes()
            code, out = self._run(cfg_path)
            self.assertEqual(code, 0, out)
            self.assertEqual(first, cfg_path.read_bytes(), "rerun rewrote config")

    def test_whatif_touches_nothing(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-cfg-") as td:
            cfg_path = Path(td) / "config.json"
            proc = run_ps1("Enable-Wifi.ps1", "-WhatIf",
                           env_extra={"XPX_CONFIG": str(cfg_path)})
            out, err = decode(proc)
            self.assertEqual(proc.returncode, 0, out + err)
            self.assertIn("Enable-Wifi plan", out)
            self.assertFalse(cfg_path.exists(), "WhatIf created config.json")


if __name__ == "__main__":
    unittest.main()
