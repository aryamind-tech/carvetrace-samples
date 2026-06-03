# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
B-fail-loud guardrail tests for the Python SDK Producer wrapper. Mirrors the Java
``EventProducerProtoPiiTest`` :

1. Unconfigured ``Producer`` raises at construction (mutually-exclusive postures).
2. ``Producer.acknowledge_pii_self_managed(client)`` passes proto through verbatim.
3. ``Producer.with_pseudonymizer(client, p)`` replaces PII fields before serialization.
4. ``record_inference`` / ``record_oversight`` cannot be called with an unconfigured
   client (they require a Producer).
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Dict, List

import pytest

from carvetrace_sdk import (
    UNBOUND_OVERSIGHT,
    DecisionId,
    OversightAction,
    PiiUnacknowledgedError,
    Producer,
    record_inference,
    record_oversight,
)
from carvetrace_sdk._generated import ai_event_pb2
from carvetrace_sdk.client import IngestionResponse


@dataclass
class CapturingClient:
    calls: List[Dict[str, Any]] = field(default_factory=list)

    def submit(self, **kwargs) -> IngestionResponse:
        self.calls.append(dict(kwargs))
        return IngestionResponse(
            status="BUFFERED",
            http_code=202,
            idempotency_token=kwargs["idempotency_token"].hex(),
        )


class DeterministicPseudo:
    """Toy pseudonymizer for tests : prefixes plaintext with the category."""

    def pseudonymize(self, category: str, plaintext: str) -> str:
        return f"pseudo({category}):{plaintext}"


def test_producer_requires_a_posture() -> None:
    client = CapturingClient()
    with pytest.raises(ValueError, match="requires a PII posture"):
        Producer(client)


def test_producer_rejects_both_postures_set() -> None:
    client = CapturingClient()
    with pytest.raises(ValueError, match="mutually exclusive"):
        Producer(client, pseudonymizer=DeterministicPseudo(), pii_self_managed=True)


def test_self_managed_passes_proto_through_verbatim() -> None:
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    record_inference(
        producer,
        model_id="m",
        model_version_hash=bytes(32),
        input_hash_hex="abc",
        decision="X",
        confidence=0.5,
        subject_pseudonym="pseudo-already-opaque",
        decision_id=DecisionId("ct-1"),
        inference_hlc=1,
    )
    parsed = ai_event_pb2.AiInferenceEvent()
    parsed.ParseFromString(client.calls[0]["payload"])
    assert parsed.subject_pseudonym == "pseudo-already-opaque"
    assert "input_hash=abc" in parsed.input_data_reference


def test_with_pseudonymizer_replaces_pii_fields() -> None:
    client = CapturingClient()
    producer = Producer.with_pseudonymizer(client, DeterministicPseudo())
    record_inference(
        producer,
        model_id="m",
        model_version_hash=bytes(32),
        input_hash_hex="abc",
        decision="X",
        confidence=0.5,
        subject_pseudonym="user-12345",  # raw PII — would otherwise reach chain
        decision_id=DecisionId("ct-1"),
        inference_hlc=1,
    )
    parsed = ai_event_pb2.AiInferenceEvent()
    parsed.ParseFromString(client.calls[0]["payload"])
    assert parsed.subject_pseudonym == "pseudo(subject_pseudonym):user-12345", (
        "subject_pseudonym must be pseudonymized BEFORE the chain receives the bytes"
    )
    assert parsed.input_data_reference.startswith("pseudo(input_data_reference):"), (
        "input_data_reference must be pseudonymized BEFORE the chain receives the bytes"
    )
    assert parsed.decision == "X", "non-PII fields untouched"
    assert parsed.model_id == "m", "non-PII fields untouched"


def test_record_oversight_pseudonymizes_reviewer_id() -> None:
    client = CapturingClient()
    producer = Producer.with_pseudonymizer(client, DeterministicPseudo())
    # PII test — binding semantics are irrelevant here. UNBOUND_OVERSIGHT keeps that explicit.
    record_oversight(
        producer,
        decision_id=DecisionId("ct-1"),
        reviewer_id="alice@hr.local",
        action=OversightAction.APPROVE,
        rationale="ok",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=UNBOUND_OVERSIGHT,
    )
    parsed = ai_event_pb2.HumanOversightEvent()
    parsed.ParseFromString(client.calls[0]["payload"])
    assert parsed.reviewer_id == "pseudo(reviewer_id):alice@hr.local"


def test_passing_raw_client_to_record_inference_fails_attrs() -> None:
    """Defence-in-depth : if a caller still passes a raw IngestionClient (or test stub),
    record_inference fails when it tries to access ``.client`` / ``.prepare()``. The
    error is loud, not silent."""
    client = CapturingClient()
    with pytest.raises(AttributeError):
        record_inference(
            client,  # type: ignore[arg-type]
            model_id="m",
            model_version_hash=bytes(32),
            input_hash_hex="abc",
            decision="X",
            confidence=0.5,
            subject_pseudonym="s",
        )


def test_unacknowledged_error_message_lists_pii_fields() -> None:
    """Direct exercise of the exception so its message stays useful for diagnostics."""
    err = PiiUnacknowledgedError(
        "com.carvetrace.protocol.ai.AiInferenceEvent",
        frozenset({"input_data_reference", "subject_pseudonym"}),
    )
    msg = str(err)
    assert "AiInferenceEvent" in msg
    assert "input_data_reference" in msg
    assert "subject_pseudonym" in msg
    assert "with_pseudonymizer" in msg
    assert "acknowledge_pii_self_managed" in msg
