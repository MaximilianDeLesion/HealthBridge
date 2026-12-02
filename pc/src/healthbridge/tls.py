"""Self-signed certificate for the receiver; the phone pins its SHA-256 fingerprint.

The private key is stored as an encrypted PEM. Its passphrase is protected with
Windows DPAPI (TZ S-9); on other systems it is a file readable only by the user.
"""

from __future__ import annotations

import datetime as dt
import hashlib
import ipaddress
import os
import secrets
import ssl
import sys
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

CERT_FILE = "cert.pem"
KEY_FILE = "key.pem"
PASS_FILE = "key.pass"  # DPAPI blob on Windows, plain text (0600) elsewhere


# --- DPAPI ---------------------------------------------------------------------------------------
def _dpapi(data: bytes, protect: bool) -> bytes:
    import ctypes
    from ctypes import wintypes

    class BLOB(ctypes.Structure):
        _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]

    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    crypt32.CryptProtectData.argtypes = [ctypes.POINTER(BLOB), wintypes.LPCWSTR, ctypes.POINTER(BLOB),
                                         ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(BLOB)]
    crypt32.CryptUnprotectData.argtypes = [ctypes.POINTER(BLOB), ctypes.c_void_p, ctypes.POINTER(BLOB),
                                           ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(BLOB)]
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    buf = ctypes.create_string_buffer(data, len(data))
    blob_in = BLOB(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
    blob_out = BLOB()
    if protect:
        ok = crypt32.CryptProtectData(ctypes.byref(blob_in), "healthbridge", None, None, None, 0x1,
                                      ctypes.byref(blob_out))  # 0x1 = CRYPTPROTECT_UI_FORBIDDEN
    else:
        ok = crypt32.CryptUnprotectData(ctypes.byref(blob_in), None, None, None, None, 0x1, ctypes.byref(blob_out))
    if not ok:
        raise OSError(f"DPAPI {'protect' if protect else 'unprotect'} failed: {ctypes.GetLastError()}")
    try:
        return ctypes.string_at(blob_out.pbData, blob_out.cbData)
    finally:
        kernel32.LocalFree(ctypes.cast(blob_out.pbData, ctypes.c_void_p))


def protect_secret(data: bytes) -> bytes:
    return _dpapi(data, True) if sys.platform == "win32" else data


def unprotect_secret(data: bytes) -> bytes:
    return _dpapi(data, False) if sys.platform == "win32" else data


def _write_private(path: Path, data: bytes) -> None:
    path.write_bytes(data)
    if sys.platform != "win32":
        os.chmod(path, 0o600)


# --- certificate ---------------------------------------------------------------------------------
def fingerprint(cert_pem: bytes) -> str:
    cert = x509.load_pem_x509_certificate(cert_pem)
    return hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()


def fingerprint_der(der: bytes) -> str:
    return hashlib.sha256(der).hexdigest()


def generate(tls_dir: Path, name: str, ips: list[str]) -> None:
    tls_dir.mkdir(parents=True, exist_ok=True)
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, f"HealthBridge {name}"[:64])])
    san: list[x509.GeneralName] = [x509.DNSName("localhost")]
    try:
        san.append(x509.DNSName(name.encode("idna").decode()))
    except UnicodeError:
        pass
    for ip in sorted({"127.0.0.1", *ips}):
        san.append(x509.IPAddress(ipaddress.ip_address(ip)))
    now = dt.datetime.now(dt.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(days=1))
        .not_valid_after(now + dt.timedelta(days=3650))
        .add_extension(x509.SubjectAlternativeName(san), critical=False)
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .sign(key, hashes.SHA256())
    )
    passphrase = secrets.token_urlsafe(32).encode()
    key_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.BestAvailableEncryption(passphrase),
    )
    _write_private(tls_dir / KEY_FILE, key_pem)
    _write_private(tls_dir / PASS_FILE, protect_secret(passphrase))
    (tls_dir / CERT_FILE).write_bytes(cert.public_bytes(serialization.Encoding.PEM))


def ensure(tls_dir: Path, name: str, ips: list[str]) -> str:
    """Create the certificate if missing. Returns its fingerprint."""
    if not all((tls_dir / f).exists() for f in (CERT_FILE, KEY_FILE, PASS_FILE)):
        generate(tls_dir, name, ips)
    return fingerprint((tls_dir / CERT_FILE).read_bytes())


def server_context(tls_dir: Path) -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    passphrase = unprotect_secret((tls_dir / PASS_FILE).read_bytes())
    ctx.load_cert_chain(str(tls_dir / CERT_FILE), str(tls_dir / KEY_FILE), password=passphrase)
    return ctx
