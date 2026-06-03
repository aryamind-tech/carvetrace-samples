/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes;
import com.carvetrace.protocol.producer.WriteResult;
import com.carvetrace.sdk.adapter.rocksdb.RocksDbProducerContext;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Synchronous ingestion endpoint — H2 hardening. The CarveTrace AI Act Article 14
 * ("human oversight measures") cryptographic-correlation upgrade : clients that intend
 * to record a human-oversight event for an inference need the inference event's chain
 * hash up front so they can populate {@code HumanOversightEvent.inference_event_hash}.
 *
 * <p>Pipeline contrast :
 *
 * <pre>{@code
 *   POST /ingest         (async)  →  InboundBuffer → drain → writeEvent → 202 (no hash)
 *   POST /ingest-sync    (sync)   →  writeEvent directly under writer lock → 200 + hash
 * }</pre>
 *
 * <p><strong>The sync path goes through the SAME dedup gate as the async path.</strong>
 * Both invoke {@code RocksDbProducerContext.writeEvent(payload, eventType, schemaHash,
 * intendedAfter, idempotencyToken)} ; the dedup-gate logic lives INSIDE writeEvent (a
 * pre-write idem-index lookup that returns {@code WriteResult.Deduplicated} on a hit).
 * Therefore a sync-then-async replay (or vice versa) of the same token cannot create a
 * duplicate event — the second arrival hits the gate and returns the original hash.
 * Pinned by {@code IngestionSyncControllerSmokeTest.dedup_gate_fires_when_async_already_wrote}.
 *
 * <p><strong>No buffer.</strong> The sync endpoint bypasses the InboundBuffer for
 * immediacy. If the chain write throws, the client receives 503 and MUST retry with
 * the same idempotency token ; the next attempt either succeeds normally or dedups
 * (if the previous attempt actually committed). Either way the chain has at most one
 * event for that token.
 *
 * <p><strong>Preimage statement.</strong> The controller passes {@code payload} bytes
 * to {@code writeEvent} byte-identically — no parsing, no canonicalisation, no
 * normalisation. The payload bytes ARE the canonical preimage the engine signs. Returning
 * the event hash to the client does NOT change what gets signed for the inference event ;
 * the returned hash is read AFTER signing.
 */
@RestController
@RequestMapping("/ingest-sync")
public class IngestionSyncController {

    private static final Logger LOG = Logger.getLogger(IngestionSyncController.class.getName());

    private static final String EVENT_TYPE_HEADER = "X-CarveTrace-Event-Type";
    private static final String SCHEMA_HASH_HEADER = "X-CarveTrace-Schema-Hash";
    private static final String TOKEN_HEADER = "X-CarveTrace-Idempotency-Token";

    /**
     * CARVETRACE.SCHEMA_INTEGRITY Phase 1 — same defence-in-depth registry as
     * {@link IngestionController#KNOWN_SCHEMA_HASHES_HEX}. The sync endpoint must enforce the
     * same discipline ; otherwise a caller could side-step the async path's check.
     */
    private static final Set<String> KNOWN_SCHEMA_HASHES_HEX = collectKnownSchemaHashesHex();

    private final RocksDbProducerContext producerContext;

    public IngestionSyncController(RocksDbProducerContext producerContext) {
        this.producerContext = producerContext;
    }

    private static Set<String> collectKnownSchemaHashesHex() {
        Set<String> out = new LinkedHashSet<>();
        for (Field f : LifecycleSchemaHashes.class.getDeclaredFields()) {
            int mods = f.getModifiers();
            if (!Modifier.isPublic(mods) || !Modifier.isStatic(mods)) continue;
            if (f.getType() != byte[].class) continue;
            try {
                byte[] value = (byte[]) f.get(null);
                if (value != null && value.length == 32) {
                    out.add(HexFormat.of().formatHex(value));
                }
            } catch (IllegalAccessException ignored) {
                // public static fields are accessible ; defensive.
            }
        }
        return Set.copyOf(out);
    }

    @PostMapping(consumes = {MediaType.APPLICATION_OCTET_STREAM_VALUE, "application/x-protobuf"})
    public ResponseEntity<IngestionSyncResponse> ingestSync(
            @RequestBody byte[] payload,
            @RequestHeader(EVENT_TYPE_HEADER) String eventType,
            @RequestHeader(SCHEMA_HASH_HEADER) String schemaHashHex,
            @RequestHeader(TOKEN_HEADER) String idempotencyTokenHex) {
        byte[] schemaHash;
        byte[] idempotencyToken;
        try {
            schemaHash = HexFormat.of().parseHex(schemaHashHex);
            idempotencyToken = HexFormat.of().parseHex(idempotencyTokenHex);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(new IngestionSyncResponse(
                            "INVALID_HEX",
                            "schemaHash or idempotency token is not valid hex : " + e.getMessage(),
                            null,
                            null));
        }
        if (schemaHash.length != 32) {
            return ResponseEntity.badRequest()
                    .body(new IngestionSyncResponse(
                            "INVALID_SCHEMA_HASH",
                            "schemaHash MUST be 32 bytes (64 hex chars) ; got " + schemaHash.length,
                            null,
                            null));
        }
        String schemaHashHexLower = HexFormat.of().formatHex(schemaHash);
        if (!KNOWN_SCHEMA_HASHES_HEX.contains(schemaHashHexLower)) {
            return ResponseEntity.badRequest()
                    .body(new IngestionSyncResponse(
                            "UNKNOWN_SCHEMA_HASH",
                            "schemaHash "
                                    + schemaHashHexLower
                                    + " is not a recognized typed-proto descriptor hash."
                                    + " The ingestion service refuses to enqueue payloads"
                                    + " stamped with an unregistered discriminator — CARVETRACE"
                                    + ".SCHEMA_INTEGRITY Phase 1.",
                            null,
                            null));
        }
        if (idempotencyToken.length == 0) {
            return ResponseEntity.badRequest()
                    .body(new IngestionSyncResponse(
                            "EMPTY_IDEMPOTENCY_TOKEN",
                            "idempotency token MUST be non-empty per ingestion-semantics.md",
                            null,
                            null));
        }
        try {
            WriteResult result =
                    producerContext.writeEvent(
                            payload, eventType, schemaHash, List.of(), idempotencyToken);
            String status =
                    result instanceof WriteResult.Written
                            ? "WRITTEN"
                            : "DEDUPLICATED";
            String eventHashHex = HexFormat.of().formatHex(result.eventHash().toByteArray());
            return ResponseEntity.ok(
                    new IngestionSyncResponse(status, null, eventHashHex, idempotencyTokenHex));
        } catch (IOException e) {
            // Chain write failure (RocksDB issue, CAS race, etc.) — surface 503 + same token
            // echoed so the client retries. The dedup gate absorbs a successful-then-retried
            // sequence ; a failed-then-retried sequence proceeds normally.
            LOG.warning("ingest-sync writeEvent failed : " + e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new IngestionSyncResponse(
                            "WRITE_FAILED",
                            "chain write failed transiently — retry with the same idempotency token : "
                                    + e.getMessage(),
                            null,
                            idempotencyTokenHex));
        }
    }

    /**
     * @param status            "WRITTEN" | "DEDUPLICATED" | "INVALID_*" | "WRITE_FAILED" | etc.
     * @param message           human-readable detail for error cases ; null on success.
     * @param eventHash         64-char hex of the chain event hash. Populated for WRITTEN and
     *                          DEDUPLICATED ; null for error cases.
     * @param idempotencyToken  echo of the client's submitted token (hex). Lets the client tie
     *                          a response back to its request without keying on URL or other
     *                          mutable shapes.
     */
    public record IngestionSyncResponse(
            String status, String message, String eventHash, String idempotencyToken) {}
}
