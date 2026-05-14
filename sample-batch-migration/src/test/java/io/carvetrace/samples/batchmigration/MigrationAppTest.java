/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.batchmigration;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MigrationAppTest {

    @Test
    void main_generates_demo_csv_when_input_missing(@TempDir Path tmp) throws IOException {
        Path input = tmp.resolve("legacy.csv");
        Path output = tmp.resolve("out.ctp");
        MigrationApp.main(new String[]{"--input", input.toString(), "--output", output.toString()});
        assertTrue(Files.exists(input), "demo CSV auto-generated");
        long lines = Files.lines(input).count();
        assertEquals(101, lines, "header + 100 demo rows");
    }
}
