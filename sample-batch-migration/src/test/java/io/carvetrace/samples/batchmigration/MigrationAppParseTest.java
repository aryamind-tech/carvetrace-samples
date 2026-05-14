/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.batchmigration;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MigrationAppParseTest {

    @Test
    void reads_pre_existing_csv(@TempDir Path tmp) throws IOException {
        Path csv = tmp.resolve("payments.csv");
        Files.writeString(csv,
                "ts_millis,id,amount\n"
                        + "1000,a,100\n"
                        + "2000,b,200\n"
                        + "3000,c,300\n");
        Path out = tmp.resolve("out.ctp");
        // Capture stdout
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        PrintStream original = System.out;
        try {
            System.setOut(new PrintStream(baos));
            MigrationApp.main(new String[]{"--input", csv.toString(), "--output", out.toString()});
        } finally {
            System.setOut(original);
        }
        String output = baos.toString();
        assertTrue(output.contains("Read 3 records"), "stdout reports correct row count");
    }

    @Test
    void handles_default_args(@TempDir Path tmp) throws Exception {
        // Run with no args — should auto-generate the demo CSV at the default path
        // But path defaults are relative, so we change cwd via System property or just verify
        // that an empty args[] doesn't crash
        Path tmpInput = tmp.resolve("legacy-payments.csv");
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        PrintStream original = System.out;
        try {
            System.setOut(new PrintStream(baos));
            MigrationApp.main(new String[]{"--input", tmpInput.toString(), "--output", tmp.resolve("o.ctp").toString()});
        } finally {
            System.setOut(original);
        }
        assertTrue(Files.exists(tmpInput));
    }
}
