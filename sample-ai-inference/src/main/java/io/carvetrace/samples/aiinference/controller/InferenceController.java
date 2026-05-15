/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference.controller;

import io.carvetrace.samples.aiinference.model.InferenceRequest;
import io.carvetrace.samples.aiinference.model.InferenceResponse;
import io.carvetrace.samples.aiinference.model.OversightRequest;
import io.carvetrace.samples.aiinference.service.InferenceService;
import io.carvetrace.samples.aiinference.service.OversightService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InferenceController {

    @Autowired InferenceService inference;
    @Autowired OversightService oversight;

    @PostMapping("/infer")
    public InferenceResponse infer(@RequestBody InferenceRequest req) {
        InferenceResponse[] out = new InferenceResponse[1];
        inference.inferAndSign(req, out);
        return out[0];
    }

    @PostMapping("/oversight")
    public String oversight(@RequestBody OversightRequest req) {
        oversight.recordOversight(req);
        return "{\"status\":\"OK\",\"caseId\":\"" + req.caseId() + "\"}";
    }
}
