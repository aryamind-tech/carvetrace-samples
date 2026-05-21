/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * CarveTrace service-mode ingestion runtime entry point.
 *
 * <p>Pipeline :
 *
 * <pre>{@code
 * foreign client (Python SDK / HTTP) POSTs filled proto bytes →
 *   /ingest endpoint → InboundBuffer (RocksDB, bounded) →
 *   BufferedProducerEventSource (Phase 2 SPI) →
 *   DrainRunner (single-writer thread) →
 *   ProducerContext.writeEvent (Phase 0 dedup gate) →
 *   chain → TsaScheduler auto-anchors (Phase 5)
 * }</pre>
 *
 * <p>Single-tenant by design : one producerId / shardId / signing key / data dir per
 * deployment. Operators run N instances for N tenants. Multi-tenant is out of scope for v0.4.
 */
@SpringBootApplication
public class IngestionServiceApp {

    public static void main(String[] args) {
        SpringApplication.run(IngestionServiceApp.class, args);
    }
}
