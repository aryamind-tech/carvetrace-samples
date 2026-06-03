#!/usr/bin/env python3
# Copyright (c) 2026 Aryamind SARL
# Apache License, Version 2.0
"""
Piece 2 acceptance smoke — proves that a HumanOversightEvent produced by the
Python SDK's NEW default (`inference_event_hash` = the IngestionSyncResponse
from record_inference(sync=True)) verifies as bound under Piece 1's Java
OversightBindingVerifier.

We build the same envelope wire layout the H2 harness orchestrator uses
(CarveEventEnvelopeCodec.java:32-47, length-prefixed per RawEventsExporter.java:130-142)
then pipe the stream to the OversightBindingHarnessMain CLI shipped at
carvetrace-verify@7688214.

Required env vars :
  JAVA_CP   classpath/jar with com.carvetrace.verify.chain.OversightBindingHarnessMain
            (typically carvetrace-verify/target/carvetrace-verify-0.3.0-SNAPSHOT-cli.jar)
"""

from __future__ import annotations

import json
import os
import struct
import subprocess
import sys
from dataclasses import dataclass, field
from typing import Any, Dict, List

# --- bootstrap the SDK on the import path (script lives in tools/, not on PYTHONPATH) ---
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))

from carvetrace_sdk import (
    UNBOUND_OVERSIGHT,
    AI_INFERENCE,
    HUMAN_OVERSIGHT,
    DecisionId,
    IngestionSyncResponse,
    OversightAction,
    Producer,
    record_inference,
    record_oversight,
)


@dataclass
class CapturingClient:
    """Drop-in fake `IngestionClient` recording submit + submit_sync calls."""

    submit_calls: List[Dict[str, Any]] = field(default_factory=list)
    sync_calls: List[Dict[str, Any]] = field(default_factory=list)
    stub_event_hash_hex: str = "deadbeef" * 8  # 64 hex chars = 32 bytes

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


def envelope_record(
    event_hash: bytes, parent_hash: bytes, schema_hash: bytes, payload: bytes
) -> bytes:
    assert len(event_hash) == 32 and len(parent_hash) == 32 and len(schema_hash) == 32
    return (
        bytes([1])
        + struct.pack(">Q", 0)
        + event_hash
        + parent_hash
        + schema_hash
        + bytes(32)
        + struct.pack(">I", len(payload))
        + payload
        + struct.pack(">I", 0)
        + struct.pack(">I", 0)
    )


def frame(records):
    out = bytearray()
    for r in records:
        out += struct.pack(">I", len(r))
        out += r
    return bytes(out)


def run_java(events_bytes: bytes) -> dict:
    proc = subprocess.run(
        [
            "java",
            "-cp",
            os.environ["JAVA_CP"],
            "com.carvetrace.verify.chain.OversightBindingHarnessMain",
        ],
        input=events_bytes,
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(
            f"Java wrapper exit={proc.returncode}, stderr={proc.stderr.decode(errors='replace')}"
        )
    return json.loads(proc.stdout.decode())


def main() -> int:
    if "JAVA_CP" not in os.environ:
        print("ERROR: JAVA_CP env var not set", file=sys.stderr)
        return 2

    print("=== Smoke 1 : record_inference(sync=True) → record_oversight(inference_event_hash=resp) ===")
    print("                (caller never touches bytes — SDK extracts event_hash_bytes automatically)")
    print()
    client = CapturingClient()
    producer = Producer.acknowledge_pii_self_managed(client)
    decision_id, sync_resp = record_inference(
        producer,
        model_id="credit-risk-v3",
        model_version_hash=bytes(range(32)),
        input_hash_hex="abc",
        decision="APPROVE",
        confidence=0.92,
        subject_pseudonym="sub-pseudonym-1",
        sync=True,
    )
    inference_chain_hash = sync_resp.event_hash_bytes
    assert inference_chain_hash is not None and len(inference_chain_hash) == 32
    print(f"  sync response chain hash : {inference_chain_hash.hex()}")
    print(f"  decision_id              : {decision_id}")

    record_oversight(
        producer,
        decision_id=decision_id,
        reviewer_id="reviewer-jean",
        action=OversightAction.APPROVE,
        rationale="Audited inputs, model decision is defensible.",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=sync_resp,  # <-- the SDK round-trips the hash for the caller
    )
    oversight_payload = client.submit_calls[0]["payload"]

    # Parse-back assertion : Piece 2 default ACTUALLY put the bytes in the field.
    from carvetrace_sdk._generated import ai_event_pb2

    parsed = ai_event_pb2.HumanOversightEvent()
    parsed.ParseFromString(oversight_payload)
    assert parsed.inference_event_hash == inference_chain_hash, (
        "Piece 2 default failed : oversight proto did NOT carry the round-trip hash. "
        f"got {parsed.inference_event_hash.hex()}, expected {inference_chain_hash.hex()}"
    )
    print(f"  oversight proto field    : {parsed.inference_event_hash.hex()}")
    print(f"  ✓ HumanOversightEvent.inference_event_hash carries the REAL chain hash by default")
    print()

    print("=== Smoke 2 : Piece 1's OversightBindingVerifier on the Python-produced event ===")
    # Build the inference envelope using the SAME hash record_inference's sync response
    # claimed for the chain event ; the Java engine would have computed this hash on
    # the real chain, but for a smoke we own both sides of the round-trip.
    inference_payload = client.sync_calls[0]["payload"]
    stream = frame(
        [
            envelope_record(
                inference_chain_hash, bytes(32), AI_INFERENCE, inference_payload
            ),
            envelope_record(
                # Oversight hash is opaque to the binding check ; only the schema_hash
                # + the payload-encoded inference_event_hash matter.
                bytes(b"\x01" * 32),
                inference_chain_hash,
                HUMAN_OVERSIGHT,
                oversight_payload,
            ),
        ]
    )
    verdict = run_java(stream)
    print(f"  Java OversightBindingHarnessMain verdict : {verdict}")
    assert verdict == {"oversight_count": 1, "verdict": "VERIFIED"}, (
        f"acceptance test FAILED : expected VERIFIED (oversight_count=1), got {verdict}"
    )
    print("  ✓ Python-produced oversight event VERIFIED under Piece 1's Java verifier")
    print()

    print("=== Smoke 3 : sidecar caller pattern (bytes kwarg) still binds + verifies ===")
    # Mimic exactly the FastAPI sidecar at /tmp/n8n-spike/sidecar-spike/sidecar.py:251-265 :
    # decode hex from request body, pass bytes to record_oversight.
    client2 = CapturingClient()
    producer2 = Producer.acknowledge_pii_self_managed(client2)
    sidecar_inference_hash = bytes.fromhex("ab" * 32)  # 32 bytes
    record_oversight(
        producer2,
        decision_id=DecisionId("ct-sidecar-x"),
        reviewer_id="reviewer-sidecar",
        action=OversightAction.APPROVE,
        rationale="Sidecar-driven review.",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=sidecar_inference_hash,  # <-- the existing sidecar pattern
    )
    sidecar_oversight_payload = client2.submit_calls[0]["payload"]
    parsed2 = ai_event_pb2.HumanOversightEvent()
    parsed2.ParseFromString(sidecar_oversight_payload)
    assert parsed2.inference_event_hash == sidecar_inference_hash
    print(f"  sidecar pattern binds : {parsed2.inference_event_hash.hex()}")

    sidecar_stream = frame(
        [
            envelope_record(
                sidecar_inference_hash, bytes(32), AI_INFERENCE, b"\x08\x01"
            ),  # stub inference payload — binding verifier doesn't care about contents
            envelope_record(
                bytes(b"\x02" * 32),
                sidecar_inference_hash,
                HUMAN_OVERSIGHT,
                sidecar_oversight_payload,
            ),
        ]
    )
    sidecar_verdict = run_java(sidecar_stream)
    print(f"  Java verdict : {sidecar_verdict}")
    assert sidecar_verdict == {"oversight_count": 1, "verdict": "VERIFIED"}, (
        f"sidecar pattern regressed : expected VERIFIED, got {sidecar_verdict}"
    )
    print("  ✓ Sidecar caller pattern verifies — no adaptation needed")
    print()

    print("=== Smoke 4 (bonus) : UNBOUND_OVERSIGHT sentinel deliberately FAILS Piece 1 ===")
    client3 = CapturingClient()
    producer3 = Producer.acknowledge_pii_self_managed(client3)
    record_oversight(
        producer3,
        decision_id=DecisionId("ct-unbound"),
        reviewer_id="r",
        action=OversightAction.APPROVE,
        rationale="legacy flow",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=UNBOUND_OVERSIGHT,
    )
    unbound_payload = client3.submit_calls[0]["payload"]
    unbound_stream = frame(
        [
            envelope_record(
                bytes(b"\x03" * 32), bytes(32), HUMAN_OVERSIGHT, unbound_payload
            ),
        ]
    )
    unbound_verdict = run_java(unbound_stream)
    print(f"  Java verdict : {unbound_verdict}")
    assert unbound_verdict["verdict"] == "FAILED", (
        f"UNBOUND_OVERSIGHT path should FAIL the binding verifier, got {unbound_verdict}"
    )
    assert unbound_verdict["failure_category"] == "EMPTY_HASH", (
        f"UNBOUND_OVERSIGHT should categorise as EMPTY_HASH, got {unbound_verdict}"
    )
    print(
        "  ✓ UNBOUND_OVERSIGHT path produces an event the binding verifier "
        "REJECTS (failure_category=EMPTY_HASH) — by design"
    )
    print()

    print("ALL 4 SMOKES PASS — Piece 2 acceptance closed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
