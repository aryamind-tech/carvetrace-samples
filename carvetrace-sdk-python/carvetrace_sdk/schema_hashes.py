# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
Schema-hash constants for the CarveTrace events the Python SDK builds.

Mirror of `com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes` on the Java side. The
SDK computes each hash from the Python-side protoc descriptor at module import (same formula
as Java : `SHA-256(DescriptorProto.SerializeToString())`). Both implementations produce
byte-identical bytes — verified by `tests/test_schema_hash_alignment.py` and by the canonical
hex constants below (extracted from a running Java engine 2026-05-21).

The static `_EXPECTED_*_HEX` constants are a defensive belt-and-suspenders : if a protoc
upgrade or a `.proto` source change ever drifts Python's computed hash, module import fails
loudly with a clear message instead of silently writing orphan events the verifier rejects.
"""

import hashlib
from typing import Final

from google.protobuf import descriptor_pb2
from google.protobuf.message import Message

from carvetrace_sdk._generated import ai_event_pb2, lifecycle_event_pb2


class SchemaHashMismatchError(ValueError):
    """Raised when the schema_hash derived from a proto instance's descriptor disagrees
    with the expected constant.

    CARVETRACE.FORGEABILITY Phase D3 (2026-06-04) — Python parity with Java's
    {@code com.carvetrace.sdk.pro.producer.SchemaHashMismatchException}. Pre-D3 the
    Python SDK passed module-level schema_hash constants by name ({@code AI_INFERENCE},
    {@code HUMAN_OVERSIGHT}) ; a caller could mistakenly hand the wrong constant to
    {@code record_inference} / {@code record_oversight} and the wire-stamped
    schema_hash would not match the actual proto type. Module-level import-time
    verification catches Python-vs-Java descriptor drift but does NOT catch
    caller-side constant swaps. D3 derives the hash AT CALL TIME from the proto
    instance being submitted and asserts byte-equality with the expected constant.
    """

    def __init__(self, proto_full_name: str, derived: bytes, expected: bytes):
        super().__init__(
            f"schema_hash mismatch for proto '{proto_full_name}' : "
            f"derived from descriptor = {derived.hex()} but expected = {expected.hex()}. "
            "This is a caller bug : the wrong schema_hash constant was passed to a "
            "record_* helper, or the generated proto descriptor was monkey-patched. "
            "Stamping the event with the mismatched hash would orphan it on the "
            "verifier read path (X-stamped-as-Y refusal)."
        )
        self.proto_full_name = proto_full_name
        self.derived = derived
        self.expected = expected

# Java-side canonical hashes captured 2026-05-21 from
# `com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes` against
# carvetrace-protocol 0.3.0-SNAPSHOT. Update only if the corresponding
# .proto message changes. EXTERNAL_TIME_ANCHOR pinned post-SERVICE_MODE
# TSA-hardening O1 to confirm the proto change to TsaAnchor (in
# carve_report.proto) did NOT touch the chain-event schema_hashes —
# this is the Path A correctness proof.
_EXPECTED_AI_INFERENCE_HEX: Final[str] = (
    # CARVETRACE.LLM.PARITY 2026-06-02 — post-enrichment AI_INFERENCE hash.
    # Pre-enrichment was 00902b99c6634bf573d1971923443d4699409b0e651f68459dd9eb974f09d494.
    "2442b2d878721e9469657a56566b7d8262a5bea984de322e46e14b92bd49bf3a"
)
_EXPECTED_HUMAN_OVERSIGHT_HEX: Final[str] = (
    "c1b7abe5c79bd169d8ac747234d0b8dafc9bce9e266a89fd733b9f2d0914c531"
)
_EXPECTED_EXTERNAL_TIME_ANCHOR_HEX: Final[str] = (
    "12f5a2be65726c0bab19019738c991757517ee01eb24b74dcd6f716101c9a6b0"
)


def _compute_hash(message_class) -> bytes:
    """SHA-256(DescriptorProto.SerializeToString()) — matches Java's
    `SHA-256(descriptor.toProto().toByteArray())` byte-for-byte."""
    proto = descriptor_pb2.DescriptorProto()
    message_class.DESCRIPTOR.CopyToProto(proto)
    return hashlib.sha256(proto.SerializeToString()).digest()


def _verify(name: str, expected_hex: str, computed: bytes) -> bytes:
    if computed.hex() != expected_hex:
        raise RuntimeError(
            f"carvetrace_sdk schema-hash drift detected for {name} :\n"
            f"  computed (Python) : {computed.hex()}\n"
            f"  expected (Java)   : {expected_hex}\n"
            "The Python-generated proto descriptor no longer matches the Java engine's. "
            "Events POSTed with this SDK would be REJECTED by the verifier as schema "
            "orphans. Regenerate the protos against the matching carvetrace-protocol "
            "version and re-run `tests/test_schema_hash_alignment.py`."
        )
    return computed


#: 32-byte SHA-256 schema hash for AiInferenceEvent. Use in the
#: `X-CarveTrace-Schema-Hash` header (hex-encoded) when POSTing to /ingest.
AI_INFERENCE: Final[bytes] = _verify(
    "AI_INFERENCE", _EXPECTED_AI_INFERENCE_HEX, _compute_hash(ai_event_pb2.AiInferenceEvent)
)

#: 32-byte SHA-256 schema hash for HumanOversightEvent.
HUMAN_OVERSIGHT: Final[bytes] = _verify(
    "HUMAN_OVERSIGHT",
    _EXPECTED_HUMAN_OVERSIGHT_HEX,
    _compute_hash(ai_event_pb2.HumanOversightEvent),
)

#: 32-byte SHA-256 schema hash for ExternalTimeAnchor (D50.1 TSA-anchor lifecycle
#: event). Pinned to confirm SERVICE_MODE TSA-hardening O1 did NOT add any field to
#: this chain-event message — the qualification_oid was added to the report-side
#: TsaAnchor only (carve_report.proto), preserving this hash and the decode-ability
#: of all existing TSA-anchored chain events.
EXTERNAL_TIME_ANCHOR: Final[bytes] = _verify(
    "EXTERNAL_TIME_ANCHOR",
    _EXPECTED_EXTERNAL_TIME_ANCHOR_HEX,
    _compute_hash(lifecycle_event_pb2.ExternalTimeAnchor),
)


def derive_and_assert(message: Message, expected: bytes) -> bytes:
    """Derive the schema_hash from a proto instance's descriptor and assert it
    matches the expected constant.

    CARVETRACE.FORGEABILITY Phase D3 (2026-06-04) — Java parity. Mirrors
    {@code com.carvetrace.sdk.pro.producer.EventProducer#deriveSchemaHash} +
    its mismatch check : the on-wire schema_hash IS the derived hash, and any
    caller-supplied constant that disagrees raises {@link
    SchemaHashMismatchError} instead of being silently used.

    Returns the derived hash bytes — callers should use the RETURN VALUE as the
    schema_hash sent on the wire (not the constant they passed in), so the
    discriminator is unforgeable-by-construction even if module-level constants
    were monkey-patched.
    """
    derived = _compute_hash(type(message))
    if derived != expected:
        raise SchemaHashMismatchError(
            message.DESCRIPTOR.full_name, derived, expected
        )
    return derived
