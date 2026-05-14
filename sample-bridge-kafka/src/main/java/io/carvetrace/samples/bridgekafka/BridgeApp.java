/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.bridgekafka;

import io.carvetrace.sdk.adapter.EventSource;
import io.carvetrace.sdk.adapter.EventSource.RawRecord;
import io.carvetrace.sdk.adapter.kafka.KafkaEventSource;
import java.time.Duration;
import java.util.Iterator;

/**
 * Sample : long-running bridge that reads from Kafka and prints what would be re-signed +
 * republished as a CarveTrace chained event. Wires KafkaEventSource (live mode) + a placeholder
 * sink. Real wiring to CarveBridge orchestrator is the next step.
 *
 * <p>Run with : {@code mvn exec:java -Dexec.mainClass=io.carvetrace.samples.bridgekafka.BridgeApp \
 *   -Dexec.args="kafka.local:9092 my-group incoming-payments"}
 */
public final class BridgeApp {

    public static void main(String[] args) {
        if (args.length < 3) {
            System.err.println("Usage: BridgeApp <bootstrap> <groupId> <topic>");
            System.exit(2);
        }
        try (EventSource source = new KafkaEventSource(args[0], args[1], args[2])) {
            long total = 0;
            // For demo : poll twice then exit
            for (int i = 0; i < 2; i++) {
                Iterator<RawRecord> it = source.poll(Duration.ofSeconds(3));
                while (it.hasNext()) {
                    RawRecord r = it.next();
                    System.out.println("bridge consumed offset=" + r.sourceOffset()
                            + " bytes=" + r.payload().length);
                    total++;
                }
            }
            System.out.println("Bridge demo : " + total + " records consumed");
        }
    }

    private BridgeApp() {}
}
