/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import com.carvetrace.sdk.ingestion.InboundBuffer;
import com.carvetrace.sdk.ingestion.InboundBufferFullException;
import com.carvetrace.sdk.ingestion.InboundBufferFullPolicy;
import com.carvetrace.sdk.ingestion.ProducerInboundRecord;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Smoke-test for the {@link IngestionController} → {@link InboundBuffer} translation : headers
 * parsed, error responses produced for bad input, 202 + buffer enqueue for the happy path.
 *
 * <p>Uses MockMvc standalone (no Spring context) with an in-memory mock buffer — so the test
 * is fast and does not pull in {@link IngestionConfig}, signing key generation, or RocksDB.
 * The full end-to-end chain extension is already pinned by
 * {@code RocksDbBufferDedupIntegrationTest} in the adapter ; this test only verifies the
 * controller layer correctly translates HTTP → record.
 */
class IngestionControllerSmokeTest {

    // CARVETRACE.SCHEMA_INTEGRITY Phase 1 + FORGEABILITY Phase C — the controller now
    // rejects any unrecognized schema_hash AND any payload that doesn't round-trip
    // through the typed proto the hash pins. Use a real LifecycleSchemaHashes constant
    // AND a real typed-proto payload for happy-path coverage.
    private static final String VALID_SCHEMA_HEX =
            HexFormat.of()
                    .formatHex(com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes.AI_INFERENCE);
    private static final byte[] VALID_AI_INFERENCE_PAYLOAD =
            com.carvetrace.protocol.ai.proto.AiInferenceEvent.newBuilder()
                    .setModelId("credit-risk-v3")
                    .setModelVersionHash(
                            com.google.protobuf.ByteString.copyFrom(new byte[32]))
                    .build()
                    .toByteArray();
    private static final String VALID_TOKEN_HEX = "0102deadbeef";

    private MockInboundBuffer buffer;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        buffer = new MockInboundBuffer();
        mvc = standaloneSetup(new IngestionController(buffer)).build();
    }

    @Test
    void happy_path_returns_202_and_buffers() throws Exception {
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                .header("X-CarveTrace-Idempotency-Token", VALID_TOKEN_HEX)
                                .header("X-CarveTrace-Request-Id", "client-req-1")
                                .content(VALID_AI_INFERENCE_PAYLOAD))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("BUFFERED"))
                .andExpect(jsonPath("$.idempotencyToken").value(VALID_TOKEN_HEX));
        ProducerInboundRecord enqueued = buffer.lastEnqueued.get();
        if (enqueued == null) throw new AssertionError("controller did not enqueue");
        if (!enqueued.eventType().equals("ai.inference")) {
            throw new AssertionError("eventType not propagated : " + enqueued.eventType());
        }
        if (!enqueued.sourcePosition().equals("client-req-1")) {
            throw new AssertionError("sourcePosition should echo X-CarveTrace-Request-Id");
        }
    }

    @Test
    void happy_path_without_request_id_falls_back_to_sha256() throws Exception {
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                .header("X-CarveTrace-Idempotency-Token", VALID_TOKEN_HEX)
                                .content(VALID_AI_INFERENCE_PAYLOAD))
                .andExpect(status().isAccepted());
        ProducerInboundRecord enqueued = buffer.lastEnqueued.get();
        if (enqueued == null) throw new AssertionError("controller did not enqueue");
        if (!enqueued.sourcePosition().startsWith("sha256:")) {
            throw new AssertionError(
                    "sourcePosition without X-CarveTrace-Request-Id should be sha256-derived ; got "
                            + enqueued.sourcePosition());
        }
    }

    @Test
    void wrong_schema_hash_width_returns_400() throws Exception {
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                .header("X-CarveTrace-Schema-Hash", "1234") // 2 bytes, not 32
                                .header("X-CarveTrace-Idempotency-Token", VALID_TOKEN_HEX)
                                .content(new byte[] {1, 2, 3}))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("INVALID_SCHEMA_HASH"));
    }

    @Test
    void empty_idempotency_token_returns_400() throws Exception {
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                .header("X-CarveTrace-Idempotency-Token", "")
                                .content(new byte[] {1, 2, 3}))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("EMPTY_IDEMPOTENCY_TOKEN"));
    }

    @Test
    void unknown_schema_hash_returns_400_unknown_schema_hash() throws Exception {
        // CARVETRACE.SCHEMA_INTEGRITY Phase 1 smoke 2b — server side rejects any 32-byte
        // value that is not a registered LifecycleSchemaHashes constant. Width is OK, hex is
        // OK, but the value is junk — the controller MUST refuse the enqueue.
        String junkSchemaHashHex =
                HexFormat.of().formatHex(new byte[32]); // 32 zero bytes, not registered
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                .header("X-CarveTrace-Schema-Hash", junkSchemaHashHex)
                                .header("X-CarveTrace-Idempotency-Token", VALID_TOKEN_HEX)
                                .content(new byte[] {1, 2, 3}))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("UNKNOWN_SCHEMA_HASH"));
    }

    @Test
    void invalid_hex_in_schema_or_token_returns_400() throws Exception {
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                .header("X-CarveTrace-Schema-Hash", "not-hex-bytes!!")
                                .header("X-CarveTrace-Idempotency-Token", VALID_TOKEN_HEX)
                                .content(new byte[] {1, 2, 3}))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("INVALID_HEX"));
    }

    @Test
    void buffer_full_returns_503_with_token() throws Exception {
        // CARVETRACE.FORGEABILITY Phase C — exercise the buffer-full path with a real
        // typed-proto payload (junk bytes now hit SCHEMA_PAYLOAD_MISMATCH before reaching
        // the buffer ; this test pins the BUFFER_FULL → 503 contract, not validation).
        buffer.shouldThrowFull = true;
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                .header("X-CarveTrace-Idempotency-Token", VALID_TOKEN_HEX)
                                .content(VALID_AI_INFERENCE_PAYLOAD))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("BUFFER_FULL"))
                .andExpect(jsonPath("$.idempotencyToken").value(VALID_TOKEN_HEX));
    }

    @Test
    void payload_passes_through_byte_identically() throws Exception {
        // CARVETRACE.FORGEABILITY Phase C — the byte-identity invariant still holds, just
        // exercised through a real typed-proto payload now that the controller refuses
        // arbitrary byte sequences. The producer signs the canonical preimage bytes ;
        // the buffer MUST forward exactly what arrived on the wire.
        byte[] originalPayload = VALID_AI_INFERENCE_PAYLOAD;
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                .header("X-CarveTrace-Idempotency-Token", VALID_TOKEN_HEX)
                                .content(originalPayload))
                .andExpect(status().isAccepted());
        ProducerInboundRecord enqueued = buffer.lastEnqueued.get();
        if (enqueued == null) throw new AssertionError("not enqueued");
        byte[] got = enqueued.payload();
        if (got.length != originalPayload.length) {
            throw new AssertionError("payload length mismatch");
        }
        for (int i = 0; i < got.length; i++) {
            if (got[i] != originalPayload[i]) {
                throw new AssertionError(
                        "payload byte " + i + " differs : expected " + originalPayload[i]
                                + ", got " + got[i]);
            }
        }
    }

    @Test
    void smoke_C_attack_payload_X_stamped_as_type_Y_is_rejected() throws Exception {
        // CARVETRACE.FORGEABILITY Phase C gap-close proof : a HumanOversightEvent payload
        // stamped with the AI_INFERENCE schema_hash. Pre-Phase-C this passed (set membership
        // saw a known hash, bytes went through). Post-Phase-C the server's hash↔payload
        // cross-check refuses : the parser for AI_INFERENCE either fails on the wire bytes
        // OR succeeds but the round-trip differs, surfacing SCHEMA_PAYLOAD_MISMATCH.
        byte[] oversightPayload =
                com.carvetrace.protocol.ai.proto.HumanOversightEvent.newBuilder()
                        .setInferenceEventHash(
                                com.google.protobuf.ByteString.copyFrom(new byte[32]))
                        .setReviewerKeyFingerprint(
                                com.google.protobuf.ByteString.copyFrom(new byte[32]))
                        .setReviewerId("alice")
                        .setRationale(
                                "this is a long enough reason to materially differ from any"
                                        + " ai-inference wire encoding")
                        .build()
                        .toByteArray();
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                // ↑ stamped as inference (registry hash), payload is oversight
                                .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                .header("X-CarveTrace-Idempotency-Token", VALID_TOKEN_HEX)
                                .content(oversightPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("SCHEMA_PAYLOAD_MISMATCH"));
        // And the attack MUST not have reached the buffer.
        if (buffer.lastEnqueued.get() != null) {
            throw new AssertionError(
                    "Phase C : a stamped-as-wrong-type payload reached the buffer ; the network"
                            + " boundary did NOT refuse the attack");
        }
    }

    @Test
    void smoke_C_garbage_payload_with_valid_schema_hash_is_rejected() throws Exception {
        // Junk bytes stamped with a registered schema_hash — pre-Phase-C accepted, post-Phase-C
        // refused (parser fails OR round-trip differs).
        byte[] junk = {0x01, 0x02, 0x03, 0x04, 0x05};
        mvc.perform(
                        post("/ingest")
                                .contentType("application/x-protobuf")
                                .header("X-CarveTrace-Event-Type", "ai.inference")
                                .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                .header("X-CarveTrace-Idempotency-Token", VALID_TOKEN_HEX)
                                .content(junk))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("SCHEMA_PAYLOAD_MISMATCH"));
        if (buffer.lastEnqueued.get() != null) {
            throw new AssertionError("Phase C : junk payload reached the buffer");
        }
    }

    /** In-memory buffer for the controller smoke tests. */
    static class MockInboundBuffer implements InboundBuffer {
        final AtomicReference<ProducerInboundRecord> lastEnqueued = new AtomicReference<>();
        volatile boolean shouldThrowFull = false;

        @Override
        public void enqueue(ProducerInboundRecord record) {
            if (shouldThrowFull) {
                throw new InboundBufferFullException(10, 10);
            }
            lastEnqueued.set(record);
        }

        @Override
        public void drain(Consumer<ProducerInboundRecord> callback) {}

        @Override
        public void commitDurable(String sourcePosition) {}

        @Override
        public long pending() {
            return 0;
        }

        @Override
        public long capacity() {
            return 10;
        }

        @Override
        public InboundBufferFullPolicy fullPolicy() {
            return InboundBufferFullPolicy.REJECT;
        }

        @Override
        public void close() {}
    }
}
