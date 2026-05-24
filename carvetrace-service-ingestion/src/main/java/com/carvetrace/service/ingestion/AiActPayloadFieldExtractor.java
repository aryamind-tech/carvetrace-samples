/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.protocol.ai.proto.AiInferenceEvent;
import com.carvetrace.protocol.ai.proto.HumanOversightEvent;
import com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes;
import com.carvetrace.sdk.adapter.rocksdb.IndexableFieldExtractor;
import com.carvetrace.sdk.aiact.AiActIndexableFields;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.ArrayList;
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
 * <p>The list of indexable fields per schema lives in {@link AiActIndexableFields} (shared with
 * the cli's {@code /api/v1/settings.indexableSchemas} exposure for the UI). This class is the
 * write-time consumer of that catalog ; it decodes the protobuf and extracts the matching field
 * values. To add a new indexable field :
 *
 * <ol>
 *   <li>Add a {@code Field} to {@link AiActIndexableFields#SCHEMAS}.
 *   <li>Add an extraction case in the per-schema decoder below (model.getFoo() → IndexEntry).
 * </ol>
 *
 * <p>Malformed payloads → empty list (does not throw, per {@link IndexableFieldExtractor}
 * contract). Unknown schemas → empty list (no-op, event writes normally without index entries).
 */
public final class AiActPayloadFieldExtractor implements IndexableFieldExtractor {

    /** Per-schema decoder. Reads the catalog's field list and dispatches to the proto getters. */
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
            // Iterate the catalog so a field added there auto-extracts here — the per-field
            // switch keeps the proto getter calls explicit (no reflection, no surprises).
            List<IndexEntry> out = new ArrayList<>();
            AiActIndexableFields.Schema schema =
                    AiActIndexableFields.bySchemaHash(LifecycleSchemaHashes.AI_INFERENCE);
            if (schema == null) return List.of();
            for (AiActIndexableFields.Field field : schema.fields()) {
                switch (field.name()) {
                    case "model_id" -> out.add(new IndexEntry("model_id", ev.getModelId()));
                    case "decision" -> out.add(new IndexEntry("decision", ev.getDecision()));
                    default -> {
                        // Catalog declared a field this decoder doesn't know yet ; skipping
                        // silently rather than throwing keeps the chain writing even mid-rollout.
                    }
                }
            }
            return List.copyOf(out);
        } catch (InvalidProtocolBufferException e) {
            return List.of();
        }
    }

    private static List<IndexEntry> extractHumanOversight(byte[] payload) {
        try {
            HumanOversightEvent ev = HumanOversightEvent.parseFrom(payload);
            List<IndexEntry> out = new ArrayList<>();
            AiActIndexableFields.Schema schema =
                    AiActIndexableFields.bySchemaHash(LifecycleSchemaHashes.HUMAN_OVERSIGHT);
            if (schema == null) return List.of();
            for (AiActIndexableFields.Field field : schema.fields()) {
                switch (field.name()) {
                    case "action" -> out.add(new IndexEntry("action", ev.getAction().name()));
                    default -> {
                        // See above : catalog/decoder drift is silently tolerated.
                    }
                }
            }
            return List.copyOf(out);
        } catch (InvalidProtocolBufferException e) {
            return List.of();
        }
    }
}
