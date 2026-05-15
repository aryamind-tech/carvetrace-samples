/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference;

import static org.junit.jupiter.api.Assertions.*;

import io.carvetrace.samples.aiinference.model.InferenceRequest;
import io.carvetrace.samples.aiinference.service.AiModelService;
import org.junit.jupiter.api.Test;

/**
 * Smoke tests for the sample AI inference app — verify class wiring + the keyword-based
 * model produces expected decisions. Full Spring Boot context bootstrapping is exercised
 * by E2EInferenceTest.
 */
class AiInferenceAppTest {

    @Test
    void main_class_exists() throws NoSuchMethodException {
        AiInferenceApp.class.getDeclaredMethod("main", String[].class);
    }

    @Test
    void model_returns_APPROVE_for_senior_resume() {
        AiModelService model = new AiModelService();
        var resp = model.infer(new InferenceRequest("c1",
                "experienced senior architect with 10 years"));
        assertEquals("APPROVE", resp.decision());
        assertTrue(resp.confidence() >= 0.6);
        assertEquals(AiModelService.MODEL_ID, resp.modelId());
    }

    @Test
    void model_returns_REJECT_for_empty_resume() {
        AiModelService model = new AiModelService();
        var resp = model.infer(new InferenceRequest("c2", ""));
        assertEquals("REJECT", resp.decision());
    }

    @Test
    void model_returns_REVIEW_for_borderline_resume() {
        AiModelService model = new AiModelService();
        var resp = model.infer(new InferenceRequest("c3",
                "lead role 5 years experience"));
        assertEquals("REVIEW", resp.decision());
    }
}
