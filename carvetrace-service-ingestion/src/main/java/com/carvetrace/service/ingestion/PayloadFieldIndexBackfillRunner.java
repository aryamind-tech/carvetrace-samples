/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.sdk.adapter.rocksdb.IndexableFieldExtractor;
import com.carvetrace.sdk.adapter.rocksdb.RocksDbProducerContext;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

/**
 * Phase D.3 — eager-startup backfill of the payload-field side-index for events that pre-date
 * the writer hook. Fires once on {@link ApplicationReadyEvent} ; runs async on a non-Tomcat
 * thread so it doesn't delay readiness ; idempotent (short-circuits when the index already
 * has at least one entry).
 *
 * <p>The walk is O(N) on the existing chain length ; for the demo chain (~30 events) it's
 * sub-second. On 100k events expect ~10s of work. If you've added a new indexed field to the
 * extractor's mapping and need to re-backfill across the historical chain, force it via the
 * CLI : {@code carvetrace index rebuild} (planned, not in D.3 scope).
 *
 * <p>The backfill HOLDS the primary RocksDB write lock through {@link
 * RocksDbProducerContext#backfillPayloadFieldIndex} ; concurrent writeEvent calls from the
 * drain runner serialize on the same {@code synchronized} monitor. In practice the drain
 * runner is also async + driven by the inbound buffer, so a fresh-start scenario with the
 * buffer empty means the backfill completes before any new write contends. Mid-run
 * contention is acceptable — the drain just waits its turn.
 */
public final class PayloadFieldIndexBackfillRunner {

    private static final Logger LOG = LoggerFactory.getLogger(PayloadFieldIndexBackfillRunner.class);

    private final RocksDbProducerContext context;
    private final IndexableFieldExtractor extractor;

    public PayloadFieldIndexBackfillRunner(
            RocksDbProducerContext context, IndexableFieldExtractor extractor) {
        this.context = context;
        this.extractor = extractor;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        CompletableFuture.runAsync(this::backfillIfNeeded);
    }

    /** Visible for testing — direct invocation skips the async/event wrap. */
    void backfillIfNeeded() {
        try {
            if (context.hasAnyPayloadFieldIndexEntry()) {
                LOG.info(
                        "Payload-field index already populated — skipping startup backfill"
                                + " (use `carvetrace index rebuild` to force a re-walk).");
                return;
            }
            long startNanos = System.nanoTime();
            long indexed = context.backfillPayloadFieldIndex(extractor);
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            LOG.info(
                    "Payload-field index startup backfill : indexed={} events in {} ms",
                    indexed,
                    elapsedMs);
        } catch (IOException e) {
            LOG.warn(
                    "Payload-field index startup backfill failed — events keep writing"
                            + " without index entries until next restart : {}",
                    e.toString());
        } catch (RuntimeException e) {
            LOG.warn("Payload-field index startup backfill threw : {}", e.toString());
        }
    }
}
