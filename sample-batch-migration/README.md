# sample-batch-migration

Demonstrates **batch migration mode** of CarveTrace : a one-shot enumeration of legacy data
(CSV in this sample, but the same `CarveMigrator` API works against JDBC, S3 listings, etc.)
that produces a chained, signed `.ctp` archive ready for evidence-grade audit.

## What this sample shows

- `CarveMigrator` reads `legacy-payments.csv` once
- Each row becomes a signed `CarveEvent` with deterministic HLC backfilled from the row timestamp
- Output is a single `migrated-payments.ctp` file with the full chain head + signatures
- `carvetrace-verify` validates the .ctp end-to-end

## Use case

Onboarding existing systems to evidence-grade logging without ongoing operational changes :
historical data is migrated to an immutable chain, then the live system is switched to
live-mode or bridge-mode for new events.

## Build + run

```bash
mvn -q exec:java -Dexec.mainClass=io.carvetrace.samples.batchmigration.MigrationApp \
    -Dexec.args="--input legacy-payments.csv --output migrated-payments.ctp"

# Then verify
java -jar carvetrace-verify-cli.jar verify migrated-payments.ctp
```

## License

Apache 2.0. REPACKAGING.FULL Step 16 scaffolded structure.
