# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""Validation guards on `IngestionClient.submit` — caught early before any HTTP round-trip."""

import pytest

from carvetrace_sdk import AI_INFERENCE, IngestionClient


def test_submit_rejects_wrong_schema_hash_width() -> None:
    client = IngestionClient("http://localhost:8080")
    with pytest.raises(ValueError, match="schema_hash must be 32 bytes"):
        client.submit(
            payload=b"x",
            event_type="ai.inference",
            schema_hash=b"too-short",
            idempotency_token=b"\x01",
        )
    client.close()


def test_submit_rejects_empty_idempotency_token() -> None:
    client = IngestionClient("http://localhost:8080")
    with pytest.raises(ValueError, match="idempotency_token MUST be non-empty"):
        client.submit(
            payload=b"x",
            event_type="ai.inference",
            schema_hash=AI_INFERENCE,
            idempotency_token=b"",
        )
    client.close()


def test_client_rejects_empty_base_url() -> None:
    with pytest.raises(ValueError, match="base_url is required"):
        IngestionClient("")
