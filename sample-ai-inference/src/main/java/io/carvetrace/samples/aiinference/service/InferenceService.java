/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference.service;

import com.carvetrace.protocol.ai.proto.AiInferenceEvent;
import com.carvetrace.sdk.pro.producer.EventProducer;
import com.carvetrace.sdk.pro.spring.outbox.CarveOutboxProducer;
import com.google.protobuf.ByteString;
import io.carvetrace.samples.aiinference.model.InferenceRequest;
import io.carvetrace.samples.aiinference.model.InferenceResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The application's inference entry point. Calls the AiModelService for the actual decision,
 * builds an {@link AiInferenceEvent} proto matching {@code ai_event.proto}, then returns its
 * serialised bytes via {@code @CarveOutboxProducer}. The aspect persists an OutboxEntry in the
 * same DB transaction ; the v0.1.1 OutboxScheduler publishes it asynchronously to the producer's
 * chain.
 *
 * <p>PII posture : the sample wires {@code EventProducer.acknowledgePiiSelfManaged()} in
 * {@code AiInferenceApp} — the caller controls {@code caseId} and is expected to supply an
 * opaque pseudonym upstream. The resume text is HASHED into {@code input_data_reference}
 * before serialization ; the raw text never reaches the proto. If you want the SDK to
 * pseudonymize {@code subject_pseudonym} for you, swap the posture for {@code
 * .pseudonymizer(...)} on the bean wiring.
 */
@Service
public class InferenceService {

    @Autowired AiModelService model;
    @Autowired EventProducer producer;

    @CarveOutboxProducer(producerId = "ai-inference", eventType = "ai.inference")
    @Transactional
    public byte[] inferAndSign(InferenceRequest req, InferenceResponse[] outResponse) {
        InferenceResponse resp = model.infer(req);
        outResponse[0] = resp;
        // Hash the resume text once before constructing the proto. The hash is what lands
        // in the chain ; the raw text never enters the audit trail. AI Act Article 12.2(c).
        String inputHashHex = sha256Hex(req.resumeText());
        AiInferenceEvent event =
                AiInferenceEvent.newBuilder()
                        .setModelId(resp.modelId())
                        .setModelVersionHash(ByteString.copyFrom(new byte[32]))
                        .setInputDataReference(
                                "input_hash=" + inputHashHex + ";case=" + req.caseId())
                        .setDecision(resp.decision())
                        .setConfidence(resp.confidence())
                        .setInferenceHlc(System.currentTimeMillis())
                        // caseId is the caller-controlled identifier ; treated as already
                        // pseudonymized per this sample's self-managed posture.
                        .setSubjectPseudonym(req.caseId())
                        .build();
        // B-fail-loud guardrail fires HERE if no PII posture is set on the producer bean —
        // refuses to let clear-text PII land in the outbox row.
        return producer.prepareProtoBytes(event);
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(input == null ? new byte[0] : input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
