"""Provision one local C3 OTA receiver. Never distribute private_config.h or the built image."""
import datetime as dt
from ipaddress import IPv4Address
from pathlib import Path
import secrets

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID


def provision(directory):
    config = directory / "private_config.h"
    public = directory / "board.pem"
    if config.exists() or public.exists():
        raise SystemExit("Existing board configuration found. Use a fresh directory for a new board.")
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "C3-OTA")])
    now = dt.datetime.now(dt.timezone.utc)
    cert = (x509.CertificateBuilder()
            .subject_name(name).issuer_name(name).public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - dt.timedelta(minutes=5))
            .not_valid_after(now + dt.timedelta(days=365))
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(IPv4Address("192.168.4.1"))]),
                           critical=False)
            .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
            .sign(key, hashes.SHA256()))
    cert_pem = cert.public_bytes(serialization.Encoding.PEM).decode("ascii")
    key_pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.TraditionalOpenSSL,
                                serialization.NoEncryption()).decode("ascii")
    with config.open("x", encoding="ascii", newline="\n") as f:
        config.chmod(0o600)
        f.write(f'''#pragma once
static constexpr char AP_PASSWORD[] = "{secrets.token_hex(12)}";
static constexpr char OTA_TOKEN[] = "{secrets.token_hex(24)}";
static constexpr char TLS_CERT[] = R"PEM({cert_pem})PEM";
static constexpr char TLS_KEY[] = R"PEM({key_pem})PEM";
''')
    with public.open("x", encoding="ascii", newline="\n") as f:
        f.write(cert_pem)
    print("Provisioned one board. Copy board.pem to the phone. Keep private_config.h private.")


if __name__ == "__main__":
    provision(Path(__file__).resolve().parent)
