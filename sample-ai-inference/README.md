# sample-ai-inference

End-to-end demo of CarveTrace v0.1.1 patterns for **EU AI Act Article 12** compliance.

A minimal Spring Boot REST app that :

- Runs an "AI inference" (keyword-based scoring stub) on POST `/infer`
- Records human oversight verdicts on POST `/oversight`
- Signs every decision via `@CarveOutboxProducer` (atomic with the DB transaction)
- Persists outbox rows to H2 ; the v0.1.1 `OutboxScheduler` async-publishes them
- Lets you generate signed PDF/HTML/MD/JSON audit reports + spotlight proofs via the
  `carvetrace` CLI

See [`carvetrace/docs/ai-compliance-guide.md`](../../carvetrace/docs/ai-compliance-guide.md)
for the full Article 12 mapping.

## Run

```bash
# Build + start the app (prints "[ai-inference outbox] published id=..." per signed event).
mvn clean spring-boot:run
```

In another terminal :

```bash
# Article 12.2(a) — inference process + outcome
curl -X POST http://localhost:8080/infer \
    -H 'Content-Type: application/json' \
    -d '{"caseId":"hr-2026-001","resumeText":"experienced senior architect with 10 years"}'
# → {"caseId":"hr-2026-001","decision":"APPROVE","confidence":0.8,"modelId":"demo-keyword-screener-v1.0"}

curl -X POST http://localhost:8080/infer \
    -H 'Content-Type: application/json' \
    -d '{"caseId":"hr-2026-002","resumeText":"intern, 1 year"}'
# → {"caseId":"hr-2026-002","decision":"REJECT","confidence":0.0,"modelId":"demo-keyword-screener-v1.0"}

# Article 12.2(d) — human oversight
curl -X POST http://localhost:8080/oversight \
    -H 'Content-Type: application/json' \
    -d '{"caseId":"hr-2026-001","reviewer":"alice@hr.local","action":"APPROVE"}'
# → {"status":"OK","caseId":"hr-2026-001"}

curl -X POST http://localhost:8080/oversight \
    -H 'Content-Type: application/json' \
    -d '{"caseId":"hr-2026-002","reviewer":"bob@hr.local","action":"OVERRIDE"}'
# → {"status":"OK","caseId":"hr-2026-002"}
```

## Generate compliance evidence

After running a few inferences :

```bash
# Signed PDF audit report covering the period.
carvetrace report \
    --carve-data ${HOME}/carvetrace-sample/ai-data \
    --signing-key ${HOME}/carvetrace-sample/keys/operator.pem \
    --output may-2026-ai-audit.pdf \
    --format pdf

# Single-decision dispute proof.
carvetrace prove-event \
    --carve-data ${HOME}/carvetrace-sample/ai-data \
    --tx-id hr-2026-001 \
    --tx-id-field caseId \
    --output dispute-hr-2026-001.pdf \
    --format pdf

# Verify either offline (no network needed).
carvetrace verify may-2026-ai-audit.pdf --public-key /path/to/operator-pub.pem
carvetrace verify dispute-hr-2026-001.pdf
```

## Article 12 mapping

| Sub-article | Demonstrated by |
|---|---|
| 12.1 — Logs exist | RocksDB envelopes/ at `${HOME}/carvetrace-sample/ai-data/envelopes/` |
| 12.2(a) — Process + outcome | `InferenceService.inferAndSign` with model_id + decision + confidence |
| 12.2(c) — Input data reference | `caseId` field in payload (would be a hash / URI in production) |
| 12.2(d) — Human oversight | `OversightService.recordOversight` chained per case_id |
| 12.3 — Accessible to authorities | `carvetrace report` PDF / HTML / MD / JSON |
| 12.4 — Retention >= 6 months | RocksDB durability + (optional) TSA anchors via the v0.1.1 scheduler |

## v0.1.2 sample-side notes

- ~~The `OutboxScheduler`'s default publisher is a no-op stub.~~ **RESOLVED in v0.1.2.**
  When `carvetrace.store.embedded-data-dir` is set (default in `application.yml`), the
  publisher is a real `RocksDbProducerContext.writeEvent(...)`-backed bean that signs
  + chains every outbox row into the producer's RocksDB. Falls back to the logging
  stub when the data-dir property is absent (e.g. unit tests).
- The payload is JSON. Production would use the `AiInferenceEvent` proto from
  `carvetrace-protocol/src/main/proto/ai_event.proto` for full schema-pinned compliance.
- PII is NOT pseudonymized in this demo for clarity. Production marks PII fields with
  `@PII` + runs through `Pseudonymizer` before bytes hit the chain. See
  `ai-compliance-guide.md` "PII pseudonymization" section.
- `intended_after` is NOT populated to chain oversight events to inferences — production
  would use the `EventProducer` fluent builder's `.intendedAfter(EventHash...)` for
  cryptographic causal binding.

## License

Apache 2.0 (sample). The CarveTrace SDK starter it depends on is proprietary.
