#!/usr/bin/env python3
"""Check the CA certificate (SERVER_CA_CERT) in src/config.h.

Run by the build (tools/build_flags.py): a certificate the frame can't read
stops the build. Also by hand:

    python3 tools/check_cert.py [path/to/config.h]

Checks that the string holds whole PEM certificates (BEGIN/END, "\\n" at the
ends of the lines, valid base64 and DER), and, if openssl is installed,
shows each certificate's subject and expiry date and warns about an expired
certificate, one that isn't a CA, or one that isn't a root (self-signed).
"""

import base64
import os
import re
import shutil
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from merge_config import code_part, defines  # noqa: E402

BEGIN = "-----BEGIN CERTIFICATE-----"
END = "-----END CERTIFICATE-----"
STRING = re.compile(r'"((?:[^"\\]|\\.)*)"')
ESCAPES = {"n": "\n", "r": "\r", "t": "\t", "\\": "\\", '"': '"', "'": "'", "0": "\0"}


def unescape(body):
    out, i = [], 0
    while i < len(body):
        c = body[i]
        if c == "\\" and i + 1 < len(body):
            e = body[i + 1]
            if e == "x":
                m = re.match(r"[0-9a-fA-F]+", body[i + 2:])
                out.append(chr(int(m.group(0), 16)) if m else "x")
                i += 2 + (len(m.group(0)) if m else 0)
                continue
            out.append(ESCAPES.get(e, e))
            i += 2
            continue
        out.append(c)
        i += 1
    return "".join(out)


def certificate_setting(text):
    """The SERVER_CA_CERT string; None for nullptr; raises ValueError if it
    isn't a string."""
    lines = text.splitlines()
    for name, a, b in defines(lines):
        if name != "SERVER_CA_CERT":
            continue
        value = " ".join(code_part(l).rstrip().rstrip("\\") for l in lines[a:b + 1])
        value = re.sub(r"^\s*#\s*define\s+SERVER_CA_CERT", "", value).strip()
        if value in ("nullptr", "NULL", "0", ""):
            return None
        parts = STRING.findall(value)
        rest = STRING.sub("", value).strip()
        if not parts or rest:
            raise ValueError(f"SERVER_CA_CERT is not a string or nullptr: {value[:60]}...")
        return "".join(unescape(p) for p in parts)
    return None


def der_ok(der):
    """A DER SEQUENCE whose length is the whole thing."""
    if len(der) < 2 or der[0] != 0x30:
        return False
    n = der[1]
    if n < 0x80:
        return 2 + n == len(der)
    k = n & 0x7F
    if k == 0 or k > 4 or len(der) < 2 + k:
        return False
    return 2 + k + int.from_bytes(der[2:2 + k], "big") == len(der)


def openssl_info(pem):
    """(subject, issuer, notAfter, is_ca, expired) or None without openssl."""
    if not shutil.which("openssl"):
        return None
    def run(*args):
        r = subprocess.run(["openssl", "x509", "-noout", *args], input=pem.encode(),
                           capture_output=True)
        return r.stdout.decode(errors="replace").strip(), r.returncode
    subject, _ = run("-subject", "-nameopt", "RFC2253")
    issuer, _ = run("-issuer", "-nameopt", "RFC2253")
    end, _ = run("-enddate")
    text, _ = run("-text")
    _, expired = run("-checkend", "0")
    is_ca = bool(re.search(r"CA:TRUE", text))
    return (subject.split("=", 1)[-1], issuer.split("=", 1)[-1], end.split("=", 1)[-1], is_ca,
            expired != 0)


def check(cert):
    """(errors, notes) for the certificate string."""
    errors, notes = [], []
    begins, ends = cert.count(BEGIN), cert.count(END)
    if begins == 0:
        errors.append(f'no "{BEGIN}" in it')
        return errors, notes
    if begins != ends:
        errors.append(f"{begins} BEGIN but {ends} END lines: a certificate is cut off")
    for n, m in enumerate(re.finditer(re.escape(BEGIN) + r"(.*?)" + re.escape(END), cert, re.S), 1):
        body = m.group(1)
        if not body.startswith(("\n", "\r\n")):
            errors.append(f'certificate {n}: no "\\n" after the BEGIN line '
                          '(each line of the string must end in \\n)')
            continue
        if "\n" not in body.strip():
            errors.append(f'certificate {n}: all on one line: put "\\n" at the end of each line')
            continue
        b64 = re.sub(r"\s", "", body)
        try:
            der = base64.b64decode(b64, validate=True)
        except ValueError:
            errors.append(f"certificate {n}: not valid base64 (a typo or a line missing?)")
            continue
        if not der_ok(der):
            errors.append(f"certificate {n}: incomplete ({len(der)} bytes): a line is missing")
            continue
        pem = m.group(0) + "\n"
        info = openssl_info(pem)
        if info is None:
            notes.append(f"certificate {n}: {len(der)} bytes, looks fine (no openssl for details)")
            continue
        subject, issuer, end, is_ca, expired = info
        notes.append(f"certificate {n}: {subject} (until {end})")
        if expired:
            errors.append(f"certificate {n} ({subject}) has expired")
        if not is_ca:
            errors.append(f"certificate {n} ({subject}) is not a CA certificate: "
                          "use the root certificate, not the server's own")
        elif subject != issuer:
            notes.append(f"  warning: certificate {n} is not a root (issued by {issuer}); "
                         "a root (e.g. ISRG Root X1) keeps working when the server renews")
    if not cert.endswith("\n"):
        notes.append('  warning: the string does not end in "\\n"')
    return errors, notes


def main(path):
    text = open(path, encoding="utf-8").read()
    try:
        cert = certificate_setting(text)
    except ValueError as e:
        print(f"CA certificate: {e}")
        return 1
    if cert is None:
        print("CA certificate: none (the server's certificate is not checked)")
        return 0
    errors, notes = check(cert)
    for line in notes:
        print("CA " + line if not line.startswith(" ") else line)
    for line in errors:
        print("CA certificate ERROR: " + line)
    return 1 if errors else 0


if __name__ == "__main__":
    here = os.path.dirname(os.path.abspath(__file__))
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else os.path.join(here, "..", "src", "config.h")))
