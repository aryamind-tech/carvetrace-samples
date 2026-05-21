/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference.service;

import io.carvetrace.samples.aiinference.model.OversightRequest;
import com.carvetrace.sdk.pro.spring.outbox.CarveOutboxProducer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records human reviewer verdicts on AI inferences. Article 12.2(d) — "human oversight
 * measures". Each oversight event carries the {@code caseId} of the inference being
 * reviewed ; in production you'd additionally chain via {@code intended_after} so the
 * Merkle proof binds the oversight to the inference cryptographically.
 */
@Service
public class OversightService {

    @CarveOutboxProducer(producerId = "ai-inference", eventType = "human.oversight")
    @Transactional
    public byte[] recordOversight(OversightRequest req) {
        String body = "{"
                + "\"caseId\":\"" + req.caseId() + "\","
                + "\"reviewerId\":\"" + req.reviewer() + "\","
                + "\"action\":\"" + req.action() + "\","
                + "\"reviewedAtHlc\":" + System.currentTimeMillis()
                + "}";
        return body.getBytes();
    }
}
