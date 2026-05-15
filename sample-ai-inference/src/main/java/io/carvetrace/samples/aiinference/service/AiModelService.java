/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference.service;

import io.carvetrace.samples.aiinference.model.InferenceRequest;
import io.carvetrace.samples.aiinference.model.InferenceResponse;
import org.springframework.stereotype.Service;

/**
 * v0.1.1 sample-grade AI "model". Keyword-based scoring of resume text — produces a
 * deterministic, explainable decision for the demo. Production AI services would call
 * a real ML pipeline + return a probabilistic decision ; the @CarveOutboxProducer wiring
 * is identical regardless of model sophistication.
 */
@Service
public class AiModelService {

    public static final String MODEL_ID = "demo-keyword-screener-v1.0";

    public InferenceResponse infer(InferenceRequest req) {
        String text = req.resumeText() == null ? "" : req.resumeText().toLowerCase();
        int score = 0;
        if (text.contains("senior")) score += 30;
        if (text.contains("lead")) score += 20;
        if (text.contains("architect")) score += 25;
        if (text.contains("years")) score += 10;
        if (text.contains("experienced")) score += 15;
        String decision;
        if (score >= 60) decision = "APPROVE";
        else if (score >= 30) decision = "REVIEW";
        else decision = "REJECT";
        double confidence = Math.min(1.0, score / 100.0);
        return new InferenceResponse(req.caseId(), decision, confidence, MODEL_ID);
    }
}
