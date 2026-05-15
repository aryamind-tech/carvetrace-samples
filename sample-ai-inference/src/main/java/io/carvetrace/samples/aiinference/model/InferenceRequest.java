/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference.model;

/**
 * Request for an AI screening inference. {@code resumeText} is conceptually PII —
 * production deployments would mark it {@code @PII} and run it through the SDK
 * Pseudonymizer before persisting. v0.1.1 sample skips that for clarity ; the
 * pattern is documented in carvetrace/docs/ai-compliance-guide.md.
 */
public record InferenceRequest(String caseId, String resumeText) {}
