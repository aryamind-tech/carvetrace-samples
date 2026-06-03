# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
Pins the `record_inference` and `record_oversight` helper contracts WITHOUT touching the
network. Uses a fake `IngestionClient.submit` to capture what would have been POSTed and
asserts the proto bytes round-trip cleanly back to the expected field values.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Dict, List

import pytest

from carvetrace_sdk import (
    AI_INFERENCE,
    HUMAN_OVERSIGHT,
    UNBOUND_OVERSIGHT,
    DecisionId,
    OversightAction,
    Producer,
    new_decision_id,
    record_inference,
    record_oversight,
    sha256_input,
)
from carvetrace_sdk._generated import ai_event_pb2
from carvetrace_sdk.client import IngestionResponse


@dataclass
class CapturingClient:
    """Drop-in fake `IngestionClient` for the helper tests — captures submit calls."""

    calls: List[Dict[str, Any]] = field(default_factory=list)

    def submit(self, **kwargs) -> IngestionResponse:
        self.calls.append(dict(kwargs))
        return IngestionResponse(
            status="BUFFERED",
            http_code=202,
            idempotency_token=kwargs["idempotency_token"].hex(),
        )


def _producer(client) -> Producer:
    """Wrap a capturing client in a self-managed Producer for tests that pre-pseudonymize."""
    return Producer.acknowledge_pii_self_managed(client)


def test_record_inference_builds_correct_proto_and_headers() -> None:
    client = CapturingClient()
    did = DecisionId("ct-test-fixed-id")
    out_did, resp = record_inference(
        _producer(client),
        model_id="credit-risk-v3",
        model_version_hash=bytes(range(32)),
        input_hash_hex=sha256_input("opaque-pseudonym-xyz"),
        decision="APPROVE",
        confidence=0.93,
        subject_pseudonym="sub-abc",
        decision_id=did,
        reason_codes=["high_income", "good_credit_history"],
    )
    assert out_did == did
    assert resp.buffered is True
    assert len(client.calls) == 1
    call = client.calls[0]
    assert call["event_type"] == "ai.inference"
    assert call["schema_hash"] == AI_INFERENCE
    assert len(call["idempotency_token"]) == 32  # SHA-256
    assert call["request_id"] == "ct-test-fixed-id"

    # Round-trip the captured payload back through the proto and check fields.
    parsed = ai_event_pb2.AiInferenceEvent()
    parsed.ParseFromString(call["payload"])
    assert parsed.model_id == "credit-risk-v3"
    assert parsed.model_version_hash == bytes(range(32))
    assert parsed.decision == "APPROVE"
    assert abs(parsed.confidence - 0.93) < 1e-9
    assert parsed.subject_pseudonym == "sub-abc"
    assert list(parsed.reason_codes) == ["high_income", "good_credit_history"]
    assert "decision_id=ct-test-fixed-id" in parsed.input_data_reference


def test_record_inference_generates_decision_id_when_omitted() -> None:
    client = CapturingClient()
    did, _ = record_inference(
        _producer(client),
        model_id="m",
        model_version_hash=bytes(32),
        input_hash_hex="0" * 64,
        decision="X",
        confidence=0.5,
        subject_pseudonym="s",
    )
    assert isinstance(did, DecisionId)
    assert did.startswith("ct-")  # default prefix from new_decision_id


def test_record_inference_rejects_bad_model_version_hash_width() -> None:
    client = CapturingClient()
    with pytest.raises(ValueError, match="model_version_hash must be 32 bytes"):
        record_inference(
            _producer(client),
            model_id="m",
            model_version_hash=b"too-short",
            input_hash_hex="0" * 64,
            decision="X",
            confidence=0.5,
            subject_pseudonym="s",
        )


def test_idempotency_token_is_deterministic_per_payload() -> None:
    """Two record_inference calls with the SAME decision_id + same inputs MUST produce
    the same idempotency token — that is the contract the chain dedup gate relies on
    to absorb a redelivery."""
    client = CapturingClient()
    did = new_decision_id()
    common = dict(
        model_id="m",
        model_version_hash=bytes(32),
        input_hash_hex="abc",
        decision="X",
        confidence=0.5,
        subject_pseudonym="s",
        decision_id=did,
        inference_hlc=1234567890,  # pinned so payloads are byte-identical
    )
    producer = _producer(client)
    record_inference(producer, **common)
    record_inference(producer, **common)
    assert client.calls[0]["idempotency_token"] == client.calls[1]["idempotency_token"]


def test_idempotency_token_distinct_across_decision_ids() -> None:
    """Different decisions MUST produce different tokens even if the rest of the payload
    happens to match — otherwise unrelated decisions would falsely dedup against each
    other at the chain."""
    client = CapturingClient()
    common = dict(
        model_id="m",
        model_version_hash=bytes(32),
        input_hash_hex="abc",
        decision="X",
        confidence=0.5,
        subject_pseudonym="s",
        inference_hlc=1234567890,
    )
    producer = _producer(client)
    record_inference(producer, decision_id=DecisionId("ct-a"), **common)
    record_inference(producer, decision_id=DecisionId("ct-b"), **common)
    assert client.calls[0]["idempotency_token"] != client.calls[1]["idempotency_token"]


def test_record_oversight_carries_decision_id_in_rationale() -> None:
    client = CapturingClient()
    did = DecisionId("ct-pair-id")
    # This test pins the rationale-prefix soft-correlation contract — it doesn't
    # exercise binding. UNBOUND_OVERSIGHT keeps that intent explicit post-Piece 2.
    resp = record_oversight(
        _producer(client),
        decision_id=did,
        reviewer_id="reviewer-1",
        action=OversightAction.APPROVE,
        rationale="Looked at the inputs, decision is reasonable.",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=UNBOUND_OVERSIGHT,
    )
    assert resp.buffered is True
    call = client.calls[0]
    assert call["event_type"] == "ai.oversight"
    assert call["schema_hash"] == HUMAN_OVERSIGHT
    parsed = ai_event_pb2.HumanOversightEvent()
    parsed.ParseFromString(call["payload"])
    assert parsed.reviewer_id == "reviewer-1"
    assert parsed.action == int(OversightAction.APPROVE)
    assert parsed.rationale.startswith("decision_id=ct-pair-id\n")
    assert "Looked at the inputs" in parsed.rationale


def test_record_oversight_requires_override_decision_for_OVERRIDE() -> None:
    client = CapturingClient()
    with pytest.raises(ValueError, match="override_decision is required when action == OVERRIDE"):
        record_oversight(
            _producer(client),
            decision_id=DecisionId("ct-x"),
            reviewer_id="r",
            action=OversightAction.OVERRIDE,
            rationale="",
            reviewer_key_fingerprint=bytes(32),
            inference_event_hash=UNBOUND_OVERSIGHT,
            # override_decision omitted — the actual assertion is about OVERRIDE validation
        )


def test_record_oversight_rejects_bad_reviewer_key_fingerprint_width() -> None:
    client = CapturingClient()
    with pytest.raises(ValueError, match="reviewer_key_fingerprint must be 32 bytes"):
        record_oversight(
            _producer(client),
            decision_id=DecisionId("ct-x"),
            reviewer_id="r",
            action=OversightAction.APPROVE,
            rationale="ok",
            reviewer_key_fingerprint=b"short",
            inference_event_hash=UNBOUND_OVERSIGHT,
        )
