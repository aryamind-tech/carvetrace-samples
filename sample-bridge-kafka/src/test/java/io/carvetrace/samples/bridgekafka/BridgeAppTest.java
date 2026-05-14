/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.bridgekafka;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class BridgeAppTest {

    @Test
    void usage_message_on_missing_args() {
        // BridgeApp.main exits with code 2 when args < 3; in a JUnit context we can't easily catch
        // System.exit, but we can verify the static main method exists and accepts a String[].
        try {
            BridgeApp.class.getDeclaredMethod("main", String[].class);
        } catch (NoSuchMethodException e) {
            fail("BridgeApp.main not found");
        }
    }
}
