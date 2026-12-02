#!/usr/bin/env python3
"""Reads one locked copy (retained_personal_data) for a lawful request. Run it on your own computer, never on a server.

    pip install cryptography
    python3 vault_read.py SUBJECT_KIND SUBJECT_ID REASON PAYLOAD_BASE64

Export the row from Neon first:
    SELECT subject_kind, subject_id, reason, encode(payload, 'base64') FROM retained_personal_data WHERE id = <id>;
(encode() wraps long values over several lines: join them into one before pasting.)

It asks for the key (PRIVACY_VAULT_KEY, base64) without showing it, and prints the kept data (JSON). The key must be
the one the row was encrypted with: its key_id is the first 16 hex characters of the key's SHA-256.
"""
import base64
import getpass
import hashlib
import json
import sys

from cryptography.hazmat.primitives.ciphers.aead import AESGCM


def main() -> int:
    if len(sys.argv) != 5:
        print(__doc__)
        return 2
    kind, subject, reason, payload_b64 = sys.argv[1:]
    key = base64.b64decode(getpass.getpass("PRIVACY_VAULT_KEY (base64): ").strip())
    if len(key) != 32:
        print("The key must be 32 bytes (base64 of `openssl rand -base64 32`).")
        return 1
    print("key_id:", hashlib.sha256(key).hexdigest()[:16], file=sys.stderr)
    payload = base64.b64decode("".join(payload_b64.split()))
    nonce, sealed = payload[:12], payload[12:]
    context = f"{kind}/{subject}/{reason}".encode()   # VaultCipher.context: binds the copy to its row
    plain = AESGCM(key).decrypt(nonce, sealed, context)
    print(json.dumps(json.loads(plain), indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
