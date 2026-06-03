/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes;
import com.carvetrace.sdk.ingestion.InboundBuffer;
import com.carvetrace.sdk.ingestion.InboundBufferFullException;
import com.carvetrace.sdk.ingestion.ProducerInboundRecord;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoint accepting already-filled proto bytes from foreign clients (Python SDK, custom
 * HTTP clients, etc.). The endpoint does NOT translate, validate, or rewrite the proto — it
 * accepts bytes as-supplied, packages them with the per-message metadata into a
 * {@link ProducerInboundRecord}, and enqueues into the {@link InboundBuffer}.
 *
 * <p><strong>Preimage statement.</strong> This controller is the boundary where bytes enter the
 * service. The {@code payload} bytes are passed through to the buffer (and downstream
 * {@code writeEvent}) byte-identically — they ARE the canonical preimage the chain signs. Any
 * mutation (parse-and-reserialize, normalisation, validation rewrite) would invalidate the
 * chain hash. None happens here.
 *
 * <p>JSON-to-proto conversion is intentionally NOT supported on the MVP endpoint. Adding it
 * later would create a small preimage-adjacent surface (server-side canonical proto
 * construction must match what the client would have produced byte-for-byte) and is deferred.
 *
 * <h2>Wire contract</h2>
 *
 * <pre>{@code
 * POST /ingest
 *   Content-Type: application/x-protobuf
 *   X-CarveTrace-Event-Type: ai.inference      (required)
 *   X-CarveTrace-Schema-Hash: <64-char hex>    (required, 32 bytes = 64 hex chars)
 *   X-CarveTrace-Idempotency-Token: <hex>      (required, non-empty per ingestion-semantics)
 *   X-CarveTrace-Request-Id: <client-id>       (optional, defaults to sha256(payload))
 *
 *   <raw proto bytes — what the client signed>
 *
 * Response :
 *   202 Accepted                — buffered, will drain to chain
 *   503 Service Unavailable     — buffer at capacity under REJECT policy ; retry with same token
 *   415 Unsupported Media Type  — wrong Content-Type
 *   400 Bad Request             — missing required header
 * }</pre>
 */
@RestController
@RequestMapping("/ingest")
public class IngestionController {

    private static final String EVENT_TYPE_HEADER = "X-CarveTrace-Event-Type";
    private static final String SCHEMA_HASH_HEADER = "X-CarveTrace-Schema-Hash";
    private static final String TOKEN_HEADER = "X-CarveTrace-Idempotency-Token";
    private static final String REQUEST_ID_HEADER = "X-CarveTrace-Request-Id";

    /**
     * CARVETRACE.SCHEMA_INTEGRITY Phase 1 — defence-in-depth registry of known schema_hash
     * values. Built once via reflection over the public static byte[] fields of
     * {@link LifecycleSchemaHashes}, captured as lowercase hex. The controller refuses to
     * enqueue any payload whose declared schema_hash is not in this set — preserving the
     * "system computes type from canonical hashes, never trusts an arbitrary caller label"
     * discipline at the network boundary.
     *
     * <p>Phase 2 will replace this hex-set with a registry-driven type-class map ; for Phase 1
     * the minimum useful defence is "is this schema_hash known to the runtime at all?". The
     * stronger client-side check (derive-and-verify against the typed Message) lives in the
     * Java SDK's {@code EventProducer.WriteRequestBuilder} ; the Python SDK's record_inference
     * / record_oversight already use the pinned constants. The server-side registry catches
     * the residual case of an arbitrary 32-byte junk hash that no producer would honestly emit.
     */
    private static final Set<String> KNOWN_SCHEMA_HASHES_HEX = collectKnownSchemaHashesHex();

    private final InboundBuffer buffer;

    public IngestionController(InboundBuffer buffer) {
        this.buffer = buffer;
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
                // public static fields are accessible ; this branch is defensive.
            }
        }
        return Set.copyOf(out);
    }

    @PostMapping(consumes = {MediaType.APPLICATION_OCTET_STREAM_VALUE, "application/x-protobuf"})
    public ResponseEntity<IngestionResponse> ingest(
            @RequestBody byte[] payload,
            @RequestHeader(EVENT_TYPE_HEADER) String eventType,
            @RequestHeader(SCHEMA_HASH_HEADER) String schemaHashHex,
            @RequestHeader(TOKEN_HEADER) String idempotencyTokenHex,
            @RequestHeader(value = REQUEST_ID_HEADER, required = false) String requestId)
            throws InterruptedException {
        byte[] schemaHash;
        byte[] idempotencyToken;
        try {
            schemaHash = HexFormat.of().parseHex(schemaHashHex);
            idempotencyToken = HexFormat.of().parseHex(idempotencyTokenHex);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(new IngestionResponse(
                            "INVALID_HEX",
                            "schemaHash or idempotency token is not valid hex : " + e.getMessage(),
                            null));
        }
        if (schemaHash.length != 32) {
            return ResponseEntity.badRequest()
                    .body(new IngestionResponse(
                            "INVALID_SCHEMA_HASH",
                            "schemaHash MUST be 32 bytes (64 hex chars) ; got " + schemaHash.length,
                            null));
        }
        // CARVETRACE.SCHEMA_INTEGRITY Phase 1 — reject any schema_hash that does not match a
        // known typed-proto descriptor hash. The system computes type discriminators from
        // canonical proto descriptors ; an arbitrary 32-byte string is never accepted as one.
        String schemaHashHexLower = HexFormat.of().formatHex(schemaHash);
        if (!KNOWN_SCHEMA_HASHES_HEX.contains(schemaHashHexLower)) {
            return ResponseEntity.badRequest()
                    .body(new IngestionResponse(
                            "UNKNOWN_SCHEMA_HASH",
                            "schemaHash "
                                    + schemaHashHexLower
                                    + " is not a recognized typed-proto descriptor hash."
                                    + " The ingestion service refuses to enqueue payloads"
                                    + " stamped with an unregistered discriminator — CARVETRACE"
                                    + ".SCHEMA_INTEGRITY Phase 1. Use a constant from"
                                    + " com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes.",
                            null));
        }
        if (idempotencyToken.length == 0) {
            return ResponseEntity.badRequest()
                    .body(new IngestionResponse(
                            "EMPTY_IDEMPOTENCY_TOKEN",
                            "idempotency token MUST be non-empty per ingestion-semantics.md",
                            null));
        }
        String requestPosition =
                requestId != null && !requestId.isBlank()
                        ? requestId
                        : "sha256:" + sha256Hex(payload);
        ProducerInboundRecord record =
                new ProducerInboundRecord(
                        payload,
                        eventType,
                        schemaHash,
                        List.of(),
                        idempotencyToken,
                        requestPosition);
        try {
            buffer.enqueue(record);
        } catch (InboundBufferFullException e) {
            // REJECT policy fired — surface 503 with the same idempotency token echoed back so
            // the client can retry. The dedup gate will absorb the retry once capacity frees.
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new IngestionResponse("BUFFER_FULL", e.getMessage(), idempotencyTokenHex));
        }
        return ResponseEntity.accepted()
                .body(new IngestionResponse("BUFFERED", null, idempotencyTokenHex));
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public record IngestionResponse(String status, String message, String idempotencyToken) {}
}
