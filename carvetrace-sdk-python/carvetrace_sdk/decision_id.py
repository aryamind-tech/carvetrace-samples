# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
Decision-ID correlation for linking an AI inference event with a downstream
human-oversight event.

v0.4 contract limitation
------------------------
The protobuf schema's `HumanOversightEvent.inference_event_hash` field is the canonical
cryptographic link between inference and oversight events. It must be the 32-byte chain
hash of the inference event, which the Java engine computes AFTER signing — the client
does not know it at submission time (the /ingest endpoint is async ; it returns 202 before
the drain processes the record).

For v0.4 the SDK supports a SOFTER correlation : a client-generated `decision_id` carried
in both events' payload-side fields (the inference event's `input_data_reference`, the
oversight event's `rationale`). Verifiers reconstruct pairs by matching on this string,
not on the chain hash.

Full cryptographic chain-hash correlation is a planned follow-up that requires a
synchronous-mode ingestion endpoint (or a /events/{idempotencyToken} lookup) on the
service side — see PHASE 7+ in the work order.
"""

import uuid


def new_decision_id(prefix: str = "ct") -> "DecisionId":
    """Generate a fresh decision-id. Format : `<prefix>-<uuid4>` — the prefix makes ID
    provenance recognisable in logs, the UUID is random-128-bit collision-free."""
    return DecisionId(f"{prefix}-{uuid.uuid4()}")


class DecisionId(str):
    """A thin string subclass for clarity at call sites — same semantics as `str`."""

    __slots__ = ()
