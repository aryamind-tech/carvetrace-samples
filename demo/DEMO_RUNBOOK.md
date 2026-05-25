# AI Act HR-screening demo — operator runbook

Operator-facing runbook for the AI Act demo that combines a real local AI
decision (HuggingFace `facebook/bart-large-mnli` zero-shot CV classification)
with a human-in-the-loop verdict, cryptographically linked in the CarveTrace
chain (Article 14 — human oversight of high-risk AI). Produces an evidence
bundle that an external party verifies with the verifier shipped inside the
bundle itself, and demonstrates tamper-detection by flipping one byte.

Audience : the operator (you) driving the demo in front of a prospect (DPO,
compliance officer, AI risk lead, regulated-buyer ML lead). Not for prospect
consumption — see the bundle's own `COMPLIANCE_NOTE.md` for that.

Status : last validated end-to-end 2026-05-22. The spike environment lives
under `/tmp/` for now ; for a stable demo machine, move it to a survivable
location before relying on it.

---

## What this demo proves

1. **Real AI decision, locally executed.** No third-party API call ; the CV
   text never leaves the host. The model is `facebook/bart-large-mnli`
   running on CPU via `transformers`. Data-sovereignty pitch holds in front of
   a DPO.
2. **Human oversight is captured.** A recruiter sees the AI's verdict in an
   inline web form and records approve / override / escalate.
3. **The link between (1) and (2) is cryptographic, not bookkeeping.** The
   inference's 32-byte chain hash is written into the oversight event's
   `inference_event_hash` field. The chain commits to both as a pair.
4. **Tampering is caught.** Export the bundle, flip one byte, re-verify —
   the verifier names the file whose hash changed and returns `FAILED`.

The prospect's takeaway should be **the cryptographic link**, not the HR UI
chrome. The Article 14 story is the spine ; the rest is recognisable shape.

---

## Architecture at a glance

```
                     ┌────────────────────────────────────────────┐
   webhook caller    │                                            │
        │            │            (n8n  /  workflow id            │
        ▼            │           pfnRN8uWDCz5bg3D, active)        │
   POST /webhook/ ───▶ Webhook → HTTP /classify → Wait (form) → HTTP /record-oversight
   ai-act-demo       │                                            │
                     └─────┬──────────────┬─────────────────┬─────┘
                           │              │                 │
                           ▼              ▼                 ▼
                     ┌───────────────────────────────────────────┐
                     │      Python sidecar (FastAPI :8000)       │
                     │   /classify          /record-oversight    │
                     │      │                      │             │
                     │      ▼                      ▼             │
                     │  bart-large-mnli      OversightAction      │
                     │  (HF, local CPU)      (APPROVE/OVERRIDE/   │
                     │      │                  ESCALATE)          │
                     │      ▼                      ▼             │
                     │  carvetrace-sdk-python : record_inference  │
                     │  (sync=True → hash)  / record_oversight    │
                     │      │                      │             │
                     └──────┼──────────────────────┼─────────────┘
                            ▼                      ▼
                     ┌───────────────────────────────────────────┐
                     │  CarveTrace ingestion service (Spring     │
                     │  Boot :8080 ingest, :8081 actuator)        │
                     │    /ingest-sync  (writes immediately)      │
                     │    /ingest       (buffered → drained)      │
                     │  RocksDB chain in /tmp/ct-demo/chain       │
                     └───────────────────────────────────────────┘
                                       │
                                       ▼
                     ┌───────────────────────────────────────────┐
                     │     carvetrace coverage-report            │
                     │       --format=bundle  → ZIP              │
                     │  + bundled WASM verifier (verify-cli.mjs, │
                     │    verify.html) inside the same ZIP        │
                     └───────────────────────────────────────────┘
```

Four processes, two ports the prospect sees (`5678` for the n8n UI,
`8000` for the sidecar healthcheck if needed), one writable directory tree
(`/tmp/ct-demo/`).

---

## Paths and URLs

| Component | Path / URL |
|---|---|
| n8n editor | http://localhost:5678 — login `spike@example.com` / `SpikeTest1!` |
| n8n webhook endpoint | http://localhost:5678/webhook/ai-act-demo |
| n8n workflow id | `pfnRN8uWDCz5bg3D` (URL : http://localhost:5678/workflow/pfnRN8uWDCz5bg3D) |
| Python sidecar | http://localhost:8000 (`/healthz`, `/classify`, `/record-oversight`) |
| CarveTrace ingestion (ingest port) | http://localhost:8080 (`/ingest`, `/ingest-sync`) |
| CarveTrace actuator | http://localhost:8081/actuator/health, `/actuator/prometheus` |
| n8n stack | `/tmp/n8n-spike/self-hosted-ai-starter-kit/` |
| Sidecar + orchestrator | `/tmp/n8n-spike/sidecar-spike/` |
| Sidecar venv | `/tmp/n8n-spike/sidecar-spike/.venv/` |
| CarveTrace chain state (RocksDB) | `/tmp/ct-demo/chain/` |
| CarveTrace signing key (combined PEM) | `/tmp/ct-demo/keys/producer-key-combined.pem` (must be `chmod 600`) |
| Demo bundles output | `/tmp/ct-demo/bundles/` |
| HF model cache | `/tmp/n8n-spike/hf-cache/` (~1.6 GB) |
| CarveTrace CLI | `/home/othman/projects/carvetrace-cli/target/carvetrace` |
| CarveTrace ingestion service source | `/home/othman/projects/carvetrace-samples/carvetrace-service-ingestion/` |

Note on `/tmp` durability : on WSL2, `/tmp` survives reboots and Docker Desktop
restarts. On native Linux distros, `/tmp` may be tmpfs (wiped on boot) or
auto-cleaned. Before relying on this setup, move `/tmp/ct-demo` and
`/tmp/n8n-spike` to a survivable location (e.g. `~/carvetrace-demo/`) and
update the paths in the launch commands below.

---

## (0) Sanity check — is everything up right now?

```bash
curl -s http://localhost:8081/actuator/health                    # CarveTrace : {"status":"UP"}
curl -s http://localhost:8000/healthz                            # sidecar    : {"status":"ok","model_loaded":true}
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:5678   # n8n        : 200
docker ps --format "{{.Names}}\t{{.Status}}"                     # n8n + postgres + qdrant Up
```

If all four are OK → skip to (2). If anything's missing → (1).

---

## (1) Start the four pieces from cold

### 1a. n8n stack (postgres + n8n + qdrant)

```bash
cd /tmp/n8n-spike/self-hosted-ai-starter-kit
docker compose up -d postgres n8n-import qdrant n8n
sleep 15
docker compose ps
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:5678
```

The workflow data lives in a docker volume so the imported workflow survives
restarts. If the workflow is gone (e.g. `docker compose down -v` was run),
re-import :

```bash
BID="cli-spike-stable-id-v1"
curl -s -c /tmp/n8n-cookies.txt -X POST http://localhost:5678/rest/login \
  -H "Content-Type: application/json" -H "browser-id: $BID" \
  -d '{"emailOrLdapLoginId":"spike@example.com","password":"SpikeTest1!"}'
curl -s -b /tmp/n8n-cookies.txt -H "browser-id: $BID" -H "Content-Type: application/json" \
  -X POST http://localhost:5678/rest/workflows \
  -d @/tmp/n8n-spike/sidecar-spike/workflow.json
# list the workflows, find the new id, then activate :
curl -s -b /tmp/n8n-cookies.txt -H "browser-id: $BID" http://localhost:5678/rest/workflows
# substitute the id of "AI Act demo — classify → human oversight" :
WFID=w5Mdu6Fwcd2OCTq4
VID=$(curl -s -b /tmp/n8n-cookies.txt -H "browser-id: $BID" \
       http://localhost:5678/rest/workflows/$WFID \
       | python3 -c "import json,sys; print(json.load(sys.stdin)['data']['versionId'])")
curl -s -b /tmp/n8n-cookies.txt -H "browser-id: $BID" -H "Content-Type: application/json" \
  -X POST http://localhost:5678/rest/workflows/$WFID/activate \
  -d "{\"versionId\":\"$VID\"}"
```

### 1b. Bootstrap evidence — dashboard coverage one-shots

Run **before** the ingestion service (1c below) because the service holds
the RocksDB primary writer lock at `/tmp/ct-demo/chain` and CLI emission
needs the same primary lock — only one writer at a time. These 5 one-shot
CLI calls populate the AI Decisions hub cards so the dashboard shows the
real product surface during the demo instead of a wall of `GAP` badges.
The events are normal signed CarveEvents on the demo chain — same
preimage, same signing path as everything else ; cross-impl byte-identity
preserved by construction.

```bash
export CT=/home/othman/projects/carvetrace-cli/target/carvetrace
export CHAIN=/tmp/ct-demo/chain
export KEY=/tmp/ct-demo/keys/producer-key-combined.pem

# 1. Model registration (card : "Model registration" → COVERED)
$CT model-register \
  --carve-data $CHAIN --signing-key $KEY \
  --model-id bart-large-mnli-hr \
  --version 1.0.0 \
  --version-hash $(printf '%032d' 1 | sha256sum | cut -d' ' -f1) \
  --framework pytorch \
  --domain employment \
  --status ACTIVE \
  --operator-org-id aryamind-demo

# 2. Dataset reference (card : "Dataset reference" → COVERED)
$CT dataset-reference \
  --carve-data $CHAIN --signing-key $KEY \
  --dataset-id opensparks-hr-resumes-2026Q2 \
  --hash $(printf '%032d' 2 | sha256sum | cut -d' ' -f1) \
  --role TRAINING \
  --description "Opensparks open HR resume corpus, 2026 Q2 snapshot"

# 3. Bias monitoring (card : "Bias monitoring" → COVERED)
#    Requires a metrics file. Write a minimal demo JSON :
cat > /tmp/ct-demo/bias-metrics.json <<'EOF'
[
  {
    "metric_name": "demographic_parity_difference",
    "protected_attribute": "candidate_seniority_band",
    "subgroup_a": "junior",
    "subgroup_b": "senior",
    "value": 0.07,
    "threshold": 0.10,
    "within_threshold": true
  }
]
EOF
$CT bias-attest \
  --carve-data $CHAIN --signing-key $KEY \
  --model-id bart-large-mnli-hr \
  --model-version 1.0.0 \
  --model-version-hash $(printf '%032d' 1 | sha256sum | cut -d' ' -f1) \
  --period-from 2026-04-01T00:00:00Z \
  --period-to 2026-04-30T23:59:59Z \
  --metrics-file /tmp/ct-demo/bias-metrics.json \
  --report-hash $(printf '%032d' 3 | sha256sum | cut -d' ' -f1) \
  --computed-by-team compliance-ml \
  --computed-by-tool fairlearn-0.10

# 4. Retention policy declaration (card : "Retention policy" → COVERED)
$CT retention declare \
  --carve-data $CHAIN --signing-key $KEY \
  --default-retention-duration P180D \
  --strategy ARCHIVE \
  --legal-basis "GDPR Art. 5(1)(e) storage limitation + EU AI Act Art. 12.3 (180-day minimum for high-risk system logs)" \
  --declared-by-operator dpo-aryamind-001 \
  --per-event-type-retention ai.inference=P30D,ai.bias.monitoring=P3650D

# 5. AI session start (card : "AI session" → COVERED)
#    --operator-pseudonym must be 64-char hex (HMAC-SHA-256 of the operator
#    identifier ; never raw PII on the chain).
$CT session-start \
  --carve-data $CHAIN --signing-key $KEY \
  --session-id demo-session-001 \
  --model-id bart-large-mnli-hr \
  --model-version-hash $(printf '%032d' 1 | sha256sum | cut -d' ' -f1) \
  --operator-pseudonym $(printf 'recruiter-demo-001' | sha256sum | cut -d' ' -f1) \
  --operator-org-id aryamind-demo \
  --operator-department talent-acquisition \
  --auth-method SSO
```

After this : 5 of 6 AI Decisions cards flip from `GAP` to `COVERED` on the
next `/chain/stats` poll. The "Biometric match" card stays hidden
(`hideWhenEmpty=true`) — the HR-screening demo isn't biometric and emitting
a synthetic match would be a false capability claim.

### 1c. CarveTrace ingestion service

In its own terminal (logs stream there) :

```bash
cd /home/othman/projects/carvetrace-samples/carvetrace-service-ingestion

SPRING_PROFILES_ACTIVE=dev \
  CARVETRACE_STORE_MODE=embedded \
  CARVETRACE_STORE_EMBEDDED_DATA_DIR=/tmp/ct-demo/chain \
  CARVETRACE_SIGNING_TYPE=software \
  CARVETRACE_SIGNING_KEY_PATH=/tmp/ct-demo/keys/producer-key-combined.pem \
  CARVETRACE_INGESTION_DATA_DIR=/tmp/ct-demo/chain \
  CARVETRACE_INGESTION_BUFFER_DIR=/tmp/ct-demo/buffer \
  CARVETRACE_INGESTION_KEY_PATH=/tmp/ct-demo/keys/producer-key-combined.pem \
  CARVETRACE_INGESTION_BUFFER_FULL_POLICY=REJECT \
  CARVETRACE_TIMESTAMPING_TSA_ENABLED=false \
  mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

Wait until you see `Started IngestionServiceApp in N seconds`. From another
terminal :

```bash
curl -s http://localhost:8081/actuator/health    # {"status":"UP"}
```

Notes on the env vars :
- `SPRING_PROFILES_ACTIVE=dev` disables mTLS — plain HTTP on 8080. **Never use
  the dev profile in production.** mTLS is the default posture.
- `CARVETRACE_SIGNING_KEY_PATH` points at a PEM that contains both
  `BEGIN PRIVATE KEY` and `BEGIN PUBLIC KEY` blocks in one file. The combined
  file at `/tmp/ct-demo/keys/producer-key-combined.pem` was produced once by
  concatenating an existing key pair ; no new key material was generated. The
  file must be `chmod 600` or the CLI refuses to use it.
- `CARVETRACE_TIMESTAMPING_TSA_ENABLED=false` makes the demo network-free. If
  you have internet access on the demo machine, set it to `true` to get
  honest TSA anchors in the chain — but the demo runs fine without.

### 1d. Python sidecar (FastAPI + bart-large-mnli)

In its own terminal :

```bash
cd /tmp/n8n-spike/sidecar-spike

HF_HOME=/tmp/n8n-spike/hf-cache \
  CARVETRACE_INGESTION_URL=http://localhost:8080 \
  .venv/bin/uvicorn sidecar:app --host 0.0.0.0 --port 8000
```

First start loads bart from the local cache (~1.3 s). When you see
`Application startup complete`, check :

```bash
curl -s http://localhost:8000/healthz       # {"status":"ok","model_loaded":true}
```

The model_version_hash logged at startup is the SHA-256 of the safetensors
blob — *the proof knows which model version decided*. If you upgrade to a
different bart variant, the hash changes and downstream verifiers can detect
the model change against the chain.

A `debug_proxy:app` variant is also installed in the same dir — it wraps
`sidecar:app` with raw-body logging on `/record-oversight`. Useful for
troubleshooting form-data shape but noisier ; for clean demos use
`sidecar:app`.

---

## (2) Quickest path — run the whole arc with one command

For a smoke test before a real demo :

```bash
cd /tmp/n8n-spike/sidecar-spike
.venv/bin/python demo_runner.py
```

It runs classify → form-submit (programmatically) → drain wait → bundle
export → verify pristine (VERIFIED) → flip a byte → verify tampered (FAILED
with named file). ~15 s. Reports the chain seq advance + the AI verdict + the
exact mismatch line at the bottom.

---

## (3) Manual demo flow — what to do in front of a prospect

Open **three windows** :
- **Window A — browser** : n8n editor at http://localhost:5678/workflow/pfnRN8uWDCz5bg3D. Shows the workflow visually.
- **Window B — terminal** : where you fire curls and run the verifier.
- **Window C — browser tab** : the recruiter's form (URL acquired in step 3).

### Step 1 — Show the chain's current state

```bash
curl -s http://localhost:8081/actuator/prometheus | grep '^carvetrace_chain_seq_current'
# carvetrace_chain_seq_current{producer_id="default-producer",shard_id="0"} 22.0
```

> *"The chain has 22 events recorded so far. Watch it tick up by 2 when we
> screen one CV — one for the AI's inference, one for the recruiter's
> verdict."*

### Step 2 — Trigger a CV screening

The default payload at `/tmp/n8n-spike/sidecar-spike/cv-payload.json` is a
real opensporks HR resume. To swap the CV, edit that file (it's just JSON
with `candidate_id`, `candidate_pseudonym`, `cv_text`, `target_role`).

```bash
curl -s -X POST http://localhost:5678/webhook/ai-act-demo \
  -H "Content-Type: application/json" \
  -d @/tmp/n8n-spike/sidecar-spike/cv-payload.json | python3 -m json.tool
```

Blocks ~8 s while bart classifies on CPU. Returns :

```json
{
  "decision_id": "ct-<uuid>",
  "inference_event_hash_hex": "<64 hex chars>",
  "ingestion_status": "WRITTEN",
  "decision": "good fit",
  "confidence": 0.9248,
  "scores": [
    {"label": "good fit", "score": 0.9248},
    {"label": "marginal", "score": 0.0694},
    {"label": "poor fit", "score": 0.0057}
  ],
  "model_id": "facebook/bart-large-mnli",
  "inference_seconds": 9.0
}
```

> *"The AI just classified, and the decision is already cryptographically
> recorded. `ingestion_status: WRITTEN` means the chain wrote this event
> synchronously — the 64-char hex IS the chain event's hash. We'll re-use it
> in a moment."*

### Step 3 — Get the recruiter's form URL

The workflow has a `Form URL ready` Code node between `Classify` and
the form Wait. It emits the form URL as its output, so the supported
operator path is :

1. Open `http://localhost:5678/home/executions`.
2. Click the latest **Waiting** execution.
3. Click the `Form URL ready` node on the canvas.
4. Copy `form_url` from the right-hand output panel — n8n renders the
   string as a clickable link in its JSON viewer.

No email, no scripting — one click on the node, one click on the link.

For curl-driven scripting (smoke tests, `demo_runner.py`-style
automation) the same URL is still retrievable by API :

```bash
BID="cli-spike-stable-id-v1"
EXEC=$(curl -s -b /tmp/n8n-cookies.txt -H "browser-id: $BID" \
        http://localhost:5678/rest/executions \
       | python3 -c "import json,sys; print(next(e['id'] for e in json.load(sys.stdin)['data']['results'] if e['status']=='waiting'))")
curl -s -b /tmp/n8n-cookies.txt -H "browser-id: $BID" \
     http://localhost:5678/rest/executions/$EXEC \
  | python3 -c "import re,sys; m=re.search(r'http://localhost:5678/form-waiting/[0-9]+\?signature=[a-f0-9]+', sys.stdin.read()); print(m.group(0))"
```

### Step 4 — Recruiter reviews + decides (Window C)

Paste the form URL into Window C. The form renders with the AI's verdict in
the description :

> *"The AI screened the candidate as **good fit** (92.5% confidence) for the
> role. All scores : good fit 92.5% / marginal 6.9% / poor fit 0.6%. Review
> the AI's decision and record your verdict. Your decision will be
> cryptographically linked to the AI's inference event in the CarveTrace
> chain."*

Four form fields :
- **verdict** : dropdown approve / override / escalate
- **override_decision** : free text (only fill if verdict = override)
- **rationale** : free text — the reviewer's reasoning, stored in the chain
- **reviewer_id** : e.g. `recruiter@example.com`

Pick "approve", fill rationale + reviewer_id, click Submit.

For curl-driven submission (testing, not a demo prospect), the form uses
indexed input names internally :

```bash
curl -s -X POST "<form-url>" \
  -F "field-0=approve" \
  -F "field-1=" \
  -F "field-2=AI good-fit aligns with the candidate's experience." \
  -F "field-3=recruiter@example.com"
```

### Step 5 — Watch the chain tick up

In Window B :

```bash
curl -s http://localhost:8081/actuator/prometheus | grep '^carvetrace_chain_seq_current'
# carvetrace_chain_seq_current{producer_id="default-producer",shard_id="0"} 24.0
```

> *"+2. One for the AI's inference (the WRITTEN one we already saw), one for
> the recruiter's verdict — and the recruiter's event has the AI's inference
> hash embedded in it. That's the Article 14 cryptographic link, formed in
> the chain."*

For a live counter you can keep visible during the whole demo :

```bash
watch -n0.5 'curl -s http://localhost:8081/actuator/prometheus | grep "^carvetrace_chain_seq_current"'
```

### Step 6 — Export the bundle

```bash
OUT=/tmp/ct-demo/bundles/manual-$(date +%s).zip
/home/othman/projects/carvetrace-cli/target/carvetrace coverage-report \
  --format=bundle \
  --carve-data=/tmp/ct-demo/chain \
  --signing-key=/tmp/ct-demo/keys/producer-key-combined.pem \
  --producer-id=default-producer \
  --output=$OUT \
  --privacy-mode=internal \
  --from=2026-01-01T00:00:00Z \
  --to=2027-01-01T00:00:00Z \
  --bundle-formats=pdf
ls -la $OUT
unzip -l $OUT | tail -15
```

Bundle is ~400 KB. Inside : `manifest.json`, `bundle.sig`, `report.proto`,
`report.pdf`, `raw/events.proto`, and a complete WASM-based verifier
(`verification/verify.html` + `verify-cli.mjs` + the `.wasm` + the public
key).

> *"This ZIP is the entire evidence package. You hand it to a regulator and
> they verify it without our infrastructure — the verifier is inside the
> bundle, signed with the same producer key as the events."*

### Step 7 — Verify the pristine bundle

```bash
mkdir -p /tmp/manual-verify && unzip -o $OUT -d /tmp/manual-verify > /dev/null
node /tmp/manual-verify/verification/verify-cli.mjs $OUT
```

Expected :

```
=== CarveTrace Evidence Bundle — Independent Verification ===
Bundle : /tmp/ct-demo/bundles/manual-<...>.zip

  ✓ manifest.signature : OK
  ✓ files : 11/11 match manifest
  ✓ embedded report attestation : OK (Article12CoverageReport)

Overall : VERIFIED
```

> *"VERIFIED. Three green checks. The manifest signature traces to our
> producer's public key, every file's SHA-256 matches what's listed in the
> manifest, and the embedded Article 12 coverage report is signed by the
> same key."*

### Step 8 — Tamper with one byte

```bash
TAMPERED=${OUT%.zip}-tampered.zip
cp $OUT $TAMPERED
python3 -c "
import os
p = '$TAMPERED'
size = os.path.getsize(p)
offset = size // 2
with open(p, 'r+b') as fh:
    fh.seek(offset)
    b = fh.read(1)
    fh.seek(offset)
    fh.write(bytes([b[0] ^ 0x01]))
print(f'flipped 1 byte at offset {offset} of {size}')
"
```

> *"I'm going to tamper with this bundle. Just one byte, halfway through the
> file."*

### Step 9 — Verify the tampered bundle

```bash
node /tmp/manual-verify/verification/verify-cli.mjs $TAMPERED
```

Expected :

```
=== CarveTrace Evidence Bundle — Independent Verification ===
Bundle : /tmp/ct-demo/bundles/manual-<...>-tampered.zip

  ✓ manifest.signature : OK
  ✓ files : 10/11 match manifest, 1 mismatch(es)
  ✓ embedded report attestation : OK (Article12CoverageReport)
  ✗ size mismatch on verification/verify.html: declared 695939, actual 695940

Overall : FAILED
```

> *"FAILED. The verifier named the exact file that changed and even reported
> the byte difference. Because the manifest signature commits to every
> file's SHA-256, tampering with any of them — even the verifier itself — is
> caught."*

That's the demo arc.

---

## What the orchestrator does automatically that you skipped manually

The manual flow above omits one structural safety step that
`demo_runner.py` performs : the **drain wait**. `/record-oversight` returns
`BUFFERED` (async path) ; the oversight event sits in the inbound buffer for
a short moment before the DrainRunner writes it to the chain. If you export
a bundle in that gap, the bundle shows the inference but NOT its oversight —
the Article 14 link looks broken to the prospect.

In the manual flow, step 5's chain-seq check effectively does this : if seq
incremented by 2, the oversight is drained. **If it incremented by only 1,
wait a second and try again before going to step 6.** In practice the drain
takes ~10 ms.

The orchestrator polls `carvetrace_chain_seq_current` against a
`seq_before + 2` target with a 30 s ceiling (`wait_for_drain` in
`demo_runner.py`). Fail-loud if drain doesn't catch up.

---

## Useful side commands during a demo

- **Live chain seq** : `watch -n0.5 'curl -s http://localhost:8081/actuator/prometheus | grep "^carvetrace_chain_seq_current"'` — keep this in a corner of your screen ; the number ticks up live.
- **Latest executions in n8n** : Editor → Executions tab → green/red rail for each CV.
- **Sidecar logs** : `tail -f /tmp/sidecar.log` — every `/classify` and `/record-oversight` call.
- **Ingestion service logs** : the terminal where you ran `mvn spring-boot:run`. `DrainRunner` logs every batch drain.
- **Inspect a chain event** : `/home/othman/projects/carvetrace-cli/target/carvetrace prove-event --help` — single-event spotlight proofs.

---

## Stop everything

```bash
# kill sidecar + ingestion service : Ctrl-C in their terminals, or :
pkill -f "uvicorn sidecar:app"
pkill -f "spring-boot:run"
# stop n8n stack (keeps data volumes for next time) :
cd /tmp/n8n-spike/self-hosted-ai-starter-kit && docker compose down
```

To wipe state and start fresh next time :

```bash
docker compose down -v                # nukes postgres + n8n + qdrant volumes
rm -rf /tmp/ct-demo/chain /tmp/ct-demo/buffer /tmp/ct-demo/bundles
# the model cache and the sidecar venv survive — those are expensive to rebuild
```

---

## Troubleshooting

| Symptom | Likely cause | Fast fix |
|---|---|---|
| webhook returns 404 | workflow not active | n8n editor → toggle active switch (top right) |
| webhook returns 500 "Workflow could not be started" | n8n container can't reach the sidecar | check `docker exec n8n wget -qO- http://host.docker.internal:8000/healthz` |
| `/classify` times out | bart not loaded yet | `curl http://localhost:8000/healthz` — wait for `model_loaded:true` |
| Chain seq doesn't increment after `/record-oversight` | DrainRunner stalled | check ingestion service logs ; restart it — events in `/tmp/ct-demo/buffer/` will replay |
| `verify-bundle` exits "PEM is world-readable" | key file got loosened | `chmod 600 /tmp/ct-demo/keys/producer-key-combined.pem` |
| Bundle export hangs | RocksDB primary lock | default mode is `secondary` (read-aside) ; if conflict, restart ingestion service |
| Tampered bundle still says VERIFIED | flipped byte landed in a zip header that the parser couldn't even read past | try a different offset — `size // 3` or `size // 4` |
| n8n form submission via curl returns null fields | curl used label names instead of `field-0`, `field-1`, … | use indexed `field-N` names ; browsers don't have this issue |

---

## Known quirks worth flagging during the demo

1. **WASM CLI verifier returns rc=0 even on FAILED.** The bundled
   `verify-cli.mjs` prints `Overall : FAILED` in stdout but doesn't set a
   non-zero exit code. The Java CLI `carvetrace verify-bundle` does set
   `rc=2` on failure but prints only a 2-line header — not demo-friendly. Use
   the WASM CLI for human-facing output ; parse the `Overall :` line, not the
   rc, when scripting.
2. **Reviewer key is a demo placeholder.** The sidecar uses
   `REVIEWER_KEY_FP_32B = sha256("demo-sidecar-reviewer-key-v1")` for the
   `reviewer_key_fingerprint` field — clearly commented in `sidecar.py`. In
   production the fingerprint would derive from the reviewer's real ECDSA
   public key, managed by the operator's HSM / KMS. If a prospect asks, say
   so explicitly.
3. **`model_version_hash` is genuine.** Computed at boot from the bart
   safetensors blob in the HF cache. The chain commits to it. If you upgrade
   to a different model, the hash changes — a verifier can detect the model
   swap against historical events.
4. **`/record-oversight` is async (BUFFERED).** The oversight event is
   buffered, not written-on-call. The drain wait in `demo_runner.py` is
   structural ; don't skip it when scripting the demo. For the manual flow,
   confirm `chain seq += 2` before exporting any bundle.
5. **n8n form node uses indexed input names (`field-0`, `field-1`, …).**
   Labels are display-only ; the wire format is indexed. Browsers handle the
   label-↔-index mapping ; curl-driven test submissions need to know.
6. **Renaming the `Classify` n8n node breaks the hash transport.** The
   `Record Oversight` HTTP node references it by name in expressions like
   `$('Classify').first().json.inference_event_hash_hex`. There's a sticky
   note in the workflow documenting this. If you must rename, update the
   expressions in `Record Oversight`'s JSON body.

---

## Why the demo machine is currently `/tmp/-based`

The spike grew out of an exploratory session and the artefacts landed in
`/tmp/n8n-spike/` and `/tmp/ct-demo/`. On WSL2 this is durable across
reboots ; on other distros it may not be. Before treating any host as a
stable demo machine :

1. Move `/tmp/n8n-spike/` to `~/carvetrace-demo/n8n-spike/`.
2. Move `/tmp/ct-demo/` to `~/carvetrace-demo/ct-state/`.
3. Update the launch commands above to reference the new paths.
4. Add a `~/carvetrace-demo/start-all.sh` that launches all four pieces in
   the right order (the bash version of the (1) section above).

The sidecar code (`sidecar.py`, `demo_runner.py`, `workflow.json`) is
parametric on env vars or paths it discovers at runtime — moving the dirs
doesn't require code changes, only the env vars in the launch script.
