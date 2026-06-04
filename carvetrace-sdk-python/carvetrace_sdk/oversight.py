# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
`record_oversight` helper — builds a HumanOversightEvent and POSTs it to /ingest.

Article 14 first-class binding (Piece 2, 2026-06-03) : the `inference_event_hash`
field carries the REAL 32-byte chain hash of the inference event ; the binding is
asserted by the cross-impl `OversightBindingVerifier` (Java + WASM) shipped under
Piece 1. Callers must hand the hash in — there is no silent default. The canonical
patterns are :

    decision_id, sync_resp = record_inference(producer, ..., sync=True)
    record_oversight(producer, ..., decision_id=decision_id,
                     inference_event_hash=sync_resp)              # ← natural

    # OR, when the caller already holds the bytes (e.g. the FastAPI sidecar
    # decoding a hex string from a JSON request body) :
    record_oversight(producer, ..., inference_event_hash=hash_bytes)

    # OR, for legitimately-unbound oversight (legacy soft-correlation only) :
    from carvetrace_sdk import UNBOUND_OVERSIGHT
    record_oversight(producer, ..., inference_event_hash=UNBOUND_OVERSIGHT)

The legacy soft-correlation rationale prefix (`decision_id=ct-uuid\\n<reviewer
rationale>`) is STILL emitted as a convenience for log-readers ; the cryptographic
binding field is what the verifier consults. Soft-correlation alone (the
UNBOUND_OVERSIGHT path) will FAIL Piece 1's binding verifier — by design.
"""

from __future__ import annotations

import enum
import hashlib
import time
from typing import Optional, Union

from carvetrace_sdk._generated import ai_event_pb2
from carvetrace_sdk.client import IngestionSyncResponse
from carvetrace_sdk.decision_id import DecisionId
from carvetrace_sdk.pii import Producer
from carvetrace_sdk.schema_hashes import HUMAN_OVERSIGHT, derive_and_assert


class OversightAction(enum.IntEnum):
    """Mirror of the proto OversightAction enum (ai_event.proto)."""

    UNSPECIFIED = 0
    APPROVE = 1
    OVERRIDE = 2
    ESCALATE = 3
    DEFER = 4


class _UnboundOversight:
    """Sentinel type for the explicit-opt-out path.

    Singleton via :data:`UNBOUND_OVERSIGHT`. The class is private so callers don't
    accidentally pass a fresh instance — there is exactly one valid value.
    """

    __slots__ = ()

    def __repr__(self) -> str:  # pragma: no cover - trivial
        return "UNBOUND_OVERSIGHT"


#: Loud opt-out sentinel for callers that legitimately do not have an inference
#: chain hash to bind to (e.g. retrofitting oversight on a legacy log that pre-dates
#: sync ingest, or experimental flows where the inference is still in flight).
#: Passing this value makes the oversight UNBOUND — Piece 1's verifier will
#: REJECT it. The sentinel must be referenced explicitly ; importing it is the
#: code-review signal that the caller has accepted that consequence.
UNBOUND_OVERSIGHT = _UnboundOversight()


def _coerce_inference_event_hash(
    value: Union[bytes, bytearray, memoryview, IngestionSyncResponse, _UnboundOversight],
) -> bytes:
    """Normalise the three accepted input shapes into the proto field bytes.

    Returns ``b""`` ONLY when the caller explicitly passed :data:`UNBOUND_OVERSIGHT`.
    For raw bytes / IngestionSyncResponse the result is the 32-byte chain hash
    (rejecting wrong length loudly so a 64-char-hex-string-by-mistake fails at
    call time, not at verify time).
    """
    if value is UNBOUND_OVERSIGHT:
        return b""
    if isinstance(value, IngestionSyncResponse):
        h = value.event_hash_bytes
        if h is None:
            raise ValueError(
                "inference_event_hash=<IngestionSyncResponse> with no event_hash_hex "
                "(was the inference's /ingest-sync call an error response?) — cannot "
                "bind the oversight ; either re-run record_inference(sync=True) or "
                "pass UNBOUND_OVERSIGHT to opt out explicitly"
            )
        if len(h) != 32:
            raise ValueError(
                f"inference_event_hash from IngestionSyncResponse must be 32 bytes "
                f"(got {len(h)}) — corrupted server response?"
            )
        return h
    if isinstance(value, (bytes, bytearray, memoryview)):
        h = bytes(value)
        if len(h) != 32:
            raise ValueError(
                f"inference_event_hash must be exactly 32 bytes (got {len(h)}) — if "
                "you meant the opt-out path, pass UNBOUND_OVERSIGHT instead of "
                "b'' or a wrong-length value"
            )
        return h
    raise TypeError(
        "inference_event_hash must be 32 raw bytes, an IngestionSyncResponse, or "
        f"UNBOUND_OVERSIGHT (got {type(value).__name__}). The silent b'' default was "
        "removed in Piece 2 (2026-06-03) — see carvetrace_sdk.oversight module "
        "docstring for the three canonical patterns."
    )


def record_oversight(
    producer: Producer,
    *,
    decision_id: DecisionId,
    reviewer_id: str,
    action: OversightAction,
    rationale: str,
    reviewer_key_fingerprint: bytes,
    inference_event_hash: Union[
        bytes, bytearray, memoryview, IngestionSyncResponse, _UnboundOversight
    ],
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
      decision_id               : the decision id returned by `record_inference` — kept
                                  alongside the cryptographic hash as a human-readable
                                  correlation aid in the oversight rationale prefix.
                                  NOT a substitute for the binding ; the binding is
                                  ``inference_event_hash``.
      reviewer_id               : human reviewer's id (@PII per proto schema).
      action                    : APPROVE / OVERRIDE / ESCALATE / DEFER.
      rationale                 : the reviewer's reasoning. The SDK prepends a
                                  `decision_id=...\\n` correlation line for log readers
                                  (the cryptographic binding is the proto field).
      reviewer_key_fingerprint  : 32-byte SHA-256 of the reviewer's signing public key.
                                  Identifies the reviewer cryptographically.
      inference_event_hash      : REQUIRED. The cryptographic Article 14 binding to the
                                  inference being overseen. Accepts (1) a 32-byte chain
                                  hash, (2) the IngestionSyncResponse returned by
                                  ``record_inference(..., sync=True)`` — the SDK extracts
                                  ``event_hash_bytes`` from it, OR (3) the sentinel
                                  :data:`UNBOUND_OVERSIGHT` for the explicit opt-out
                                  (legitimate when the caller has no hash to bind to,
                                  but the resulting event will be REJECTED by Piece 1's
                                  OversightBindingVerifier — that's the contract).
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
    # CARVETRACE.FORGEABILITY Phase D4 (2026-06-04) — Java parity with
    # com.carvetrace.sdk.oversight.OversightEmitter.parseActionStrict (which has no
    # UNSPECIFIED case in its switch). UNSPECIFIED (proto enum default = 0) is the
    # silent fallback when a caller forgets to set the field ; allowing it through
    # would let an honest-looking HumanOversightEvent land on the chain with
    # action=0, which downstream tooling cannot meaningfully classify as APPROVE /
    # OVERRIDE / ESCALATE / DEFER. The Java emitter rejects this at the API
    # boundary ; the Python SDK now matches.
    if action == OversightAction.UNSPECIFIED:
        raise ValueError(
            "action == OversightAction.UNSPECIFIED is not a valid oversight decision — "
            "expected APPROVE, OVERRIDE, ESCALATE, or DEFER. UNSPECIFIED (proto enum "
            "default = 0) is the silent fallback for an unset field ; downstream tooling "
            "cannot classify it as a meaningful Article 14 review verdict. Java parity "
            "with com.carvetrace.sdk.oversight.OversightEmitter.parseActionStrict."
        )
    if action == OversightAction.OVERRIDE and not override_decision:
        raise ValueError("override_decision is required when action == OVERRIDE")
    if len(reviewer_key_fingerprint) != 32:
        raise ValueError(
            f"reviewer_key_fingerprint must be 32 bytes (got {len(reviewer_key_fingerprint)})"
        )
    bound_hash = _coerce_inference_event_hash(inference_event_hash)
    correlated_rationale = f"decision_id={decision_id}\n{rationale}"
    event = ai_event_pb2.HumanOversightEvent(
        inference_event_hash=bound_hash,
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
    # CARVETRACE.FORGEABILITY Phase D3 — derive the schema_hash from the proto instance's
    # descriptor at CALL time and assert byte-equality with HUMAN_OVERSIGHT. Java parity
    # with com.carvetrace.sdk.pro.producer.EventProducer.deriveSchemaHash. The returned
    # bytes ARE what we stamp on the wire — not the module-level constant.
    derived_schema_hash = derive_and_assert(event, HUMAN_OVERSIGHT)
    payload = event.SerializeToString()
    client = producer.client
    idempotency_token = hashlib.sha256(
        f"ai.oversight:{decision_id}:".encode("utf-8") + payload
    ).digest()
    submit_args = dict(
        payload=payload,
        event_type="ai.oversight",
        schema_hash=derived_schema_hash,
        idempotency_token=idempotency_token,
        request_id=str(decision_id),
    )
    if async_submit:
        return client.submit_async(**submit_args)
    return client.submit(**submit_args)
