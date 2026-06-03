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
from carvetrace_sdk._generated import ai_event_pb2, lifecycle_event_pb2


# These bytes were captured 2026-05-21 from a JVM running the same carvetrace-protocol
# 0.3.0-SNAPSHOT the SDK targets. They are the source of truth for the alignment contract.
# EXTERNAL_TIME_ANCHOR re-extracted post-SERVICE_MODE TSA-hardening O1 to confirm the
# TsaAnchor proto edit (qualification_oid added to carve_report.proto only) did NOT
# touch the chain-event schema_hashes — Path A confirmation, Python-side belt-and-
# suspenders for the Java-side LifecycleSchemaHashStabilityTest.
#
# AI_INFERENCE re-pinned 2026-06-03 after the CARVETRACE.LLM.PARITY enrichment
# (2026-06-02) added input_blob_hash / output_blob_hash / governing_policy_hash /
# decision_source to AiInferenceEvent, rotating the descriptor SHA-256 from
# 00902b99c6634bf573d1971923443d4699409b0e651f68459dd9eb974f09d494 (pre-LLM.PARITY)
# to the value below. Module-side pin in carvetrace_sdk/schema_hashes.py was updated
# in the LLM.PARITY commit ; this test-side pin missed the same update — Piece 3
# Phase 0 (2026-06-03) closes the drift so Piece 3 smokes run against a green suite.
EXPECTED_AI_INFERENCE_HEX = (
    "2442b2d878721e9469657a56566b7d8262a5bea984de322e46e14b92bd49bf3a"
)
EXPECTED_HUMAN_OVERSIGHT_HEX = (
    "c1b7abe5c79bd169d8ac747234d0b8dafc9bce9e266a89fd733b9f2d0914c531"
)
EXPECTED_EXTERNAL_TIME_ANCHOR_HEX = (
    "12f5a2be65726c0bab19019738c991757517ee01eb24b74dcd6f716101c9a6b0"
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


def test_external_time_anchor_schema_hash_matches_java() -> None:
    """O1 Path-A confirmation : adding qualification_oid to TsaAnchor (carve_report.proto)
    did NOT change ExternalTimeAnchor's descriptor — this hash MUST remain stable so
    existing TSA-anchored chain events can still be decoded by the verifier."""
    assert (
        _descriptor_sha256(lifecycle_event_pb2.ExternalTimeAnchor)
        == EXPECTED_EXTERNAL_TIME_ANCHOR_HEX
    ), (
        "ExternalTimeAnchor descriptor drifted — SERVICE_MODE O1 work order EXPLICITLY"
        " forbade adding qualification fields to this chain-event message (Path A). If"
        " this fails, qualification was added to lifecycle_event.proto by mistake;"
        " revert and put it on TsaAnchor (carve_report.proto) instead."
    )


def test_module_constants_match_expected_hex() -> None:
    """Belt-and-suspenders : the constants exposed by `carvetrace_sdk.schema_hashes` are
    self-checked at import (schema_hashes._verify). This test re-checks against the
    same expected hex independently, so a refactor that breaks the import-time check
    (e.g. someone removes _verify) still flags drift."""
    assert schema_hashes.AI_INFERENCE.hex() == EXPECTED_AI_INFERENCE_HEX
    assert schema_hashes.HUMAN_OVERSIGHT.hex() == EXPECTED_HUMAN_OVERSIGHT_HEX
    assert schema_hashes.EXTERNAL_TIME_ANCHOR.hex() == EXPECTED_EXTERNAL_TIME_ANCHOR_HEX
    assert len(schema_hashes.AI_INFERENCE) == 32
    assert len(schema_hashes.HUMAN_OVERSIGHT) == 32
    assert len(schema_hashes.EXTERNAL_TIME_ANCHOR) == 32
