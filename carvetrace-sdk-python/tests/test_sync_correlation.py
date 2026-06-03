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
    UNBOUND_OVERSIGHT,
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


# ----------------------------------------------------------------------------
# Piece 2 (Article 14 first-class default, 2026-06-03) — `inference_event_hash`
# is now REQUIRED. The polymorphic input accepts bytes, an IngestionSyncResponse
# (auto-extracts the chain hash — the natural round-trip pattern), or the loud
# opt-out sentinel UNBOUND_OVERSIGHT.
# ----------------------------------------------------------------------------


def test_record_oversight_accepts_sync_response_directly_and_binds_real_hash() -> None:
    """Round-trip pattern : record_inference(sync=True) → IngestionSyncResponse →
    record_oversight(inference_event_hash=resp). The SDK extracts
    event_hash_bytes and writes it into the proto. Caller never touches bytes."""
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    decision_id, sync_resp = record_inference(
        producer,
        model_id="credit-risk-v3",
        model_version_hash=bytes(range(32)),
        input_hash_hex="abc",
        decision="APPROVE",
        confidence=0.9,
        subject_pseudonym="sub",
        sync=True,
    )
    expected_hash = sync_resp.event_hash_bytes
    assert expected_hash is not None and len(expected_hash) == 32

    record_oversight(
        producer,
        decision_id=decision_id,
        reviewer_id="reviewer-1",
        action=OversightAction.APPROVE,
        rationale="Looks reasonable.",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=sync_resp,  # <-- response object, not bytes
    )
    payload = client.submit_calls[0]["payload"]
    parsed = ai_event_pb2.HumanOversightEvent()
    parsed.ParseFromString(payload)
    assert parsed.inference_event_hash == expected_hash, (
        "record_oversight MUST extract event_hash_bytes from IngestionSyncResponse "
        "and write it into HumanOversightEvent.inference_event_hash — Piece 2 default"
    )


def test_record_oversight_requires_inference_event_hash_kwarg() -> None:
    """Piece 2 : the silent b'' default is GONE. A call without
    inference_event_hash raises TypeError — Python's standard 'missing required
    keyword' error."""
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    with pytest.raises(TypeError, match="inference_event_hash"):
        record_oversight(
            producer,
            decision_id=DecisionId("ct-no-hash"),
            reviewer_id="r",
            action=OversightAction.APPROVE,
            rationale="r",
            reviewer_key_fingerprint=bytes(32),
            # inference_event_hash deliberately missing
        )


def test_unbound_oversight_sentinel_opts_out_explicitly() -> None:
    """The loud opt-out path. The proto field comes out empty, the binding
    verifier will reject the resulting event — that's the documented contract.
    A caller writing this line has acknowledged the consequence."""
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    record_oversight(
        producer,
        decision_id=DecisionId("ct-legacy-flow"),
        reviewer_id="r",
        action=OversightAction.APPROVE,
        rationale="r",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=UNBOUND_OVERSIGHT,
    )
    payload = client.submit_calls[0]["payload"]
    parsed = ai_event_pb2.HumanOversightEvent()
    parsed.ParseFromString(payload)
    assert parsed.inference_event_hash == b"", (
        "UNBOUND_OVERSIGHT must produce an empty inference_event_hash — the "
        "binding verifier rejects this, by design"
    )


def test_record_oversight_rejects_wrong_length_bytes_loudly() -> None:
    """A 64-char hex string handed in as bytes-by-mistake (a common sidecar
    bug) must FAIL at call time, not silently produce an unbinding event."""
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    with pytest.raises(ValueError, match="exactly 32 bytes"):
        record_oversight(
            producer,
            decision_id=DecisionId("ct-wrong-len"),
            reviewer_id="r",
            action=OversightAction.APPROVE,
            rationale="r",
            reviewer_key_fingerprint=bytes(32),
            inference_event_hash=b"\xab" * 64,  # 64 bytes — wrong length
        )


def test_sidecar_pattern_still_works_unchanged() -> None:
    """Regression guard for /tmp/n8n-spike/sidecar-spike/sidecar.py:251,265.
    The sidecar decodes a hex string to bytes and passes them via the
    inference_event_hash kwarg. This MUST keep working after the Piece 2 flip
    — the keyword name + bytes-accepting path are preserved."""
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    # Mimic exactly the sidecar's bytes.fromhex(req.inference_event_hash_hex) :
    inference_hash = bytes.fromhex("ab" * 32)
    record_oversight(
        producer,
        decision_id=DecisionId("ct-sidecar-1"),
        reviewer_id="reviewer-1",
        action=OversightAction.APPROVE,
        rationale="ok",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=inference_hash,
    )
    payload = client.submit_calls[0]["payload"]
    parsed = ai_event_pb2.HumanOversightEvent()
    parsed.ParseFromString(payload)
    assert parsed.inference_event_hash == inference_hash, (
        "the existing sidecar caller pattern (bytes kwarg) MUST still bind correctly"
    )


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
