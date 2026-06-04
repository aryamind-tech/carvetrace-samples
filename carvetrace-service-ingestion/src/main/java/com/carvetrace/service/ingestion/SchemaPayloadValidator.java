/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.protocol.ai.proto.AiInferenceEvent;
import com.carvetrace.protocol.ai.proto.AiSessionEvent;
import com.carvetrace.protocol.ai.proto.BiasMonitoringEvent;
import com.carvetrace.protocol.ai.proto.BiometricMatchEvent;
import com.carvetrace.protocol.ai.proto.DatasetReferenceEvent;
import com.carvetrace.protocol.ai.proto.HumanOversightEvent;
import com.carvetrace.protocol.evidence_ai.proto.InferenceEvent;
import com.carvetrace.protocol.evidence_ai.proto.ModelRegistrationEvent;
import com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes;
import com.carvetrace.protocol.lifecycle.proto.AggregationPartial;
import com.carvetrace.protocol.lifecycle.proto.ConsumerError;
import com.carvetrace.protocol.lifecycle.proto.ExternalTimeAnchor;
import com.carvetrace.protocol.lifecycle.proto.IndexEntry;
import com.carvetrace.protocol.lifecycle.proto.NodeCertRotated;
import com.carvetrace.protocol.lifecycle.proto.NodeTrustEstablished;
import com.carvetrace.protocol.lifecycle.proto.NodeTrustRevoked;
import com.carvetrace.protocol.lifecycle.proto.ProducerRegistered;
import com.carvetrace.protocol.lifecycle.proto.ReportEmittedEvent;
import com.carvetrace.protocol.lifecycle.proto.RetentionEnforcement;
import com.carvetrace.protocol.lifecycle.proto.RetentionPolicyDeclaration;
import com.carvetrace.protocol.lifecycle.proto.RetentionProof;
import com.carvetrace.protocol.lifecycle.proto.SegmentRotation;
import com.carvetrace.protocol.lifecycle.proto.SubjectKeyRevocation;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * CARVETRACE.FORGEABILITY Phase C (2026-06-04) — server-side hash↔payload cross-check.
 *
 * <p>Mirrors {@link com.carvetrace.sdk.pro.producer.EventProducer.WriteRequestBuilder}'s Phase
 * 1 derive-and-verify but at the network boundary. The pre-Phase-C controllers
 * ({@code IngestionController.java:140-156}, {@code IngestionSyncController.java:108-122})
 * checked {@code schema_hash} set-MEMBERSHIP against the {@code LifecycleSchemaHashes} constant
 * list — catching arbitrary 32-byte junk hashes, but NOT catching a payload of type X stamped
 * with a known-good schema_hash for type Y. Arbitrary proto-shaped bytes paired with any
 * registered discriminator were enqueued.
 *
 * <p>This validator closes the gap by routing the {@code (schema_hash, payload)} pair through
 * a single decision : look up the registered {@link Parser} for the claimed hash, attempt
 * {@code parser.parseFrom(payload)}, and require BYTE-IDENTICAL round-trip
 * ({@code parsed.toByteArray() == payload}). Proto3 serialisation is deterministic for the
 * same message ; byte-identity therefore proves the payload bytes ARE a canonical encoding
 * of the claimed type with no unknown-fields garbage. Honest writes (typed payloads from the
 * SDK convenience wrappers) pass unchanged ; X-stamped-as-Y is refused at the network
 * boundary.
 *
 * <p>The registry is built from {@link LifecycleSchemaHashes} hex constants paired with the
 * {@link Parser} of the proto type each constant pins. Adding a new typed proto requires
 * (a) adding the constant in {@code LifecycleSchemaHashes}, (b) adding an entry here. The
 * 22 currently-known types are wired below ; missing one surfaces as an
 * {@link Outcome#UNREGISTERED_TYPE} failure that the controller routes to HTTP 400 with the
 * same wording the existing membership check used.
 *
 * <p><b>Why ONE-source-of-truth (no reflection)</b>: pairing constant ↔ Parser by hand is 22
 * lines plus a one-line constructor. Reflecting over {@code LifecycleSchemaHashes} to find
 * "the descriptor that produced this hash" requires walking every generated proto class on
 * the classpath, which is brittle and surfaces nothing the explicit map doesn't. The explicit
 * map is the lesser evil ; drift between new constants and missing parsers fails the test
 * {@code SchemaPayloadValidator_registryCoversEveryLifecycleSchemaHash}.
 */
public final class SchemaPayloadValidator {

    private SchemaPayloadValidator() {}

    /** Outcome of {@link #validate}. */
    public enum Outcome {
        VALID,
        /** The claimed schema_hash is not in the registry. */
        UNREGISTERED_TYPE,
        /** The payload bytes do not parse as the typed message the schema_hash claims. */
        PARSE_FAILED,
        /**
         * The payload bytes parsed but did NOT round-trip byte-identically through the typed
         * message — they contain content the typed message cannot represent (unknown fields,
         * garbage bytes, or proto-wire-shape ambiguity that the typed message silently absorbs).
         */
        ROUND_TRIP_MISMATCH,
    }

    /** Result of {@link #validate}. */
    public record Result(Outcome outcome, String detail) {
        public static Result valid() {
            return new Result(Outcome.VALID, null);
        }
    }

    /**
     * Validate that {@code payload} is a byte-identical canonical encoding of the typed proto
     * the {@code schemaHash} claims.
     *
     * @param schemaHash the 32-byte declared discriminator (caller has already width-checked)
     * @param payload the raw payload bytes the producer signed
     */
    public static Result validate(byte[] schemaHash, byte[] payload) {
        String hex = HexFormat.of().formatHex(schemaHash);
        Parser<? extends Message> parser = REGISTRY.get(hex);
        if (parser == null) {
            return new Result(
                    Outcome.UNREGISTERED_TYPE,
                    "schemaHash "
                            + hex
                            + " is not a recognized typed-proto descriptor hash."
                            + " The ingestion service refuses to enqueue payloads stamped"
                            + " with an unregistered discriminator — CARVETRACE.SCHEMA_INTEGRITY"
                            + " Phase 1. Use a constant from"
                            + " com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes.");
        }
        Message parsed;
        try {
            parsed = parser.parseFrom(payload);
        } catch (InvalidProtocolBufferException e) {
            return new Result(
                    Outcome.PARSE_FAILED,
                    "payload does not parse as the typed proto pinned by schemaHash "
                            + hex
                            + " — CARVETRACE.SCHEMA_INTEGRITY Phase C : the network boundary"
                            + " refuses payloads whose bytes are not a canonical encoding of"
                            + " the claimed type. parser-error: "
                            + e.getMessage());
        }
        byte[] reSerialized = parsed.toByteArray();
        if (!Arrays.equals(reSerialized, payload)) {
            return new Result(
                    Outcome.ROUND_TRIP_MISMATCH,
                    "payload parsed as the claimed type but did NOT round-trip byte-identically"
                            + " (re-serialized "
                            + reSerialized.length
                            + " bytes, original "
                            + payload.length
                            + " bytes) — CARVETRACE.SCHEMA_INTEGRITY Phase C : the bytes contain"
                            + " content the claimed type cannot canonically represent (unknown"
                            + " fields, garbage, or wrong-type bytes absorbed silently by"
                            + " proto3-permissive parsing). Stamped schemaHash : "
                            + hex);
        }
        return Result.valid();
    }

    /** Test-visible view of the registry's key set — for the coverage-pin test. */
    static java.util.Set<String> registeredHashes() {
        return java.util.Collections.unmodifiableSet(REGISTRY.keySet());
    }

    // ----- Registry (hex schema_hash → Parser) ----------------------------------------------

    private static final Map<String, Parser<? extends Message>> REGISTRY = buildRegistry();

    private static Map<String, Parser<? extends Message>> buildRegistry() {
        Map<String, Parser<? extends Message>> m = new LinkedHashMap<>();
        // Lifecycle protos
        put(m, LifecycleSchemaHashes.SEGMENT_ROTATION, SegmentRotation.parser());
        put(m, LifecycleSchemaHashes.AGGREGATION_PARTIAL, AggregationPartial.parser());
        put(m, LifecycleSchemaHashes.INDEX_ENTRY, IndexEntry.parser());
        put(m, LifecycleSchemaHashes.NODE_TRUST_ESTABLISHED, NodeTrustEstablished.parser());
        put(m, LifecycleSchemaHashes.NODE_CERT_ROTATED, NodeCertRotated.parser());
        put(m, LifecycleSchemaHashes.NODE_TRUST_REVOKED, NodeTrustRevoked.parser());
        put(m, LifecycleSchemaHashes.PRODUCER_REGISTERED, ProducerRegistered.parser());
        put(m, LifecycleSchemaHashes.CONSUMER_ERROR, ConsumerError.parser());
        put(m, LifecycleSchemaHashes.EXTERNAL_TIME_ANCHOR, ExternalTimeAnchor.parser());
        // AI Act primitives
        put(m, LifecycleSchemaHashes.MODEL_REGISTRATION, ModelRegistrationEvent.parser());
        put(m, LifecycleSchemaHashes.DATASET_REFERENCE, DatasetReferenceEvent.parser());
        put(m, LifecycleSchemaHashes.BIAS_MONITORING, BiasMonitoringEvent.parser());
        put(m, LifecycleSchemaHashes.BIOMETRIC_MATCH, BiometricMatchEvent.parser());
        put(m, LifecycleSchemaHashes.AI_SESSION_EVENT, AiSessionEvent.parser());
        put(m, LifecycleSchemaHashes.AI_INFERENCE, AiInferenceEvent.parser());
        put(m, LifecycleSchemaHashes.HUMAN_OVERSIGHT, HumanOversightEvent.parser());
        put(m, LifecycleSchemaHashes.INFERENCE, InferenceEvent.parser());
        // Retention + revocation
        put(
                m,
                LifecycleSchemaHashes.RETENTION_POLICY_DECLARATION,
                RetentionPolicyDeclaration.parser());
        put(m, LifecycleSchemaHashes.RETENTION_ENFORCEMENT, RetentionEnforcement.parser());
        put(m, LifecycleSchemaHashes.RETENTION_PROOF, RetentionProof.parser());
        put(m, LifecycleSchemaHashes.SUBJECT_KEY_REVOCATION, SubjectKeyRevocation.parser());
        // Report emission
        put(m, LifecycleSchemaHashes.REPORT_EMITTED, ReportEmittedEvent.parser());
        return Map.copyOf(m);
    }

    private static void put(
            Map<String, Parser<? extends Message>> m,
            byte[] schemaHash,
            Parser<? extends Message> parser) {
        m.put(HexFormat.of().formatHex(schemaHash), parser);
    }
}
