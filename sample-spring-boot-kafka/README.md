# sample-spring-boot-kafka

Demonstrates **live embedded mode** of CarveTrace : a Spring Boot application annotates
its own producer + consumer methods with `@CarveProducer` / `@CarveConsumer`, and the
CarveTrace SDK signs and chains every event in-process. Kafka is the downstream
delivery channel for the signed events.

## What this sample shows

- `@CarveProducer`-annotated method on a `PaymentService` produces signed payment events
- `@CarveConsumer`-annotated method on a `PaymentAuditor` consumes them in-order
- Events are forwarded to a Kafka topic via `carvetrace-sdk-adapter-kafka`
- Cryptographic chain is verifiable with `carvetrace-verify` after the run

## Build + run

```bash
mvn -q spring-boot:run
```

Expects a local Kafka broker on `localhost:9092`. Use `docker-compose up` from the
project root for a one-command setup.

## Architecture

```
@CarveProducer recordPayment()
    ↓ (SDK signs, chains, generates intended_after)
CarveTrace EventSink (Kafka adapter)
    ↓
Kafka topic "payments"
    ↓
@CarveConsumer auditPayment()
    ↓ (chain verify on consume)
audit log
```

## License

Apache 2.0. This sample is REPACKAGING.FULL Step 16 scaffolded structure.
