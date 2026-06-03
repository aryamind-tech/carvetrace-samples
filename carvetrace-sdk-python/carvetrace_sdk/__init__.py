# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
carvetrace_sdk — thin Python client for the CarveTrace service-mode ingestion endpoint.

The SDK builds AI Act audit-event protos (AiInferenceEvent, HumanOversightEvent) and POSTs
them to a running `carvetrace-service-ingestion` instance. It is intentionally THIN : it does
not sign, hash a preimage, or implement any chain logic. Those live in the Java engine
(RocksDbProducerContext.writeEvent). The SDK is pure transport + ergonomics.

Preimage statement
------------------
The proto bytes the SDK builds ARE the preimage the server-side engine signs and hashes. The
SDK MUST produce proto bytes byte-identical to what the Java engine expects. This is enforced
by :

1. Using protoc-generated classes from the same `.proto` definitions the Java engine consumes
   (vendored under `carvetrace_sdk._generated`).
2. A schema_hash alignment test (`tests/test_schema_hash_alignment.py`) that confirms
   Python's `SHA-256(MessageClass.DESCRIPTOR.CopyToProto().SerializeToString())` matches the
   Java engine's `LifecycleSchemaHashes.AI_INFERENCE` byte-for-byte. Byte-identity confirmed
   2026-05-21.

If you regenerate the protos, RE-RUN the alignment test before publishing.
"""

from carvetrace_sdk.client import IngestionClient, IngestionResponse, IngestionSyncResponse
from carvetrace_sdk.decision_id import DecisionId, new_decision_id
from carvetrace_sdk.inference import record_inference
from carvetrace_sdk.input_hash import sha256_input, sha256_pseudonym
from carvetrace_sdk.oversight import (
    UNBOUND_OVERSIGHT,
    OversightAction,
    record_oversight,
)
from carvetrace_sdk.pii import PiiUnacknowledgedError, Producer, Pseudonymizer
from carvetrace_sdk.schema_hashes import AI_INFERENCE, HUMAN_OVERSIGHT

__all__ = [
    "IngestionClient",
    "IngestionResponse",
    "IngestionSyncResponse",
    "DecisionId",
    "new_decision_id",
    "record_inference",
    "record_oversight",
    "OversightAction",
    "UNBOUND_OVERSIGHT",
    "PiiUnacknowledgedError",
    "Producer",
    "Pseudonymizer",
    "sha256_input",
    "sha256_pseudonym",
    "AI_INFERENCE",
    "HUMAN_OVERSIGHT",
]
__version__ = "0.5.0"
