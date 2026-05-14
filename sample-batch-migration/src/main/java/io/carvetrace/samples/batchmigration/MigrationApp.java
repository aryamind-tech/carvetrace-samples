/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.batchmigration;

import io.carvetrace.sdk.adapter.EventSource.RawRecord;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Sample : one-shot CSV → .ctp migration. Reads `--input legacy.csv`, emits a sequence of
 * RawRecords, prints the count. Real wiring to CarveMigrator + .ctp output is the
 * next step ; this sample demonstrates the EventSource batch-mode shape.
 */
public final class MigrationApp {

    public static void main(String[] args) throws IOException {
        String input = "legacy-payments.csv";
        String output = "migrated-payments.ctp";
        for (int i = 0; i < args.length - 1; i++) {
            if ("--input".equals(args[i])) input = args[i + 1];
            else if ("--output".equals(args[i])) output = args[i + 1];
        }
        Path inputPath = Paths.get(input);
        if (!Files.exists(inputPath)) {
            System.out.println("Generating demo CSV at " + inputPath);
            try (var w = Files.newBufferedWriter(inputPath)) {
                w.write("ts_millis,id,amount\n");
                long now = System.currentTimeMillis();
                for (int i = 0; i < 100; i++) {
                    w.write((now - i * 60_000L) + ",payment-" + i + "," + (100 * (i + 1)) + "\n");
                }
            }
        }
        List<RawRecord> records = new ArrayList<>();
        try (BufferedReader r = Files.newBufferedReader(inputPath)) {
            String header = r.readLine();
            String line;
            while ((line = r.readLine()) != null) {
                String[] parts = line.split(",", 3);
                long ts = Long.parseLong(parts[0].trim());
                records.add(new RawRecord(line.getBytes(StandardCharsets.UTF_8),
                        "row:" + records.size(), "payment.legacy", ts));
            }
        }
        System.out.println("Read " + records.size() + " records from " + inputPath);
        System.out.println("Output target: " + output);
        System.out.println("Demo run complete — wire to CarveMigrator + FilesystemCarvePackagerWriter to produce a real .ctp.");
    }

    private MigrationApp() {}
}
