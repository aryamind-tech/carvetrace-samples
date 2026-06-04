# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
CARVETRACE.FORGEABILITY Phase N2 — pins the SDK-side derive-and-assert at the
`IngestionClient.submit` boundary. Java parity with the server's
`SchemaPayloadValidator` (Phase C) ; this is the SDK twin so a caller that bypasses
the high-level `record_inference` / `record_oversight` helpers (which run D3
derive-and-assert) is still caught locally.

Pre-N2 : `IngestionClient.submit` accepted any 32-byte `schema_hash` with any
`payload` bytes. A caller could send AiInferenceEvent bytes stamped as HUMAN_OVERSIGHT
and the SDK would happily POST them. The server caught it via Phase C — but the SDK
should be honest at its own boundary.
"""

from __future__ import annotations

import pytest

from carvetrace_sdk import AI_INFERENCE, HUMAN_OVERSIGHT, IngestionClient
from carvetrace_sdk._generated import ai_event_pb2
from carvetrace_sdk.client import (
    SchemaPayloadMismatchError,
    UnknownSchemaHashError,
)


def _ai_inference_bytes() -> bytes:
    # Fields chosen so the wire layout differs materially from HumanOversightEvent —
    # subject_pseudonym + decision + confidence + reason_codes are AiInferenceEvent-
    # specific (different field numbers vs the oversight proto), so the round-trip
    # re-serialise diverges. Matches the Phase C SchemaPayloadValidatorTest fixture
    # pattern (HumanOversightEvent.rationale used as the distinguishing-payload trick).
    return (
        ai_event_pb2.AiInferenceEvent(
            model_id="m",
            model_version_hash=bytes(32),
            subject_pseudonym="subj",
            decision="APPROVE",
            confidence=0.95,
            reason_codes=["a", "b", "c"],
            input_data_reference="this string forces a materially different wire layout",
        )
        .SerializeToString()
    )


def _human_oversight_bytes() -> bytes:
    return (
        ai_event_pb2.HumanOversightEvent(
            inference_event_hash=bytes(32),
            reviewer_key_fingerprint=bytes(32),
            reviewer_id="alice",
        )
        .SerializeToString()
    )


def test_honest_inference_payload_passes_validation() -> None:
    client = IngestionClient("http://localhost:8080")
    # The validation step is what we want to pin ; we don't want to actually send,
    # so we invoke the validator directly.
    IngestionClient._validate_schema_payload(
        AI_INFERENCE, _ai_inference_bytes(), unverified_schema_hash=False
    )
    client.close()


def test_X_stamped_as_Y_REJECTED_post_N2() -> None:
    """THE N2 GAP-CLOSE PROOF : an AiInferenceEvent payload stamped as HUMAN_OVERSIGHT
    is refused at the SDK boundary. Pre-N2 it would have been sent on the wire."""
    with pytest.raises(SchemaPayloadMismatchError) as ei:
        IngestionClient._validate_schema_payload(
            HUMAN_OVERSIGHT,
            _ai_inference_bytes(),
            unverified_schema_hash=False,
        )
    # Wire-layout overlap : the payload may parse as HumanOversightEvent (it has
    # the same field-1 wire-type), but the canonical re-serialise will differ.
    err = str(ei.value)
    assert "HumanOversightEvent" in err or "AiInferenceEvent" in err


def test_garbage_payload_REJECTED_post_N2() -> None:
    with pytest.raises(SchemaPayloadMismatchError):
        IngestionClient._validate_schema_payload(
            AI_INFERENCE,
            b"\x01\x02\x03\x04\x05",  # not a valid AiInferenceEvent
            unverified_schema_hash=False,
        )


def test_unknown_schema_hash_REJECTED_without_opt_in() -> None:
    """A schema_hash not in the SDK's parser registry is refused unless the caller
    opts in via `unverified_schema_hash=True` (loud opt-in, mirrors UNBOUND_OVERSIGHT)."""
    bogus = bytes(32)  # all zeros, not registered
    with pytest.raises(UnknownSchemaHashError) as ei:
        IngestionClient._validate_schema_payload(
            bogus, b"any-payload", unverified_schema_hash=False
        )
    assert "unverified_schema_hash=True" in str(ei.value)


def test_unknown_schema_hash_ALLOWED_with_loud_opt_in() -> None:
    """Honest opt-out path : if a legitimate caller has a future schema type the SDK
    doesn't know, `unverified_schema_hash=True` bypasses local validation."""
    bogus = bytes(32)
    IngestionClient._validate_schema_payload(
        bogus, b"any-payload", unverified_schema_hash=True
    )


def test_submit_end_to_end_rejects_wrong_stamp_before_HTTP(monkeypatch) -> None:
    """End-to-end : submit() with wrong stamp raises BEFORE the HTTP round-trip.
    We monkey-patch the session.post to fail loud if reached, proving the rejection
    happens at validation, not network."""
    client = IngestionClient("http://localhost:8080")

    def _fail_if_reached(*args, **kwargs):
        raise AssertionError(
            "session.post MUST NOT be reached when schema/payload disagree"
        )

    monkeypatch.setattr(client._session, "post", _fail_if_reached)
    with pytest.raises(SchemaPayloadMismatchError):
        client.submit(
            payload=_ai_inference_bytes(),
            event_type="ai.oversight",  # operator says oversight, body is inference
            schema_hash=HUMAN_OVERSIGHT,
            idempotency_token=b"\x01",
        )
    client.close()
