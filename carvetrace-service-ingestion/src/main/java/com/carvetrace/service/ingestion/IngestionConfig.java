/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.sdk.adapter.rocksdb.RocksDbInboundBuffer;
import com.carvetrace.sdk.adapter.rocksdb.RocksDbProducerContext;
import com.carvetrace.sdk.chain.ProducerContext;
import com.carvetrace.sdk.ingestion.BufferedProducerEventSource;
import com.carvetrace.sdk.ingestion.InboundBuffer;
import java.io.IOException;
import java.security.KeyPair;
import java.util.function.Supplier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring wiring for the ingestion service runtime. Builds the producer-side pipeline :
 *
 * <pre>{@code
 * client POST → IngestionController → InboundBuffer (RocksDB, bounded) →
 *               BufferedProducerEventSource (Phase 2 SPI) →
 *               DrainRunner (single-writer thread) →
 *               ProducerContext.writeEvent (Phase 0 dedup gate) →
 *               chain (events + envelopes RocksDB)
 * }</pre>
 *
 * <p>Also wires the two suppliers the {@code CarveTimestampingAutoConfiguration} needs to
 * automatically anchor the chain : {@code carveTraceChainHeadSupplier} +
 * {@code carveTraceChainSeqSupplier}. These point at the ingestion service's running
 * {@code ProducerContext}, so the TSA scheduler ticks against the live chain head.
 *
 * <p><strong>Preimage statement.</strong> Nothing in this class builds or signs a preimage.
 * Beans wire transport (buffer + drain) and observation (suppliers for the TSA scheduler). The
 * canonical preimage is built by {@code RocksDbProducerContext.writeEvent} only.
 */
@Configuration
@EnableConfigurationProperties(IngestionProperties.class)
public class IngestionConfig {

    /**
     * Producer signing key. Loaded once at startup ; held in heap for the process lifetime.
     * (Hot rotation is out of scope for v0.4 — TD-tracked separately.)
     */
    @Bean
    public KeyPair producerKeyPair(IngestionProperties props) throws Exception {
        return KeyMaterial.loadOrCreate(props.keyPath());
    }

    /**
     * Chain producer. Single-writer per (producerId, shardId) — the drain thread is its only
     * caller. Closed by Spring on context shutdown (AutoCloseable).
     *
     * <p>Returns the concrete {@link RocksDbProducerContext} (not the {@link ProducerContext}
     * interface) so {@link DedupGcRunner} can call {@code pruneIdemIndex} — the prune method
     * is RocksDB-specific and lives on the concrete class. Other downstream beans depending
     * on the interface still see it correctly via Spring's polymorphic dispatch.
     */
    @Bean(destroyMethod = "close")
    public RocksDbProducerContext producerContext(IngestionProperties props, KeyPair keyPair)
            throws IOException {
        return new RocksDbProducerContext(
                props.producerId(), props.shardId(), props.dataDir(), keyPair);
    }

    /** Dedup-index GC runner — periodic prune per the operator's retention window. */
    @Bean
    public DedupGcRunner dedupGcRunner(
            RocksDbProducerContext context, IngestionProperties props) {
        return new DedupGcRunner(context, props);
    }

    /**
     * Client-cert subject observability filter for mTLS-protected /ingest requests. No-op when
     * the request did not present a client cert (e.g. management port, dev-profile plain HTTP).
     */
    @Bean
    public ClientCertObservabilityFilter clientCertObservabilityFilter() {
        return new ClientCertObservabilityFilter();
    }

    /**
     * Inbound buffer. Bounded — the operator picked BLOCK or REJECT in
     * {@code carvetrace.ingestion.buffer.full-policy}. WAL-fsynced on enqueue + commit.
     */
    @Bean(destroyMethod = "close")
    public InboundBuffer inboundBuffer(IngestionProperties props) throws IOException {
        return new RocksDbInboundBuffer(
                props.buffer().dir(),
                props.buffer().capacity(),
                props.buffer().fullPolicy());
    }

    /** Bridges the buffer to the producer-side {@code ProducerEventSource} SPI. */
    @Bean(destroyMethod = "close")
    public BufferedProducerEventSource bufferedSource(InboundBuffer buffer) {
        return new BufferedProducerEventSource(buffer);
    }

    /** Single-writer drain thread. Lifecycle managed via @PostConstruct / @PreDestroy. */
    @Bean
    public DrainRunner drainRunner(BufferedProducerEventSource source, ProducerContext ctx) {
        return new DrainRunner(source, ctx);
    }

    /**
     * TSA wiring : chain head supplier. The auto-config reads via
     * {@code @Qualifier("carveTraceChainHeadSupplier")} ; this bean satisfies that qualifier.
     */
    @Bean(name = "carveTraceChainHeadSupplier")
    public Supplier<byte[]> carveTraceChainHeadSupplier(ProducerContext ctx) {
        return () -> ctx.currentHead().toByteArray();
    }

    /**
     * TSA wiring : chain seq supplier. The auto-config's default returns -1 (placeholder) ;
     * this bean overrides with the live producer seq so TSA anchors stamp
     * {@code covers_chain_seq_to} correctly.
     */
    @Bean(name = "carveTraceChainSeqSupplier")
    public Supplier<Long> carveTraceChainSeqSupplier(ProducerContext ctx) {
        return ctx::currentSeq;
    }
}
