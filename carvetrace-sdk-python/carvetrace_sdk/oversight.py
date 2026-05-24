# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
`record_oversight` helper — builds a HumanOversightEvent and POSTs it to /ingest.

v0.4 soft-correlation : the `inference_event_hash` field is left empty (the client
cannot know the chain hash because /ingest is async). Verifiers pair the events by
matching `decision_id` carried in :

  AiInferenceEvent.input_data_reference  →  "input_hash=...;decision_id=ct-uuid"
  HumanOversightEvent.rationale          →  "decision_id=ct-uuid\\n<reviewer rationale>"

Full cryptographic chain-hash correlation is a planned follow-up — see
decision_id.py docstring and the Phase 7+ note in the work order.
"""

from __future__ import annotations

import enum
import hashlib
import time
from typing import Optional

from carvetrace_sdk._generated import ai_event_pb2
from carvetrace_sdk.decision_id import DecisionId
from carvetrace_sdk.pii import Producer
from carvetrace_sdk.schema_hashes import HUMAN_OVERSIGHT


class OversightAction(enum.IntEnum):
    """Mirror of the proto OversightAction enum (ai_event.proto)."""

    UNSPECIFIED = 0
    APPROVE = 1
    OVERRIDE = 2
    ESCALATE = 3
    DEFER = 4


def record_oversight(
    producer: Producer,
    *,
    decision_id: DecisionId,
    reviewer_id: str,
    action: OversightAction,
    rationale: str,
    reviewer_key_fingerprint: bytes,
    inference_event_hash: bytes = b"",
    override_decision: str = "",
    reviewer_signature: bytes = b"",
    reviewed_hlc: Optional[int] = None,
    async_submit: bool = False,
):
    """Record a human oversight verdict for a previously-recorded AI inference.

    Args :
      producer                  : a `Producer` wrapping the `IngestionClient` with a
                                  declared PII posture (see `carvetrace_sdk.pii.Producer`).
                                  The producer either supplies a `Pseudonymizer` (SDK
                                  auto-pseudonymizes ``reviewer_id`` before serialization)
                                  or declares ``pii_self_managed=True``.
      decision_id               : the decision id returned by `record_inference` — pairs
                                  this oversight event with that inference.
      reviewer_id               : human reviewer's id (@PII per proto schema).
      action                    : APPROVE / OVERRIDE / ESCALATE / DEFER.
      rationale                 : the reviewer's reasoning. The SDK prepends a
                                  `decision_id=...\\n` correlation line for downstream
                                  pairing in v0.4.
      reviewer_key_fingerprint  : 32-byte SHA-256 of the reviewer's signing public key.
                                  Identifies the reviewer cryptographically.
      inference_event_hash      : optional — 32-byte chain hash of the inference event.
                                  Leave empty in v0.4 (the client doesn't yet learn it ;
                                  see oversight.py module docstring).
      override_decision         : required iff action == OVERRIDE.
      reviewer_signature        : optional — ECDSA over a reviewer-defined preimage.
                                  Not validated by the engine.
      reviewed_hlc              : optional caller-supplied HLC ; defaults to wall clock.
      async_submit              : fire-and-forget if True.

    Returns :
      `IngestionResponse` for sync, `Future[IngestionResponse]` for async.
    """
    if not isinstance(action, OversightAction):
        raise TypeError("action must be a carvetrace_sdk.OversightAction")
    if action == OversightAction.OVERRIDE and not override_decision:
        raise ValueError("override_decision is required when action == OVERRIDE")
    if len(reviewer_key_fingerprint) != 32:
        raise ValueError(
            f"reviewer_key_fingerprint must be 32 bytes (got {len(reviewer_key_fingerprint)})"
        )
    if inference_event_hash and len(inference_event_hash) != 32:
        raise ValueError(
            f"inference_event_hash if present must be 32 bytes (got {len(inference_event_hash)})"
        )
    correlated_rationale = f"decision_id={decision_id}\n{rationale}"
    event = ai_event_pb2.HumanOversightEvent(
        inference_event_hash=inference_event_hash,
        reviewer_id=reviewer_id,
        action=int(action),
        override_decision=override_decision,
        rationale=correlated_rationale,
        reviewed_hlc=int(
            reviewed_hlc if reviewed_hlc is not None else time.time_ns() // 1_000_000
        ),
        reviewer_key_fingerprint=reviewer_key_fingerprint,
        reviewer_signature=reviewer_signature,
    )
    # B-fail-loud : apply the producer's declared PII posture before serialization.
    event = producer.prepare(event)
    payload = event.SerializeToString()
    client = producer.client
    idempotency_token = hashlib.sha256(
        f"ai.oversight:{decision_id}:".encode("utf-8") + payload
    ).digest()
    submit_args = dict(
        payload=payload,
        event_type="ai.oversight",
        schema_hash=HUMAN_OVERSIGHT,
        idempotency_token=idempotency_token,
        request_id=str(decision_id),
    )
    if async_submit:
        return client.submit_async(**submit_args)
    return client.submit(**submit_args)
