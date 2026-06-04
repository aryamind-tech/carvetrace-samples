# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
CARVETRACE.FORGEABILITY Phase D3 — pins the call-time derive-and-assert contract for
`record_inference` and `record_oversight`. Java parity with
`com.carvetrace.sdk.pro.producer.EventProducer.deriveSchemaHash`.

The pre-D3 SDK passed module-level constants (`AI_INFERENCE`, `HUMAN_OVERSIGHT`) by
name. A caller mistake (wrong constant) or a monkey-patched module would silently
stamp the wrong discriminator on the wire and orphan the event at the verifier read
path. Post-D3 the wire-stamped schema_hash is DERIVED from the proto instance's
descriptor at call time ; a mismatch with the expected constant raises
SchemaHashMismatchError loudly.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Dict, List

import pytest

from carvetrace_sdk import (
    AI_INFERENCE,
    HUMAN_OVERSIGHT,
    DecisionId,
    OversightAction,
    Producer,
    record_inference,
    record_oversight,
    sha256_input,
)
from carvetrace_sdk._generated import ai_event_pb2
from carvetrace_sdk.client import IngestionResponse
from carvetrace_sdk.schema_hashes import (
    SchemaHashMismatchError,
    derive_and_assert,
)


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


def _producer(client) -> Producer:
    return Producer.acknowledge_pii_self_managed(client)


def test_record_inference_stamps_descriptor_derived_hash_on_wire() -> None:
    """The schema_hash sent to the client IS the descriptor-derived hash, not the
    module-level constant (although in the honest path they are byte-equal)."""
    client = CapturingClient()
    record_inference(
        _producer(client),
        model_id="credit-risk-v3",
        model_version_hash=bytes(range(32)),
        input_hash_hex=sha256_input("subj-xyz"),
        decision="APPROVE",
        confidence=0.9,
        subject_pseudonym="sub-abc",
    )
    call = client.calls[0]
    # Wire-stamped hash equals the derived hash of an AiInferenceEvent's descriptor.
    expected_derived = derive_and_assert(
        ai_event_pb2.AiInferenceEvent(), AI_INFERENCE
    )
    assert call["schema_hash"] == expected_derived
    # And byte-equal to the constant on the honest path.
    assert call["schema_hash"] == AI_INFERENCE


def test_record_oversight_stamps_descriptor_derived_hash_on_wire() -> None:
    client = CapturingClient()
    record_oversight(
        _producer(client),
        decision_id=DecisionId("ct-test"),
        reviewer_id="alice",
        action=OversightAction.APPROVE,
        rationale="checked",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=bytes(32),
    )
    call = client.calls[0]
    expected_derived = derive_and_assert(
        ai_event_pb2.HumanOversightEvent(), HUMAN_OVERSIGHT
    )
    assert call["schema_hash"] == expected_derived
    assert call["schema_hash"] == HUMAN_OVERSIGHT


def test_derive_and_assert_raises_when_constant_disagrees() -> None:
    """THE D3 GAP-CLOSE PROOF : if a caller passes the WRONG constant to the
    derive_and_assert helper, the SDK refuses LOUDLY instead of silently
    stamping the wrong discriminator. This is the call-time mirror of Java's
    com.carvetrace.sdk.pro.producer.SchemaHashMismatchException."""
    inference = ai_event_pb2.AiInferenceEvent()
    with pytest.raises(SchemaHashMismatchError) as ei:
        # An inference proto must NOT validate against HUMAN_OVERSIGHT's hash.
        derive_and_assert(inference, HUMAN_OVERSIGHT)
    err_str = str(ei.value)
    assert "AiInferenceEvent" in err_str
    assert "mismatch" in err_str.lower()
    assert ei.value.derived != ei.value.expected


def test_derive_and_assert_succeeds_on_matching_constant() -> None:
    inference = ai_event_pb2.AiInferenceEvent()
    out = derive_and_assert(inference, AI_INFERENCE)
    assert out == AI_INFERENCE


def test_record_inference_fails_loud_if_AI_INFERENCE_constant_is_swapped(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Simulate a malicious / accidental swap of the module-level AI_INFERENCE
    constant. Post-D3, record_inference's call-time derive-and-assert catches it
    and refuses the submit ; pre-D3 the wire would carry the swapped (wrong) hash
    and the verifier would orphan the event downstream."""
    import carvetrace_sdk.inference as inf_mod

    swapped = bytes(32)  # 32 zero bytes — not the real AI_INFERENCE
    monkeypatch.setattr(inf_mod, "AI_INFERENCE", swapped)

    client = CapturingClient()
    with pytest.raises(SchemaHashMismatchError):
        record_inference(
            _producer(client),
            model_id="m",
            model_version_hash=bytes(range(32)),
            input_hash_hex=sha256_input("x"),
            decision="APPROVE",
            confidence=0.5,
            subject_pseudonym="sub",
        )
    assert client.calls == []  # Nothing was submitted.
