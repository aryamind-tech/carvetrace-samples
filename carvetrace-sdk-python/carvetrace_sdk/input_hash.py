# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
GDPR-friendly input hashing helpers.

The AiInferenceEvent proto's `input_data_reference` field is marked @PII in the schema and
MUST be pseudonymized before write. These helpers produce the standard SHA-256 hex digest
the rest of the CarveTrace evidence stack expects.

DO NOT pass raw personally identifiable data (names, emails, government IDs, biometric
templates) into these helpers and then store the result expecting GDPR compliance — a
SHA-256 of a low-entropy value is reversible by exhaustive search. Use
:func:`sha256_pseudonym` to combine the value with a per-deployment salt or HMAC key when
the input space is enumerable.
"""

import hashlib
import hmac


def sha256_input(data: bytes | str) -> str:
    """Standard SHA-256 hex digest of the input bytes. UTF-8 encoding for strings.

    Suitable for high-entropy inputs (random tokens, opaque IDs already pseudonymized
    upstream). NOT a defence against rainbow tables for low-entropy inputs (use
    :func:`sha256_pseudonym` for those).
    """
    if isinstance(data, str):
        data = data.encode("utf-8")
    return hashlib.sha256(data).hexdigest()


def sha256_pseudonym(data: bytes | str, salt: bytes) -> str:
    """HMAC-SHA-256 hex digest under the given salt / HMAC key. Use when the input space
    is enumerable (e.g. national-ID numbers, account numbers, postcodes) — the HMAC key
    prevents a verifier without the key from reversing the pseudonym by exhaustive search.

    The same `salt` MUST be reused across all events for a given subject so the verifier
    can later match events to the same subject. Operators MUST manage the salt as a
    secret (env var, KMS-fetched bytes, sealed config) and rotate per their policy.
    """
    if isinstance(data, str):
        data = data.encode("utf-8")
    if not isinstance(salt, (bytes, bytearray)):
        raise TypeError("salt must be bytes (treat as HMAC key) — never a literal string")
    if len(salt) < 16:
        raise ValueError(
            "salt must be at least 16 bytes — use os.urandom(32) or a KMS-fetched secret"
        )
    return hmac.new(salt, data, hashlib.sha256).hexdigest()
