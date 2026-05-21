/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference.service;

import io.carvetrace.samples.aiinference.model.InferenceRequest;
import io.carvetrace.samples.aiinference.model.InferenceResponse;
import com.carvetrace.sdk.pro.spring.outbox.CarveOutboxProducer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The application's inference entry point. Calls the AiModelService for the actual
 * decision, then signs the outcome via {@code @CarveOutboxProducer}. The aspect
 * persists an OutboxEntry in the same DB transaction ; the v0.1.1 OutboxScheduler
 * publishes it asynchronously to the producer's chain.
 *
 * <p>v0.1.1 minimal sample : payload is JSON. A production deployment would use the
 * AiInferenceEvent proto from carvetrace-protocol/src/main/proto/ai_event.proto +
 * the carvetrace-sdk-java-pro {@code AiInferenceEvent} schema for full Article 12
 * compliance.
 */
@Service
public class InferenceService {

    @Autowired AiModelService model;

    @CarveOutboxProducer(producerId = "ai-inference", eventType = "ai.inference")
    @Transactional
    public byte[] inferAndSign(InferenceRequest req, InferenceResponse[] outResponse) {
        InferenceResponse resp = model.infer(req);
        outResponse[0] = resp;
        // Article 12.2(a) : process + outcome
        // Article 12.2(c) : input data reference (caseId in this demo)
        // Production : use AiInferenceEvent.toByteArray() ; v0.1.1 sample uses JSON.
        String body = "{"
                + "\"caseId\":\"" + req.caseId() + "\","
                + "\"modelId\":\"" + resp.modelId() + "\","
                + "\"decision\":\"" + resp.decision() + "\","
                + "\"confidence\":" + resp.confidence() + ","
                + "\"inferenceHlc\":" + System.currentTimeMillis()
                + "}";
        return body.getBytes();
    }
}
