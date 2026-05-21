# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
The critical Phase 6 correctness pin : Python's protoc-generated descriptor produces
schema hashes byte-identical to Java's `LifecycleSchemaHashes` constants.

If this test fails, the SDK is shipping orphan events — the chain accepts them (the
service stamps whatever schema_hash header it receives), but verifiers will reject them
as schema-orphans because the bytes do not match the engine's class-load-computed
constants.

The expected hex values come from the running Java engine on 2026-05-21 :
  java -cp <carvetrace-protocol>:<protobuf-java> print_hash \\
      com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes AI_INFERENCE
"""

import hashlib

from google.protobuf import descriptor_pb2

from carvetrace_sdk import schema_hashes
from carvetrace_sdk._generated import ai_event_pb2


# These bytes were captured 2026-05-21 from a JVM running the same carvetrace-protocol
# 0.3.0-SNAPSHOT the SDK targets. They are the source of truth for the alignment contract.
EXPECTED_AI_INFERENCE_HEX = (
    "00902b99c6634bf573d1971923443d4699409b0e651f68459dd9eb974f09d494"
)
EXPECTED_HUMAN_OVERSIGHT_HEX = (
    "c1b7abe5c79bd169d8ac747234d0b8dafc9bce9e266a89fd733b9f2d0914c531"
)


def _descriptor_sha256(message_class) -> str:
    proto = descriptor_pb2.DescriptorProto()
    message_class.DESCRIPTOR.CopyToProto(proto)
    return hashlib.sha256(proto.SerializeToString()).hexdigest()


def test_ai_inference_schema_hash_matches_java() -> None:
    assert _descriptor_sha256(ai_event_pb2.AiInferenceEvent) == EXPECTED_AI_INFERENCE_HEX, (
        "AiInferenceEvent descriptor produced a different SHA-256 than the Java engine's "
        "LifecycleSchemaHashes.AI_INFERENCE — the SDK would ship orphan events."
    )


def test_human_oversight_schema_hash_matches_java() -> None:
    assert (
        _descriptor_sha256(ai_event_pb2.HumanOversightEvent) == EXPECTED_HUMAN_OVERSIGHT_HEX
    ), (
        "HumanOversightEvent descriptor produced a different SHA-256 than the Java "
        "engine's LifecycleSchemaHashes.HUMAN_OVERSIGHT — the SDK would ship orphan events."
    )


def test_module_constants_match_expected_hex() -> None:
    """Belt-and-suspenders : the constants exposed by `carvetrace_sdk.schema_hashes` are
    self-checked at import (schema_hashes._verify). This test re-checks against the
    same expected hex independently, so a refactor that breaks the import-time check
    (e.g. someone removes _verify) still flags drift."""
    assert schema_hashes.AI_INFERENCE.hex() == EXPECTED_AI_INFERENCE_HEX
    assert schema_hashes.HUMAN_OVERSIGHT.hex() == EXPECTED_HUMAN_OVERSIGHT_HEX
    assert len(schema_hashes.AI_INFERENCE) == 32
    assert len(schema_hashes.HUMAN_OVERSIGHT) == 32
