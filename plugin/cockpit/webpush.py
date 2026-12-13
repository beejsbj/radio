"""Web Push message encryption (RFC 8291, content coding aes128gcm of RFC 8188).

UnifiedPush delivers a push as the bytes the application server posted, and requires them to be
RFC 8291 ciphertext: the phone's connector library makes a P-256 key pair and an auth secret when
Radio registers, gives the public halves to the app, and decrypts what arrives. The plugin is the
application server, so it encrypts to those public halves. What ntfy, Cloudflare and the backups of
ntfy's cache then hold is ciphertext. (UnifiedPush spec, "Android": a message is 1 to 4096 bytes,
so the cleartext is at most 3993.)
"""

from __future__ import annotations

import base64
import os
import re
import struct
from typing import Optional

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

RECORD_SIZE = 4096
# header (16 salt + 4 record size + 1 key length + 65 key) + 1 padding delimiter + 16 tag
MAX_MESSAGE_BYTES = 4096
MAX_PLAINTEXT = MAX_MESSAGE_BYTES - 86 - 1 - 16  # 3993


class InvalidKeys(ValueError):
    """The public key or auth secret a device registered is not usable."""


_B64URL = re.compile(r"[A-Za-z0-9_-]+")


def b64d(text: str) -> bytes:
    # Strict: Python's decoder silently drops characters outside the alphabet, so "key!!!!" would
    # decode as if the "!!!!" were not there. A registration that is not exactly base64url is refused.
    if not isinstance(text, str) or not text or len(text) > 200 or not _B64URL.fullmatch(text):
        raise InvalidKeys("not base64url")
    try:
        return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))
    except (ValueError, TypeError) as exc:
        raise InvalidKeys("not base64url") from exc


def check_keys(p256dh: object, auth: object) -> tuple[bytes, bytes]:
    """The device's public key (uncompressed P-256 point) and auth secret (16 bytes), or InvalidKeys."""
    if not isinstance(p256dh, str) or not isinstance(auth, str):
        raise InvalidKeys("p256dh and auth must be base64url strings")
    public, secret = b64d(p256dh), b64d(auth)
    if len(secret) != 16:
        raise InvalidKeys("auth must be 16 bytes")
    if len(public) != 65 or public[0] != 4:
        raise InvalidKeys("p256dh must be an uncompressed P-256 point (65 bytes)")
    try:
        ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), public)
    except ValueError as exc:
        raise InvalidKeys("p256dh is not a point on P-256") from exc
    return public, secret


PAD_BUCKET = 256


def encrypt(plaintext: bytes, p256dh: str, auth: str, *,
            as_private: Optional[ec.EllipticCurvePrivateKey] = None, salt: Optional[bytes] = None,
            bucket: int = PAD_BUCKET) -> bytes:
    """The aes128gcm message for one device: header, then one record. ``as_private`` and ``salt`` are
    for the RFC's worked example; a real message uses a fresh key and salt each time.

    Encryption hides the words, not their length, so the record is padded with zeros (RFC 8188
    section 2) up to a multiple of ``bucket`` bytes, never past what a push can hold: a short and a
    middling reply look alike to ntfy, Cloudflare and anything that keeps a copy. ``bucket=0`` pads nothing."""
    if len(plaintext) > MAX_PLAINTEXT:
        raise ValueError(f"a push holds at most {MAX_PLAINTEXT} bytes of cleartext, not {len(plaintext)}")
    ua_public, auth_secret = check_keys(p256dh, auth)
    ua_key = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), ua_public)
    as_key = as_private or ec.generate_private_key(ec.SECP256R1())
    as_public = as_key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
    salt = salt if salt is not None else os.urandom(16)

    shared = as_key.exchange(ec.ECDH(), ua_key)
    # RFC 8291 section 3.4: combine the ECDH secret with the auth secret, then RFC 8188's key and nonce.
    ikm = HKDF(hashes.SHA256(), 32, auth_secret, b"WebPush: info\0" + ua_public + as_public).derive(shared)
    cek = HKDF(hashes.SHA256(), 16, salt, b"Content-Encoding: aes128gcm\0").derive(ikm)
    nonce = HKDF(hashes.SHA256(), 12, salt, b"Content-Encoding: nonce\0").derive(ikm)
    record = plaintext + b"\x02"  # 0x02: the last (only) record's delimiter
    if bucket > 0:
        record += b"\x00" * min((-len(record)) % bucket, MAX_PLAINTEXT + 1 - len(record))
    sealed = AESGCM(cek).encrypt(nonce, record, None)
    return salt + struct.pack(">I", RECORD_SIZE) + bytes([len(as_public)]) + as_public + sealed
