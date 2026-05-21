/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import com.carvetrace.sdk.ingestion.InboundBufferFullPolicy;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Operator-facing config for the ingestion service runtime, bound from
 * {@code carvetrace.ingestion.*} in {@code application.yml} (and env-var overridable via the
 * standard Spring relaxed-binding rules : {@code CARVETRACE_INGESTION_PRODUCER_ID}, etc.).
 *
 * <p><strong>No silent defaults that affect correctness.</strong> The buffer's
 * {@link InboundBufferFullPolicy} is explicit in config — operator chooses BLOCK or REJECT.
 *
 * <p>Validation runs at Spring context startup ; misconfiguration fails the boot fast.
 */
@ConfigurationProperties(prefix = "carvetrace.ingestion")
public record IngestionProperties(
        @NotBlank String producerId,
        @Min(0) int shardId,
        @NotNull Path dataDir,
        @NotNull Path keyPath,
        @NotNull Buffer buffer,
        @NotNull Dedup dedup) {

    /** Buffer-specific config nested under {@code carvetrace.ingestion.buffer.*}. */
    public record Buffer(
            @NotNull Path dir,
            @Min(1) long capacity,
            @NotNull InboundBufferFullPolicy fullPolicy) {}

    /**
     * Dedup-index garbage collection config (TD-016 closure) under
     * {@code carvetrace.ingestion.dedup.*}. The retention window only needs to cover the
     * realistic upstream replay horizon (hours-to-days). Conservative defaults err toward
     * keeping entries — a too-large index is a disk cost ; too-aggressive GC reopens the
     * duplicate window for tokens still in the upstream replay horizon.
     */
    public record Dedup(
            /** {@code true} enables the periodic GC task. Default {@code true} for service
             *  deployments ; set {@code false} only for short-lived runs (CLI, tests). */
            boolean gcEnabled,
            /** How long an idem-index entry is kept after its HLC. Default 7 days. */
            @NotNull Duration retention,
            /** How often the GC task runs. Default 1 hour. Independent of retention. */
            @NotNull Duration gcInterval) {}
}
