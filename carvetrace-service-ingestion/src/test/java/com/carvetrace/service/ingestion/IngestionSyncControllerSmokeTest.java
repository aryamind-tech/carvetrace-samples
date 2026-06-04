/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import com.carvetrace.sdk.adapter.rocksdb.RocksDbProducerContext;
import java.io.IOException;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.HexFormat;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Pins the H2 sync-ingest contract :
 *
 * <ul>
 *   <li>Sync POST returns 200 + WRITTEN + the 64-char chain event hash.
 *   <li>Sync POST with the same token a second time returns 200 + DEDUPLICATED + the
 *       SAME event hash (the dedup gate fired ; only one event on the chain).
 *   <li>Sync after async-with-same-token (or vice versa) hits the dedup gate too —
 *       both paths share the same writeEvent method, so the gate is single source of
 *       truth regardless of which surface ingested the event.
 *   <li>Invalid hex / wrong-width schema_hash / empty token surface 400 just like the
 *       async path.
 * </ul>
 *
 * <p>Uses a real RocksDbProducerContext over a TempDir so the dedup gate exercises real
 * RocksDB. No Spring context — standalone MockMvc with the controller directly.
 */
class IngestionSyncControllerSmokeTest {

    // CARVETRACE.SCHEMA_INTEGRITY Phase 1 + FORGEABILITY Phase C — the sync controller
    // also rejects unrecognized schema_hashes AND payloads that don't round-trip through
    // the typed proto the hash pins. Use real LifecycleSchemaHashes constant + real
    // typed-proto payload for happy-path coverage.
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

    private static KeyPair keyPair;

    @BeforeAll
    static void generateKey() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        keyPair = g.generateKeyPair();
    }

    private static MockMvc mvcOver(RocksDbProducerContext ctx) {
        return standaloneSetup(new IngestionSyncController(ctx)).build();
    }

    @Test
    void sync_post_returns_200_WRITTEN_and_event_hash(@TempDir Path tmp) throws Exception {
        try (RocksDbProducerContext ctx =
                new RocksDbProducerContext("payments", 0, tmp, keyPair)) {
            MockMvc mvc = mvcOver(ctx);
            mvc.perform(
                            post("/ingest-sync")
                                    .contentType("application/x-protobuf")
                                    .header("X-CarveTrace-Event-Type", "ai.inference")
                                    .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                    .header(
                                            "X-CarveTrace-Idempotency-Token",
                                            "0102deadbeef")
                                    .content(VALID_AI_INFERENCE_PAYLOAD))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("WRITTEN"))
                    .andExpect(jsonPath("$.eventHash").isString())
                    .andExpect(jsonPath("$.eventHash").value(org.hamcrest.Matchers.matchesRegex(
                            "[0-9a-f]{64}")));
        }
    }

    @Test
    void sync_post_same_token_twice_yields_DEDUPLICATED_same_hash(@TempDir Path tmp)
            throws Exception {
        try (RocksDbProducerContext ctx =
                new RocksDbProducerContext("payments", 0, tmp, keyPair)) {
            MockMvc mvc = mvcOver(ctx);
            String token = "ababcd";
            String firstHash = extractHash(
                    mvc,
                    "ai.inference",
                    VALID_SCHEMA_HEX,
                    token,
                    VALID_AI_INFERENCE_PAYLOAD,
                    "WRITTEN");
            // Same token again → DEDUPLICATED + same hash.
            String secondHash = extractHash(
                    mvc,
                    "ai.inference",
                    VALID_SCHEMA_HEX,
                    token,
                    VALID_AI_INFERENCE_PAYLOAD,
                    "DEDUPLICATED");
            assertEquals(firstHash, secondHash,
                    "DEDUPLICATED response MUST echo the original event hash");
        }
    }

    @Test
    void dedup_gate_fires_when_async_already_wrote(@TempDir Path tmp) throws Exception {
        // VIGILANCE POINT (from H2 operator decision) : the sync path MUST share the
        // dedup gate with the async path, otherwise a sync-then-async replay (or vice
        // versa) of the same token would write a duplicate event. Both paths call
        // RocksDbProducerContext.writeEvent which CONTAINS the dedup gate — this test
        // verifies that contract by writing once "as async" (calling writeEvent directly
        // simulating the drain) then calling /ingest-sync with the SAME token and
        // expecting DEDUPLICATED + the original hash.
        try (RocksDbProducerContext ctx =
                new RocksDbProducerContext("payments", 0, tmp, keyPair)) {
            byte[] token = new byte[] {(byte) 0xAA, (byte) 0xBB};
            // Simulate the async drain having processed this event already.
            var asyncResult =
                    ctx.writeEvent(
                            VALID_AI_INFERENCE_PAYLOAD,
                            "ai.inference",
                            new byte[32],
                            java.util.List.of(),
                            token);
            String asyncHash =
                    HexFormat.of().formatHex(asyncResult.eventHash().toByteArray());

            // Now /ingest-sync the same logical event with the same token. MUST dedup.
            MockMvc mvc = mvcOver(ctx);
            String syncHash =
                    extractHash(
                            mvc,
                            "ai.inference",
                            VALID_SCHEMA_HEX,
                            HexFormat.of().formatHex(token),
                            VALID_AI_INFERENCE_PAYLOAD,
                            "DEDUPLICATED");
            assertEquals(
                    asyncHash, syncHash,
                    "sync after async with same token MUST dedup to the original hash");
        }
    }

    @Test
    void invalid_schema_hash_width_returns_400(@TempDir Path tmp) throws Exception {
        try (RocksDbProducerContext ctx =
                new RocksDbProducerContext("payments", 0, tmp, keyPair)) {
            MockMvc mvc = mvcOver(ctx);
            mvc.perform(
                            post("/ingest-sync")
                                    .contentType("application/x-protobuf")
                                    .header("X-CarveTrace-Event-Type", "ai.inference")
                                    .header("X-CarveTrace-Schema-Hash", "abcd")
                                    .header(
                                            "X-CarveTrace-Idempotency-Token", "deadbeef")
                                    .content(new byte[] {1}))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("INVALID_SCHEMA_HASH"));
        }
    }

    @Test
    void empty_idempotency_token_returns_400(@TempDir Path tmp) throws Exception {
        try (RocksDbProducerContext ctx =
                new RocksDbProducerContext("payments", 0, tmp, keyPair)) {
            MockMvc mvc = mvcOver(ctx);
            mvc.perform(
                            post("/ingest-sync")
                                    .contentType("application/x-protobuf")
                                    .header("X-CarveTrace-Event-Type", "ai.inference")
                                    .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                    .header("X-CarveTrace-Idempotency-Token", "")
                                    .content(new byte[] {1}))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("EMPTY_IDEMPOTENCY_TOKEN"));
        }
    }

    @Test
    void unknown_schema_hash_returns_400_unknown_schema_hash(@TempDir Path tmp) throws Exception {
        // CARVETRACE.SCHEMA_INTEGRITY Phase 1 smoke 2b (sync endpoint) — unknown 32-byte
        // discriminators MUST be refused at the sync endpoint too, otherwise callers could
        // side-step the async gate.
        try (RocksDbProducerContext ctx =
                new RocksDbProducerContext("payments", 0, tmp, keyPair)) {
            MockMvc mvc = mvcOver(ctx);
            String junkSchemaHashHex = HexFormat.of().formatHex(new byte[32]);
            mvc.perform(
                            post("/ingest-sync")
                                    .contentType("application/x-protobuf")
                                    .header("X-CarveTrace-Event-Type", "ai.inference")
                                    .header("X-CarveTrace-Schema-Hash", junkSchemaHashHex)
                                    .header("X-CarveTrace-Idempotency-Token", "deadbeef")
                                    .content(new byte[] {1}))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("UNKNOWN_SCHEMA_HASH"));
        }
    }

    @Test
    void invalid_hex_in_headers_returns_400(@TempDir Path tmp) throws Exception {
        try (RocksDbProducerContext ctx =
                new RocksDbProducerContext("payments", 0, tmp, keyPair)) {
            MockMvc mvc = mvcOver(ctx);
            mvc.perform(
                            post("/ingest-sync")
                                    .contentType("application/x-protobuf")
                                    .header("X-CarveTrace-Event-Type", "ai.inference")
                                    .header(
                                            "X-CarveTrace-Schema-Hash", "not-hex-bytes!!")
                                    .header("X-CarveTrace-Idempotency-Token", "deadbeef")
                                    .content(new byte[] {1}))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("INVALID_HEX"));
        }
    }

    /** Submit + extract the event hash from the response. Asserts the expected status. */
    private static String extractHash(
            MockMvc mvc,
            String eventType,
            String schemaHex,
            String tokenHex,
            byte[] payload,
            String expectedStatus)
            throws Exception {
        var mvcResult =
                mvc.perform(
                                post("/ingest-sync")
                                        .contentType("application/x-protobuf")
                                        .header("X-CarveTrace-Event-Type", eventType)
                                        .header("X-CarveTrace-Schema-Hash", schemaHex)
                                        .header(
                                                "X-CarveTrace-Idempotency-Token", tokenHex)
                                        .content(payload))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value(expectedStatus))
                        .andReturn();
        String body = mvcResult.getResponse().getContentAsString();
        // Parse eventHash from the JSON ; standalone MockMvc doesn't expose Jackson by default.
        int idx = body.indexOf("\"eventHash\":\"");
        assertTrue(idx >= 0, "response JSON missing eventHash : " + body);
        int start = idx + "\"eventHash\":\"".length();
        int end = body.indexOf('"', start);
        return body.substring(start, end);
    }

    @Test
    void smoke_C_attack_payload_X_stamped_as_type_Y_is_rejected_at_sync_endpoint(
            @TempDir Path tmp) throws Exception {
        // CARVETRACE.FORGEABILITY Phase C gap-close proof on /ingest-sync — same shape as
        // the async controller's smoke. HumanOversightEvent payload stamped with the
        // AI_INFERENCE schema_hash must fail validation BEFORE reaching writeEvent.
        try (RocksDbProducerContext ctx =
                new RocksDbProducerContext("payments", 0, tmp, keyPair)) {
            MockMvc mvc = mvcOver(ctx);
            byte[] oversightPayload =
                    com.carvetrace.protocol.ai.proto.HumanOversightEvent.newBuilder()
                            .setInferenceEventHash(
                                    com.google.protobuf.ByteString.copyFrom(new byte[32]))
                            .setReviewerKeyFingerprint(
                                    com.google.protobuf.ByteString.copyFrom(new byte[32]))
                            .setReviewerId("alice")
                            .setRationale("a rationale that materially differs from any"
                                    + " ai-inference wire encoding")
                            .build()
                            .toByteArray();
            mvc.perform(
                            post("/ingest-sync")
                                    .contentType("application/x-protobuf")
                                    .header("X-CarveTrace-Event-Type", "ai.inference")
                                    .header("X-CarveTrace-Schema-Hash", VALID_SCHEMA_HEX)
                                    .header("X-CarveTrace-Idempotency-Token", "deadbeef")
                                    .content(oversightPayload))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("SCHEMA_PAYLOAD_MISMATCH"));
        }
    }

    /** Suppress unused-fixture warnings in IDE — keeps the @TempDir slot referenced. */
    @SuppressWarnings("unused")
    private static void touchTempDir(Path tmp) throws IOException {
        // intentionally empty
    }
}
