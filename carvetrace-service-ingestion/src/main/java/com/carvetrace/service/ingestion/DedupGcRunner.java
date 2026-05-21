/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.sdk.adapter.rocksdb.RocksDbProducerContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Schedules {@link RocksDbProducerContext#pruneIdemIndex(long)} on the operator-configured
 * cadence (TD-016 closure). Each tick runs the GC under a Throwable wrap so a single failure
 * does NOT silently kill the executor (same pattern as TsaScheduler.runOnce — see
 * {@code carvetrace-sdk-spring-boot-starter}'s TsaScheduler for the canonical reference).
 *
 * <p>Lifecycle managed by Spring : {@link #start} on {@code @PostConstruct},
 * {@link #stop} on {@code @PreDestroy}. The runner is a no-op when {@code dedup.gc-enabled}
 * is {@code false}.
 *
 * <p><strong>Preimage statement.</strong> The dedup index is NOT in the canonical preimage
 * (Phase 0 verified). Deleting entries does not affect any signed event bytes.
 */
public final class DedupGcRunner {

    private static final Logger LOG = Logger.getLogger(DedupGcRunner.class.getName());

    private final RocksDbProducerContext context;
    private final IngestionProperties.Dedup config;
    private ScheduledExecutorService executor;
    private ScheduledFuture<?> future;

    public DedupGcRunner(RocksDbProducerContext context, IngestionProperties props) {
        this.context = context;
        this.config = props.dedup();
    }

    @PostConstruct
    public void start() {
        if (!config.gcEnabled()) {
            LOG.info("DedupGcRunner disabled (carvetrace.ingestion.dedup.gc-enabled=false)");
            return;
        }
        Duration retention = config.retention();
        Duration interval = config.gcInterval();
        long retentionMillis = retention.toMillis();
        long intervalMillis = interval.toMillis();
        if (intervalMillis < 1_000) {
            throw new IllegalStateException(
                    "carvetrace.ingestion.dedup.gc-interval must be >= 1s ; got " + interval);
        }
        executor =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            Thread t = new Thread(r, "carvetrace-dedup-gc");
                            t.setDaemon(true);
                            return t;
                        });
        future =
                executor.scheduleAtFixedRate(
                        () -> runOnce(retentionMillis),
                        intervalMillis,
                        intervalMillis,
                        TimeUnit.MILLISECONDS);
        LOG.info(
                "DedupGcRunner started : retention=" + retention + " interval=" + interval);
    }

    /**
     * Visible for tests + manual trigger. Wraps the GC in {@code try/catch (Throwable)} so a
     * single failure does NOT silently kill the executor — same Phase-00 lesson the
     * TsaScheduler applies.
     */
    public void runOnce(long retentionMillis) {
        try {
            long pruned = context.pruneIdemIndex(retentionMillis);
            if (pruned > 0) {
                LOG.info("DedupGcRunner pruned " + pruned + " idem-index entries");
            }
        } catch (IOException | RuntimeException t) {
            LOG.log(Level.WARNING, "DedupGcRunner tick failed — keeping executor alive", t);
        }
    }

    @PreDestroy
    public void stop() {
        if (future != null) {
            future.cancel(false);
            future = null;
        }
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                executor.shutdownNow();
            }
            executor = null;
        }
        LOG.info("DedupGcRunner stopped");
    }
}
