/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.protocol.producer.WriteResult;
import com.carvetrace.sdk.chain.ProducerContext;
import com.carvetrace.sdk.ingestion.BufferedProducerEventSource;
import com.carvetrace.sdk.ingestion.ProducerInboundRecord;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Background single-writer drain : pulls records from the {@link BufferedProducerEventSource}
 * one-at-a-time and writes them to the {@link ProducerContext} (dedup-gated). On a successful
 * write (Written OR Deduplicated — both are ack states per the at-least-once + dedup contract),
 * advances the buffer's commit cursor.
 *
 * <p>This is the producer-side counterpart of the at-least-once + dedup pipeline. Runs on a
 * dedicated daemon thread for the lifetime of the Spring context.
 *
 * <p><strong>Preimage statement.</strong> This class wires the source (transports filled proto
 * bytes) to the writer ({@code writeEvent} — the only thing that builds preimage and signs). The
 * payload bytes pass through unchanged. No hashing or signing happens here.
 *
 * <p><strong>Throwable safety.</strong> A drain-loop callback that throws an unhandled exception
 * would propagate out of the source's {@code start()} method and kill the thread — silently
 * stopping the chain drain. The callback wraps {@code writeEvent} in {@code try/catch Throwable}
 * so a transient IOException does NOT terminate the loop. Same pattern as
 * {@code TsaScheduler.runOnce}.
 */
public final class DrainRunner {

    private static final Logger LOG = Logger.getLogger(DrainRunner.class.getName());

    private final BufferedProducerEventSource source;
    private final ProducerContext context;
    private Thread thread;

    public DrainRunner(BufferedProducerEventSource source, ProducerContext context) {
        this.source = source;
        this.context = context;
    }

    @PostConstruct
    public void start() {
        thread = new Thread(this::runLoop, "carvetrace-ingestion-drain");
        thread.setDaemon(true);
        thread.start();
        LOG.info("carvetrace-ingestion-drain started ; producer=" + context.producerId()
                + " shard=" + context.shardId());
    }

    @PreDestroy
    public void stop() {
        try {
            source.close();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "source.close() threw", e);
        }
        if (thread != null) {
            try {
                thread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        LOG.info("carvetrace-ingestion-drain stopped");
    }

    private void runLoop() {
        // BufferedProducerEventSource.start blocks for the lifetime of the source. The callback
        // is invoked sequentially on this thread by contract (Phase 2 ProducerEventSource).
        source.start(this::onRecord);
    }

    /**
     * Per-record callback. Calls {@code writeEvent} and, on a known result, advances the buffer
     * cursor. A Throwable on writeEvent is logged but does NOT propagate — the loop continues
     * with the next record. (Crash-then-restart returns to this record via the dedup gate.)
     */
    private void onRecord(ProducerInboundRecord r) {
        try {
            WriteResult result =
                    context.writeEvent(
                            r.payload(),
                            r.eventType(),
                            r.schemaHash(),
                            r.intendedAfter(),
                            r.idempotencyToken());
            // Both Written and Deduplicated are ack states per the ingestion-semantics
            // contract — advance the buffer cursor in both cases. (chain-first commit order)
            if (result instanceof WriteResult.Written || result instanceof WriteResult.Deduplicated) {
                source.commitDurable(r.sourcePosition());
            }
        } catch (Throwable t) {
            // Do NOT advance the cursor on failure — the buffer keeps the record pending for
            // the next iteration. The next attempt will re-drain it ; the dedup gate ensures
            // a successful retry doesn't append a duplicate event.
            LOG.log(Level.WARNING,
                    "drain.writeEvent failed for sourcePosition=" + r.sourcePosition()
                            + " — keeping record pending for retry",
                    t);
        }
    }
}
