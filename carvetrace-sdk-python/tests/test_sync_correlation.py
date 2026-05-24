# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
H2 — pins the synchronous-ingest + cryptographic-correlation contract :

1. `record_inference(client, ..., sync=True)` returns (decision_id, IngestionSyncResponse).
   The sync response carries `event_hash_bytes` — the 32-byte chain event hash that the
   caller passes to `record_oversight(..., inference_event_hash=...)`.

2. `record_oversight(..., inference_event_hash=<32 bytes>)` populates the proto field
   with the supplied hash. The round-trip serialised proto carries the bytes verbatim.

3. The schema_hash for HumanOversightEvent is STABLE regardless of whether
   inference_event_hash is empty or populated — pinned in
   `tests/test_schema_hash_alignment.py` and re-asserted here as anti-regression for
   the H2 change.

4. `sync=True` and `async_submit=True` are mutually exclusive.
"""

from __future__ import annotations

import hashlib
from dataclasses import dataclass, field
from typing import Any, Dict, List

import pytest
from google.protobuf import descriptor_pb2

from carvetrace_sdk import (
    HUMAN_OVERSIGHT,
    DecisionId,
    IngestionSyncResponse,
    OversightAction,
    Producer,
    record_inference,
    record_oversight,
)
from carvetrace_sdk._generated import ai_event_pb2


@dataclass
class CapturingClient:
    """Drop-in fake `IngestionClient` recording submit + submit_sync calls."""

    submit_calls: List[Dict[str, Any]] = field(default_factory=list)
    sync_calls: List[Dict[str, Any]] = field(default_factory=list)
    stub_event_hash_hex: str = "ab" * 32  # 64-char hex of 32 bytes

    def submit(self, **kwargs):
        self.submit_calls.append(dict(kwargs))
        return None

    def submit_sync(self, **kwargs):
        self.sync_calls.append(dict(kwargs))
        return IngestionSyncResponse(
            status="WRITTEN",
            http_code=200,
            event_hash_hex=self.stub_event_hash_hex,
            idempotency_token=kwargs["idempotency_token"].hex(),
        )


def test_record_inference_sync_returns_event_hash() -> None:
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    decision_id, resp = record_inference(
        producer,
        model_id="credit-risk-v3",
        model_version_hash=bytes(range(32)),
        input_hash_hex="abc",
        decision="APPROVE",
        confidence=0.9,
        subject_pseudonym="sub",
        sync=True,
    )
    assert isinstance(resp, IngestionSyncResponse)
    assert resp.written is True
    assert resp.event_hash_hex == "ab" * 32
    assert resp.event_hash_bytes is not None
    assert len(resp.event_hash_bytes) == 32
    # Same dedup-gate-shared idempotency token shape as async path.
    assert len(client.sync_calls) == 1
    assert len(client.submit_calls) == 0
    assert len(client.sync_calls[0]["idempotency_token"]) == 32
    assert client.sync_calls[0]["event_type"] == "ai.inference"


def test_record_oversight_populates_inference_event_hash() -> None:
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    decision_id = DecisionId("ct-pair-x")
    inference_hash = bytes(range(32))  # 32-byte hash from a (real or stub) sync response

    resp = record_oversight(
        producer,
        decision_id=decision_id,
        reviewer_id="reviewer-1",
        action=OversightAction.APPROVE,
        rationale="Audited the inputs, decision is reasonable.",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=inference_hash,
    )
    assert resp is None  # capturing client's submit returns None
    assert len(client.submit_calls) == 1
    payload = client.submit_calls[0]["payload"]

    # Round-trip the proto and confirm the hash landed in the right field.
    parsed = ai_event_pb2.HumanOversightEvent()
    parsed.ParseFromString(payload)
    assert parsed.inference_event_hash == inference_hash, (
        "HumanOversightEvent.inference_event_hash MUST carry the bytes the caller "
        "supplied — this is the cryptographic correlation field for AI Act Article 14"
    )
    # Soft-correlation rationale prefix still present (we keep both for verifier
    # convenience ; the hash field is authoritative).
    assert parsed.rationale.startswith("decision_id=ct-pair-x\n")


def test_schema_hash_remains_c1b7abe5_regardless_of_field_population() -> None:
    """H2 anti-regression : populating inference_event_hash MUST NOT drift the schema_hash.

    The schema_hash is computed from the message DESCRIPTOR, not field values. The
    descriptor describes the message SHAPE ; field population changes the payload bytes
    (= preimage) but NOT the descriptor.

    Pinned hex captured from a live Java engine running carvetrace-protocol 0.3.0-SNAPSHOT
    on 2026-05-21. Any drift here means either the .proto changed (intentional → update
    the constant in schema_hashes.py + Java side) OR the descriptor encoding changed
    (protoc upgrade → re-validate cross-impl byte-identity)."""
    populated = ai_event_pb2.HumanOversightEvent(
        inference_event_hash=bytes(range(32)),
        reviewer_id="r",
        action=OversightAction.APPROVE,
        rationale="ok",
        reviewer_key_fingerprint=bytes(32),
    )
    empty = ai_event_pb2.HumanOversightEvent(
        inference_event_hash=b"",
        reviewer_id="r",
        action=OversightAction.APPROVE,
        rationale="ok",
        reviewer_key_fingerprint=bytes(32),
    )
    # The payload bytes ARE different — that's the whole point of populating the field.
    assert populated.SerializeToString() != empty.SerializeToString()

    # But the schema_hash MUST be identical (descriptor-derived, not value-derived).
    descriptor_proto = descriptor_pb2.DescriptorProto()
    ai_event_pb2.HumanOversightEvent.DESCRIPTOR.CopyToProto(descriptor_proto)
    schema_hash = hashlib.sha256(descriptor_proto.SerializeToString()).hexdigest()
    assert (
        schema_hash == "c1b7abe5c79bd169d8ac747234d0b8dafc9bce9e266a89fd733b9f2d0914c531"
    ), (
        "HumanOversightEvent schema_hash drifted from the canonical Java value : "
        f"got {schema_hash}, expected c1b7abe5... — H2 contract broken"
    )
    # And it MUST equal the constant the SDK exports.
    assert schema_hash == HUMAN_OVERSIGHT.hex()


def test_sync_and_async_submit_mutually_exclusive() -> None:
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    with pytest.raises(ValueError, match="mutually exclusive"):
        record_inference(
            producer,
            model_id="m",
            model_version_hash=bytes(32),
            input_hash_hex="abc",
            decision="X",
            confidence=0.5,
            subject_pseudonym="s",
            sync=True,
            async_submit=True,
        )
