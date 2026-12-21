"""Self-signed certificate helpers for the pinned-TLS listeners."""

from __future__ import annotations

import os
import shutil
import ssl
import subprocess
from http.server import ThreadingHTTPServer
from pathlib import Path

from agent.config import REPO_ROOT


def resolve_cert_paths(cert_path: str) -> tuple[Path, Path]:
    p = Path(os.path.expandvars(os.path.expanduser(str(cert_path))))
    if not p.is_absolute():
        p = REPO_ROOT / p
    key = p.with_suffix(".key") if p.suffix else Path(str(p) + ".key")
    return p, key


def ensure_lan_certs(cert_path: str) -> tuple[Path, Path] | str:
    """(cert, key) or a clear error string; generates a pair only via openssl."""
    cert, key = resolve_cert_paths(cert_path)
    if cert.is_file() and key.is_file():
        return cert, key
    openssl = shutil.which("openssl")
    if not openssl:
        return (f"LAN enabled but {cert.name} / {key.name} missing and openssl "
                "was not found on PATH; install openssl, drop pre-made certs "
                "next to the config, or set lan.enabled=false")
    try:
        cert.parent.mkdir(parents=True, exist_ok=True)
        proc = subprocess.run(
            [openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes",
             "-keyout", str(key), "-out", str(cert), "-days", "365",
             "-subj", "/CN=xperia-ai-dock"],
            capture_output=True, timeout=60,
        )
    except (OSError, subprocess.TimeoutExpired):
        return "LAN certificate generation failed (openssl could not run)"
    if proc.returncode != 0 or not cert.is_file() or not key.is_file():
        return "LAN certificate generation failed (openssl reported an error)"
    return cert, key


def wrap_https(httpd: ThreadingHTTPServer, cert: Path, key: Path) -> None:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(str(cert), str(key))
    httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
