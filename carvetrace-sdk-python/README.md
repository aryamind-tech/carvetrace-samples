# carvetrace-sdk-python

Thin Python client for the CarveTrace v0.4 service-mode ingestion endpoint.

The SDK builds AI Act audit events (`AiInferenceEvent`, `HumanOversightEvent`) and POSTs
them to a running [`carvetrace-service-ingestion`](../carvetrace-service-ingestion/) instance.
It does NOT sign, hash a preimage, or implement any chain logic — those live in the Java
engine. The SDK is pure transport + ergonomics.

## Install (local dev)

```bash
pip install -e carvetrace-samples/carvetrace-sdk-python
```

## Quick example

```python
from carvetrace_sdk import (
    IngestionClient, OversightAction, record_inference, record_oversight,
    sha256_input,
)

with IngestionClient("http://localhost:8080") as client:
    # AI model produces a decision …
    decision_id, resp = record_inference(
        client,
        model_id="credit-risk-v3",
        model_version_hash=sha256_input(model_artifact_bytes).encode().fromhex(...),
        input_hash_hex=sha256_input("opaque-subject-pseudonym-xyz"),
        decision="APPROVE",
        confidence=0.93,
        subject_pseudonym="sub-abc",
        reason_codes=["high_income", "good_credit_history"],
    )
    assert resp.buffered  # 202 from /ingest

    # … a human reviews it later …
    record_oversight(
        client,
        decision_id=decision_id,
        reviewer_id="reviewer-7",
        action=OversightAction.APPROVE,
        rationale="Looked at the inputs, decision is reasonable.",
        reviewer_key_fingerprint=reviewer_pubkey_sha256_bytes,
    )
```

## Async / fire-and-forget

Pass `async_submit=True` to either helper. Returns a `concurrent.futures.Future[IngestionResponse]`
so the model's decision path is not blocked by the HTTP round-trip.

```python
decision_id, future = record_inference(client, ..., async_submit=True)
# … do something else …
resp = future.result(timeout=5)
```

## Schema-hash alignment

The SDK uses protoc-generated classes from the same `.proto` definitions the Java engine
consumes. Schema hashes are computed at module import via
`SHA-256(MessageClass.DESCRIPTOR.CopyToProto().SerializeToString())` and verified byte-for-byte
against canonical hex constants captured from a running Java engine (`LifecycleSchemaHashes`).
If a `.proto` change or a protoc upgrade ever drifts Python's computed hash, module import
fails loudly with a clear message instead of silently writing orphan events.

Run the alignment test : `pytest tests/test_schema_hash_alignment.py`.

## GDPR / PII

`AiInferenceEvent.input_data_reference` is marked `@PII` in the proto schema and MUST be
pseudonymized before write. Use `sha256_pseudonym(value, salt=...)` for inputs from an
enumerable space (national-ID numbers, account numbers, postcodes) ; the salt is a
per-deployment secret that prevents a verifier without the key from reversing the pseudonym
by exhaustive search.

## Decision-ID correlation — H2 cryptographic correlation (default for AI Act Article 14)

The proto's `HumanOversightEvent.inference_event_hash` field is the canonical cryptographic
link between inference and oversight events — the 32-byte chain hash of the inference
event. To populate it, the SDK supports a **synchronous** ingestion path :

```python
# Inference : sync=True calls POST /ingest-sync and returns the chain event hash.
decision_id, sync_resp = record_inference(
    client,
    model_id="credit-risk-v3",
    model_version_hash=..., input_hash_hex=...,
    decision="APPROVE", confidence=0.93, subject_pseudonym="sub-1",
    sync=True,
)
assert sync_resp.written  # status == "WRITTEN"
inference_hash = sync_resp.event_hash_bytes  # 32-byte chain hash

# Oversight : populate inference_event_hash with the inference's chain hash.
record_oversight(
    client,
    decision_id=decision_id,
    reviewer_id="reviewer-7",
    action=OversightAction.APPROVE,
    rationale="Reviewed; decision is reasonable.",
    reviewer_key_fingerprint=reviewer_pubkey_sha256_bytes,
    inference_event_hash=inference_hash,  # cryptographic link
)
```

The sync path goes through the **same dedup gate** as the async path — both call
`RocksDbProducerContext.writeEvent` server-side, and the gate lives INSIDE that
method. A redelivery of the same idempotency token (sync OR async, in either order)
returns `DEDUPLICATED` with the original event's hash ; the chain holds at most one
event per token.

### When to use sync vs async

- **Sync** (`sync=True`, POSTs `/ingest-sync`) : when the client intends to record a
  human-oversight event for this inference and needs the chain hash to populate
  `inference_event_hash`. Low-volume / high-criticality decisions.
- **Async** (default, POSTs `/ingest`) : high-throughput ingestion where the chain
  hash is not needed at submission time. The decision_id soft-correlation (carried in
  `input_data_reference` + `rationale` text fields) is still produced for verifier
  convenience.

Both paths produce events with stable schema_hash (`AI_INFERENCE` and `HUMAN_OVERSIGHT`
constants) verified at module import. Populating `inference_event_hash` does NOT drift
the schema_hash (the descriptor describes the message SHAPE, not field values) — pinned
by `tests/test_sync_correlation.py::test_schema_hash_remains_c1b7abe5_regardless_of_field_population`.

## Regenerating protos

After a `.proto` schema change in the carvetrace-protocol repo :

```bash
PROTOC=/path/to/protoc bash tools/gen_proto.sh
pytest tests/test_schema_hash_alignment.py  # MUST pass before shipping
```

If the alignment test fails after regeneration, re-extract the Java-side canonical hex
from the new `LifecycleSchemaHashes` constants and update `tests/test_schema_hash_alignment.py`
+ `carvetrace_sdk/schema_hashes.py`.
