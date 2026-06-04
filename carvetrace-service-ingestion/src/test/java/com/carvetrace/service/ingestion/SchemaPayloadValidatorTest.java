/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.carvetrace.protocol.ai.proto.AiInferenceEvent;
import com.carvetrace.protocol.ai.proto.HumanOversightEvent;
import com.carvetrace.protocol.lifecycle.LifecycleSchemaHashes;
import com.google.protobuf.ByteString;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * CARVETRACE.FORGEABILITY Phase C — pins the SchemaPayloadValidator contract directly
 * (the controller smokes exercise it through HTTP ; this pins the unit-level invariants).
 */
class SchemaPayloadValidatorTest {

    @Test
    void honest_typed_payload_is_valid() {
        byte[] payload =
                AiInferenceEvent.newBuilder()
                        .setModelId("m")
                        .setModelVersionHash(ByteString.copyFrom(new byte[32]))
                        .build()
                        .toByteArray();
        SchemaPayloadValidator.Result r =
                SchemaPayloadValidator.validate(LifecycleSchemaHashes.AI_INFERENCE, payload);
        assertEquals(SchemaPayloadValidator.Outcome.VALID, r.outcome());
    }

    @Test
    void payload_X_stamped_as_type_Y_is_rejected() {
        // The Phase C attack vector : HumanOversightEvent bytes stamped with AI_INFERENCE.
        byte[] oversight =
                HumanOversightEvent.newBuilder()
                        .setInferenceEventHash(ByteString.copyFrom(new byte[32]))
                        .setReviewerKeyFingerprint(ByteString.copyFrom(new byte[32]))
                        .setReviewerId("alice")
                        .setRationale("this string makes the wire layout differ materially")
                        .build()
                        .toByteArray();
        SchemaPayloadValidator.Result r =
                SchemaPayloadValidator.validate(LifecycleSchemaHashes.AI_INFERENCE, oversight);
        assertNotEquals(SchemaPayloadValidator.Outcome.VALID, r.outcome());
        // The exact failure mode depends on the wire-layout overlap : either the parser
        // rejects outright (PARSE_FAILED) or absorbs unknown fields then re-serialise
        // differs (ROUND_TRIP_MISMATCH). Both are correct outcomes from the validator's
        // contract — the network boundary refuses the write.
    }

    @Test
    void garbage_payload_is_rejected_as_parse_failed_or_roundtrip_mismatch() {
        byte[] junk = {0x01, 0x02, 0x03, 0x04, 0x05};
        SchemaPayloadValidator.Result r =
                SchemaPayloadValidator.validate(LifecycleSchemaHashes.AI_INFERENCE, junk);
        assertNotEquals(SchemaPayloadValidator.Outcome.VALID, r.outcome());
    }

    @Test
    void unregistered_schema_hash_is_rejected() {
        byte[] junkHash = new byte[32]; // all zeros — not a real descriptor hash
        byte[] anyPayload = new byte[10];
        SchemaPayloadValidator.Result r = SchemaPayloadValidator.validate(junkHash, anyPayload);
        assertEquals(SchemaPayloadValidator.Outcome.UNREGISTERED_TYPE, r.outcome());
    }

    @Test
    void registry_covers_every_LifecycleSchemaHashes_constant() throws Exception {
        // CARVETRACE.FORGEABILITY Phase C coverage pin : every public static 32-byte field
        // on LifecycleSchemaHashes MUST have a Parser registered in SchemaPayloadValidator.
        // A new constant added without a parser would silently surface as UNREGISTERED_TYPE
        // at the network boundary even for honest writes — this test catches that drift
        // at compile/test time instead of in prod.
        Set<String> declared = new LinkedHashSet<>();
        for (Field f : LifecycleSchemaHashes.class.getDeclaredFields()) {
            int mods = f.getModifiers();
            if (!Modifier.isPublic(mods) || !Modifier.isStatic(mods)) continue;
            if (f.getType() != byte[].class) continue;
            byte[] v = (byte[]) f.get(null);
            if (v != null && v.length == 32) {
                declared.add(HexFormat.of().formatHex(v));
            }
        }
        Set<String> registered = SchemaPayloadValidator.registeredHashes();
        // Every declared constant must be in the registered set ; extras are harmless
        // (forward-compat) but missing entries break honest writes.
        for (String hex : declared) {
            if (!registered.contains(hex)) {
                throw new AssertionError(
                        "LifecycleSchemaHashes declares a constant whose hex "
                                + hex
                                + " is NOT registered in SchemaPayloadValidator.REGISTRY ; add"
                                + " the matching Parser or honest writes of that type will be"
                                + " refused as UNREGISTERED_TYPE at the network boundary");
            }
        }
        assertEquals(
                declared.size(),
                registered.size(),
                "declared LifecycleSchemaHashes count ("
                        + declared.size()
                        + ") must match SchemaPayloadValidator.REGISTRY size ("
                        + registered.size()
                        + ")");
    }
}
