/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference.model;

/**
 * Outcome of an AI screening inference. {@code decision} is one of APPROVE / REJECT / REVIEW ;
 * {@code confidence} is a 0..1 model-self-reported score.
 */
public record InferenceResponse(
        String caseId, String decision, double confidence, String modelId) {}
