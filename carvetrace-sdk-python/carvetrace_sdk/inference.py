# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
`record_inference` helper — builds an AiInferenceEvent and POSTs it to /ingest.

Preimage note : the proto bytes produced by `.SerializeToString()` are byte-identical
to what Java's `AiInferenceEvent.toByteArray()` would produce for the same field values
(protobuf3 canonical wire format). That byte sequence IS the payload the server-side
engine signs and hashes. Don't decode / re-encode / canonicalise the bytes between here
and the wire — the SDK passes them straight through `IngestionClient.submit`.
"""

from __future__ import annotations

import hashlib
import time
from typing import Iterable, Optional

from carvetrace_sdk._generated import ai_event_pb2
from carvetrace_sdk.decision_id import DecisionId, new_decision_id
from carvetrace_sdk.pii import Producer
from carvetrace_sdk.schema_hashes import AI_INFERENCE, derive_and_assert


def record_inference(
    producer: Producer,
    *,
    model_id: str,
    model_version_hash: bytes,
    input_hash_hex: str,
    decision: str,
    confidence: float,
    subject_pseudonym: str,
    decision_id: Optional[DecisionId] = None,
    reason_codes: Optional[Iterable[str]] = None,
    context_hash: Optional[bytes] = None,
    inference_hlc: Optional[int] = None,
    input_blob_hash: Optional[bytes] = None,
    governing_policy_hash: Optional[bytes] = None,
    async_submit: bool = False,
    sync: bool = False,
):
    """Record a single AI inference into the CarveTrace chain.

    Args :
      producer           : a `Producer` wrapping the `IngestionClient` with a declared PII
                           posture (see `carvetrace_sdk.pii.Producer`). The producer either
                           supplies a `Pseudonymizer` (SDK auto-pseudonymizes the @PII fields
                           of AiInferenceEvent before serialization) or declares
                           `pii_self_managed=True` (caller pre-pseudonymizes upstream).
      model_id           : human-readable model identifier (e.g. `"credit-risk-v3"`).
      model_version_hash : 32-byte SHA-256 of the model artifact (weights / config). The
                           SDK does not compute this — the caller hashes once at model
                           load time. Use :func:`carvetrace_sdk.input_hash.sha256_input`
                           against the model bytes for v1.
      input_hash_hex     : SHA-256 (hex digest) of the model input. The proto field is
                           tagged @PII — see `input_hash.sha256_pseudonym` for inputs from
                           an enumerable space.
      decision           : the model's decision string (`"APPROVE"`, `"REJECT"`, …).
      confidence         : 0.0 → 1.0 confidence score.
      subject_pseudonym  : pseudonymized subject identifier — already opaque.
      decision_id        : optional correlation id ; if None, a fresh one is generated and
                           returned via the `DecisionId` carried in the inference event's
                           `input_data_reference` (v0.4 soft-correlation contract — see
                           decision_id.py docstring).
      reason_codes       : optional list of model reason codes for this decision.
      context_hash       : optional 32-byte SHA-256 of additional decision context.
      inference_hlc      : optional caller-supplied HLC ; defaults to wall clock millis.
      async_submit       : when True, returns a `Future[IngestionResponse]` instead of
                           blocking. The client's decision path does not wait for the
                           server's 202.
      sync               : H2 — when True, POSTs to `/ingest-sync` instead of `/ingest`.
                           The service writes the event SYNCHRONOUSLY under the writer
                           lock and returns the chain event hash inline. Use this when
                           the caller needs the hash to populate a downstream
                           `HumanOversightEvent.inference_event_hash` (cryptographic
                           correlation per AI Act Article 14). Same dedup gate as the
                           async path — both ultimately call writeEvent which contains
                           the gate. Mutually exclusive with `async_submit=True`.

    Returns :
      a tuple `(decision_id, result)`. `result` is :
        - `IngestionSyncResponse` when sync=True (carries `event_hash_bytes` you pass
          to `record_oversight`).
        - `IngestionResponse` when async_submit=False (default async path, no hash).
        - `Future[IngestionResponse]` when async_submit=True (fire-and-forget).
    """
    if sync and async_submit:
        raise ValueError("`sync` and `async_submit` are mutually exclusive")
    if len(model_version_hash) != 32:
        raise ValueError(
            f"model_version_hash must be 32 bytes (got {len(model_version_hash)}) — "
            "use sha256_input(model_bytes).encode() or compute manually"
        )
    if context_hash is not None and len(context_hash) not in (0, 32):
        raise ValueError(
            f"context_hash must be 32 bytes if present (got {len(context_hash)})"
        )
    # CARVETRACE.LLM.PARITY 2026-06-02 — input_blob_hash + governing_policy_hash carry the F1/F4
    # InferTrust-parity fingerprints. Optional, but when supplied each MUST be 32 bytes (SHA-256).
    # The downstream coverage-report renderer surfaces these in the per-decision dossier ; if the
    # producer doesn't emit them the dossier honestly says nothing (no fabricated values).
    if input_blob_hash is not None and len(input_blob_hash) not in (0, 32):
        raise ValueError(
            f"input_blob_hash must be 32 bytes if present (got {len(input_blob_hash)})"
        )
    if governing_policy_hash is not None and len(governing_policy_hash) not in (0, 32):
        raise ValueError(
            f"governing_policy_hash must be 32 bytes if present "
            f"(got {len(governing_policy_hash)})"
        )
    did = decision_id if decision_id is not None else new_decision_id()
    event = ai_event_pb2.AiInferenceEvent(
        model_id=model_id,
        model_version_hash=model_version_hash,
        # v0.4 soft-correlation : carry the decision_id alongside the input hash so the
        # downstream oversight event can be paired by a verifier. Format keeps a clean
        # prefix so verifiers can extract the id reliably.
        input_data_reference=f"input_hash={input_hash_hex};decision_id={did}",
        decision=decision,
        confidence=float(confidence),
        inference_hlc=int(
            inference_hlc if inference_hlc is not None else time.time_ns() // 1_000_000
        ),
        subject_pseudonym=subject_pseudonym,
        reason_codes=list(reason_codes) if reason_codes is not None else [],
        context_hash=context_hash if context_hash is not None else b"",
        input_blob_hash=input_blob_hash if input_blob_hash is not None else b"",
        governing_policy_hash=(
            governing_policy_hash if governing_policy_hash is not None else b""
        ),
    )
    # B-fail-loud : apply the producer's declared PII posture before serialization. The
    # constructor of Producer already rejects an unconfigured posture, so prepare() either
    # returns the proto unchanged (self-managed) or a pseudonymized copy (with_pseudonymizer).
    event = producer.prepare(event)
    # CARVETRACE.FORGEABILITY Phase D3 — derive the schema_hash from the proto instance's
    # descriptor at CALL time and assert byte-equality with AI_INFERENCE. Java parity with
    # com.carvetrace.sdk.pro.producer.EventProducer.deriveSchemaHash. The returned bytes
    # ARE what we stamp on the wire — not the module-level constant — so a monkey-patched
    # constant cannot drift the on-chain discriminator from the actual proto type.
    derived_schema_hash = derive_and_assert(event, AI_INFERENCE)
    payload = event.SerializeToString()
    client = producer.client
    # Idempotency token : deterministic-per-decision so a redelivery of the same logical
    # decision is absorbed by the chain dedup. Combining decision_id + payload bytes makes
    # the token stable across retries of the same submission but distinct across genuinely
    # new decisions even when other metadata happens to collide.
    idempotency_token = hashlib.sha256(
        f"ai.inference:{did}:".encode("utf-8") + payload
    ).digest()
    if sync:
        # H2 sync path : no request_id (the sync endpoint doesn't use it). Goes through
        # the same dedup gate as async — the server calls the same writeEvent method.
        return did, client.submit_sync(
            payload=payload,
            event_type="ai.inference",
            schema_hash=derived_schema_hash,
            idempotency_token=idempotency_token,
        )
    submit_args = dict(
        payload=payload,
        event_type="ai.inference",
        schema_hash=derived_schema_hash,
        idempotency_token=idempotency_token,
        request_id=str(did),
    )
    if async_submit:
        return did, client.submit_async(**submit_args)
    return did, client.submit(**submit_args)
