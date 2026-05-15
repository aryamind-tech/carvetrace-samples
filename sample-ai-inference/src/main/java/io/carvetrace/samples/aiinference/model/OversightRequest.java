/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference.model;

/**
 * A human reviewer's verdict on an AI inference. {@code action} is one of APPROVE /
 * OVERRIDE / ESCALATE per AI Act Art. 12.2(d).
 */
public record OversightRequest(String caseId, String reviewer, String action) {}
