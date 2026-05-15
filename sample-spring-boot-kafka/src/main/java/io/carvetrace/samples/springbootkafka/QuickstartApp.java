/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.springbootkafka;

import io.carvetrace.sdk.annotations.CarveProducer;
import io.carvetrace.sdk.pro.spring.outbox.CarveOutboxProducer;
import io.carvetrace.sdk.pro.spring.outbox.OutboxEntry;
import io.carvetrace.sdk.pro.spring.outbox.OutboxRepository;
import java.util.function.BiConsumer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * v0.1.1 quickstart sample. Demonstrates BOTH chain-write patterns side by side :
 *
 * <ol>
 *   <li>{@link PaymentService#recordPayment(byte[])} — direct {@code @CarveProducer}.
 *       Method runs, SDK signs + chains immediately. Single concern, no DB transaction
 *       required. Suitable when no other DB writes need to be atomic with the chain write.
 *   <li>{@link OutboxPaymentService#recordPaymentWithOutbox(String, long)} — outbox-pattern
 *       {@code @CarveOutboxProducer}. The aspect persists an outbox row in the SAME DB
 *       transaction as any other business writes ; the {@code OutboxScheduler} async-publishes
 *       it. Suitable when the chain write MUST be atomic with downstream DB updates.
 * </ol>
 *
 * <p>Run with {@code carvetrace.outbox.enabled=true} in application.yml to activate the
 * outbox pipeline.
 */
@SpringBootApplication
public class QuickstartApp {
    public static void main(String[] args) {
        SpringApplication.run(QuickstartApp.class, args);
    }

    /** v0.1 pattern : direct @CarveProducer. */
    @Component
    public static class PaymentService {
        @CarveProducer
        public void recordPayment(byte[] payload) {
            System.out.println("[direct] Recorded payment, " + payload.length + " bytes");
            // SDK auto-signs + chains via the Spring starter's BeanPostProcessor
        }
    }

    /** v0.1.1 pattern : outbox-backed @CarveOutboxProducer. */
    @Component
    public static class OutboxPaymentService {
        @CarveOutboxProducer(producerId = "payments", eventType = "payment.processed")
        @Transactional
        public byte[] recordPaymentWithOutbox(String txId, long amountCents) {
            // Any other JPA writes happening inside this @Transactional scope are atomic
            // with the outbox row — DB rollback rolls back the chain write too.
            String body = "{\"tx_id\":\"" + txId + "\",\"amount_cents\":" + amountCents + "}";
            System.out.println("[outbox] Queued payment, " + body.length() + " bytes");
            return body.getBytes();
        }
    }

    /**
     * Default outbox publisher : v0.1.1 sample-side stub that just logs. Production
     * applications override this bean to call {@code EventProducer.send()} on the
     * application's own producer, persisting the chain write into RocksDB.
     */
    @Bean
    public BiConsumer<OutboxEntry, OutboxRepository> samplePayloadPublisher() {
        return (entry, repo) ->
                System.out.println("[outbox-publisher] published outbox entry " + entry.getId()
                        + " producer=" + entry.getProducerId()
                        + " bytes=" + entry.getPayload().length);
    }
}
