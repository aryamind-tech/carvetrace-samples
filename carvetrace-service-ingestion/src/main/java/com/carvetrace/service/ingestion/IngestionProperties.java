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
        @NotNull Buffer buffer) {

    /** Buffer-specific config nested under {@code carvetrace.ingestion.buffer.*}. */
    public record Buffer(
            @NotNull Path dir,
            @Min(1) long capacity,
            @NotNull InboundBufferFullPolicy fullPolicy) {}
}
