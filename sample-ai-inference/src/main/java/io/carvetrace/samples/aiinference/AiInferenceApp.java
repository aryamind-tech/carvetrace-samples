/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference;

import io.carvetrace.sdk.pro.spring.outbox.OutboxEntry;
import io.carvetrace.sdk.pro.spring.outbox.OutboxRepository;
import java.util.function.BiConsumer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/**
 * sample-ai-inference — CARVETRACE.V01.SHIP Phase 7.1.
 *
 * <p>End-to-end demo of CarveTrace v0.1.1 patterns for EU AI Act Article 12 compliance :
 *
 * <ul>
 *   <li>POST /infer — AI inference via {@code AiModelService} ; result signed via
 *       {@code @CarveOutboxProducer} → outbox row → scheduler publishes.
 *   <li>POST /oversight — human reviewer's verdict on an inference ; signed via
 *       {@code @CarveOutboxProducer} ; chains via {@code intended_after} to the
 *       inference being reviewed (handled at publisher time).
 * </ul>
 *
 * <p>Demo run :
 *
 * <pre>
 *   mvn spring-boot:run
 *   curl -X POST http://localhost:8080/infer \
 *     -H 'Content-Type: application/json' \
 *     -d '{"caseId":"hr-2026-001","resumeText":"experienced senior engineer ..."}'
 *   curl -X POST http://localhost:8080/oversight \
 *     -H 'Content-Type: application/json' \
 *     -d '{"caseId":"hr-2026-001","reviewer":"alice@hr.local","action":"APPROVE"}'
 *   carvetrace report --carve-data ~/carvetrace-sample/data \
 *     --signing-key ~/carvetrace-sample/keys/operator.pem \
 *     --output may-2026.pdf --format pdf
 * </pre>
 */
@SpringBootApplication
public class AiInferenceApp {

    public static void main(String[] args) {
        SpringApplication.run(AiInferenceApp.class, args);
    }

    /**
     * Default outbox publisher — sample-side stub that just logs. Production deployments
     * override this bean with one that calls EventProducer.send() against the producer's
     * RocksDB chain.
     */
    @Bean
    public BiConsumer<OutboxEntry, OutboxRepository> samplePublisher() {
        return (entry, repo) ->
                System.out.println("[ai-inference outbox] published id=" + entry.getId()
                        + " producer=" + entry.getProducerId()
                        + " type=" + entry.getEventType()
                        + " bytes=" + (entry.getPayload() == null ? 0 : entry.getPayload().length));
    }
}
