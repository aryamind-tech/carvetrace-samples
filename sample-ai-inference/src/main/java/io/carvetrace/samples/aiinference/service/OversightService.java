/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference.service;

import com.carvetrace.protocol.ai.proto.HumanOversightEvent;
import com.carvetrace.protocol.ai.proto.OversightAction;
import com.carvetrace.sdk.pro.producer.EventProducer;
import com.carvetrace.sdk.pro.spring.outbox.CarveOutboxProducer;
import com.google.protobuf.ByteString;
import io.carvetrace.samples.aiinference.model.OversightRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records human reviewer verdicts on AI inferences. AI Act Article 12.2(d) — "human oversight
 * measures". Builds a {@link HumanOversightEvent} proto and emits its serialised bytes through
 * {@code @CarveOutboxProducer}. Production pipelines additionally chain via {@code
 * intended_after} so the Merkle proof binds the oversight to the inference cryptographically.
 *
 * <p>PII posture : same as {@link InferenceService} — relies on the bean wiring's chosen
 * {@code PiiPosture}. {@code reviewer_id} is a registered PII field ; the guardrail refuses
 * to write unless the producer has been configured.
 */
@Service
public class OversightService {

    @Autowired EventProducer producer;

    @CarveOutboxProducer(producerId = "ai-inference", eventType = "ai.oversight")
    @Transactional
    public byte[] recordOversight(OversightRequest req) {
        HumanOversightEvent event =
                HumanOversightEvent.newBuilder()
                        .setInferenceEventHash(ByteString.copyFrom(new byte[32]))
                        .setReviewerId(req.reviewer())
                        .setAction(parseAction(req.action()))
                        // Carry the case id in rationale for downstream correlation. Free-form
                        // field — operators MUST redact upstream if it ever contains PII.
                        .setRationale("case=" + req.caseId())
                        .setReviewedHlc(System.currentTimeMillis())
                        .setReviewerKeyFingerprint(ByteString.copyFrom(new byte[32]))
                        .setReviewerSignature(ByteString.copyFrom(new byte[64]))
                        .build();
        return producer.prepareProtoBytes(event);
    }

    private static OversightAction parseAction(String action) {
        if (action == null) {
            return OversightAction.OVERSIGHT_ACTION_UNSPECIFIED;
        }
        return switch (action.toUpperCase()) {
            case "APPROVE" -> OversightAction.APPROVE;
            case "OVERRIDE" -> OversightAction.OVERRIDE;
            case "ESCALATE" -> OversightAction.ESCALATE;
            case "DEFER" -> OversightAction.DEFER;
            default -> OversightAction.OVERSIGHT_ACTION_UNSPECIFIED;
        };
    }
}
