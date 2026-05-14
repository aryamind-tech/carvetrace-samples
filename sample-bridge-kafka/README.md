# sample-bridge-kafka

Demonstrates **bridge mode** of CarveTrace : a long-running consumer reads events from
an existing (untrusted) Kafka topic and re-publishes them to a chained, signed CarveTrace
chain. The original producer does NOT need to be modified — CarveTrace's bridge wraps
existing event flows.

## What this sample shows

- `CarveBridge` orchestrator reads from `incoming-payments` topic
- Each consumed `RawRecord` is signed + chained via the SDK
- Signed events are forwarded to `carvetrace-protected-payments` topic
- Source-side checkpoints are persisted via `EventSink` so the bridge resumes after restart

## Use case

Existing Kafka pipelines that need cryptographic provenance retrofit without touching producer code.
Common in banking, healthcare, AI inference pipelines where the model output topic is owned by
ML team and the audit team needs evidence-grade logging without code changes.

## Build + run

```bash
mvn -q exec:java -Dexec.mainClass=io.carvetrace.samples.bridgekafka.BridgeApp
```

## License

Apache 2.0. REPACKAGING.FULL Step 16 scaffolded structure.
