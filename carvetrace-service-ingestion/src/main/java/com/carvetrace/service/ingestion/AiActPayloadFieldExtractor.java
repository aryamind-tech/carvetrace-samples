/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.protocol.ai.proto.AiInferenceEvent;
import com.carvetrace.protocol.ai.proto.HumanOversightEvent;
import com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes;
import com.carvetrace.sdk.adapter.rocksdb.IndexableFieldExtractor;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Production {@link IndexableFieldExtractor} for the AI Act demo's first-class schemas. Wired
 * into the ingestion service's {@link com.carvetrace.sdk.adapter.rocksdb.RocksDbProducerContext}
 * at startup (see {@link IngestionConfig}) so every new event written through {@code
 * /ingest} or {@code /ingest-sync} populates the payload-field side-index atomically with its
 * payload.
 *
 * <p>Hardcoded mapping :
 *
 * <ul>
 *   <li>{@code AiInferenceEvent} → {@code model_id}, {@code decision}
 *   <li>{@code HumanOversightEvent} → {@code action} (enum stringified via {@link
 *       com.carvetrace.protocol.ai.proto.OversightAction#name()})
 * </ul>
 *
 * <p>Other schemas → empty list (no-op, event writes normally without index entries).
 * Malformed payloads → empty list (does not throw, per {@link IndexableFieldExtractor}
 * contract).
 *
 * <h2>Field selection rationale (mirrors Phase D RECON decision)</h2>
 *
 * <ul>
 *   <li><b>Included</b> (non-PII, useful for filtering) : model_id, decision, action.
 *   <li><b>Excluded</b> (@PII per proto schema) : reviewer_id, override_decision, rationale,
 *       subject_pseudonym, input_data_reference. Indexing PII in plaintext defeats any
 *       downstream redaction since the index is immutable + queryable. If reviewer-by-id
 *       filtering is needed later, the index key would have to carry the pseudonym, not the
 *       raw id.
 *   <li><b>Excluded</b> (non-equality semantics) : confidence (double, wants range queries),
 *       reason_codes (repeated, multi-value).
 * </ul>
 *
 * <p>Determinism : the {@code List<IndexEntry>} returned for a given (schemaHash, payload)
 * input is byte-identical across calls — the field order is fixed by the lambda body, the
 * values come straight from the parsed proto without locale or wall-clock dependencies. This
 * is required by the {@link IndexableFieldExtractor} contract for dedup / replay correctness.
 */
public final class AiActPayloadFieldExtractor implements IndexableFieldExtractor {

    private static final Map<ByteString, Function<byte[], List<IndexEntry>>> EXTRACTORS =
            Map.of(
                    ByteString.copyFrom(LifecycleSchemaHashes.AI_INFERENCE),
                    AiActPayloadFieldExtractor::extractAiInference,
                    ByteString.copyFrom(LifecycleSchemaHashes.HUMAN_OVERSIGHT),
                    AiActPayloadFieldExtractor::extractHumanOversight);

    @Override
    public List<IndexEntry> extract(byte[] schemaHash, byte[] payload) {
        if (schemaHash == null || schemaHash.length != 32 || payload == null) return List.of();
        Function<byte[], List<IndexEntry>> fn = EXTRACTORS.get(ByteString.copyFrom(schemaHash));
        if (fn == null) return List.of();
        return fn.apply(payload);
    }

    private static List<IndexEntry> extractAiInference(byte[] payload) {
        try {
            AiInferenceEvent ev = AiInferenceEvent.parseFrom(payload);
            return List.of(
                    new IndexEntry("model_id", ev.getModelId()),
                    new IndexEntry("decision", ev.getDecision()));
        } catch (InvalidProtocolBufferException e) {
            return List.of();
        }
    }

    private static List<IndexEntry> extractHumanOversight(byte[] payload) {
        try {
            HumanOversightEvent ev = HumanOversightEvent.parseFrom(payload);
            return List.of(new IndexEntry("action", ev.getAction().name()));
        } catch (InvalidProtocolBufferException e) {
            return List.of();
        }
    }
}
