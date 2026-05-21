/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference;

import static org.assertj.core.api.Assertions.assertThat;

import io.carvetrace.samples.aiinference.model.InferenceRequest;
import io.carvetrace.samples.aiinference.model.InferenceResponse;
import io.carvetrace.samples.aiinference.model.OversightRequest;
import io.carvetrace.samples.aiinference.service.InferenceService;
import io.carvetrace.samples.aiinference.service.OversightService;
import com.carvetrace.sdk.pro.spring.outbox.OutboxEntry;
import com.carvetrace.sdk.pro.spring.outbox.OutboxRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * Spring Boot E2E :
 *   1. Call /infer (via direct service injection) → outbox row created.
 *   2. Call /oversight → second outbox row created.
 *   3. Verify scheduler picked them up + transitioned to PUBLISHED.
 *
 * Excludes the existing CarveAutoConfiguration to avoid the embedded RocksDB store
 * dependency (the demo's outbox publisher is a no-op stub anyway).
 */
@SpringBootTest(classes = AiInferenceApp.class,
        properties = {
                "spring.autoconfigure.exclude="
                        + "com.carvetrace.sdk.pro.spring.CarveAutoConfiguration"
        })
@TestPropertySource(properties = {
        "carvetrace.outbox.enabled=true",
        "carvetrace.outbox.poll-interval-ms=100",
        // Outbox integrity is orthogonal to what this test covers — E2EInferenceTest pins the
        // inference / oversight flow through the outbox, not the integrity audit layer.
        // OutboxIntegrityAutoConfiguration requires CARVETRACE_OUTBOX_HMAC by default and
        // has its own dedicated suite in carvetrace-sdk-spring-boot-starter
        // (OutboxIntegrityCalculatorTest, OutboxIntegrityIntegrationTest,
        // OutboxIntegrityControllerTest, OutboxIntegrityQueryServiceTest — 14 tests total)
        // exercising the real HMAC + integrity controller paths. Disabling here keeps the
        // E2E scope clean ; integrity coverage lives in the starter where it belongs.
        "carvetrace.outbox.integrity.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:aiet;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class E2EInferenceTest {

    @Autowired InferenceService inference;
    @Autowired OversightService oversight;
    @Autowired OutboxRepository repo;

    @Test
    void inference_then_oversight_lands_two_rows() throws Exception {
        InferenceResponse[] out = new InferenceResponse[1];
        inference.inferAndSign(new InferenceRequest("hr-2026-001",
                "experienced senior architect"), out);
        assertThat(out[0].decision()).isEqualTo("APPROVE");

        oversight.recordOversight(new OversightRequest(
                "hr-2026-001", "alice@hr.local", "APPROVE"));

        // Wait for the scheduler to publish both rows.
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            long pub = repo.findAll().stream()
                    .filter(e -> e.getStatus() == OutboxEntry.Status.PUBLISHED).count();
            if (pub >= 2) break;
            Thread.sleep(50);
        }
        long pub = repo.findAll().stream()
                .filter(e -> e.getStatus() == OutboxEntry.Status.PUBLISHED).count();
        assertThat(pub).isGreaterThanOrEqualTo(2);
        assertThat(repo.findAll())
                .extracting(OutboxEntry::getEventType)
                .contains("ai.inference", "human.oversight");
    }
}
