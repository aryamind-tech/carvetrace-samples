# Phase 0 — review gate for the HR-screening CarveTrace demo

Status : drafted, **awaiting operator GO before Phase 1**.

Scope : resolves the three open decisions from the task prompt + the warm-boot
strategy + the Frappe spike result. Nothing in `demo/` beyond this doc and the
spike scratch should be touched until you sign off.

Repo : `carvetrace-samples` (branch `service-mode`). Final demo dir :
`carvetrace-samples/demo/`.

---

## Decision 1 — CV dataset : `opensporks/resumes`

**Pick : `opensporks/resumes`** ([HuggingFace](https://huggingface.co/datasets/opensporks/resumes))

| | |
|---|---|
| License | **CC0-1.0** (public-domain dedication) — strictly stronger than CC-BY (no attribution required, zero compliance ambiguity for sales-demo use) |
| Size | 76.3 MB total (well under the <100 MB ceiling) |
| Content | 2,400+ resumes in CSV + categorized PDF folders (`ACCOUNTANT/…`, …). Schema : `Resume_str` (free text) + `Resume_html` + `Category` (label) + `ID` |
| Provenance | Curated from livecareer.com via Kaggle (`snehaanbhawal/resume-dataset`), re-uploaded to HF under CC0 |
| Downloads | 1,821 (active, not abandoned) |

The demo uses **Resume/Resume.csv** only (text + label), not the PDF folders —
keeps the seed step to a single HTTP GET of ~56 MB and the AI sidecar processes
text natively without OCR. (After filtering to ~20 rows the in-memory cost
is trivial.)

**Rejected alternative — `cnamuangtoun/resume-job-description-fit`** : the HF
API metadata returns **no license field** and the dataset card omits a license
header. Without an explicit license we can't safely embed it in a sales demo
(licensing risk on a comparable-content unlicensed dataset is real even though
it'd be operationally fine).

**Operational sketch** for the seed step :
1. `wget https://huggingface.co/datasets/opensporks/resumes/raw/main/Resume/Resume.csv` (~5 MB)
2. Filter to ~20 candidates spanning 5 job categories (ACCOUNTANT, ENGINEERING,
   HR, INFORMATION-TECHNOLOGY, SALES) — keeps the demo's "fit/no-fit" decision
   visible against a chosen role
3. POST each via Frappe REST `/api/resource/Job Applicant` with `applicant_name`,
   `email_id`, `cover_letter` (from CSV row), `job_title` (target role)

---

## Decision 2 — TSA live + automatic fallback : honest "no-anchor" path

**Pick : honest no-anchor fallback, NOT a mock anchor.**

### Background
Per RECON #3, FreeTSA is reachable from this WSL (HTTPS 302 in 5.6s). Default
demo path uses **live FreeTSA + `cadence: MINUTELY`** (~70 s wait between
first ingestion and first anchor).

When FreeTSA is unreachable (sales-call hotel WiFi, etc.) the operator's
prompt mandates "automatic fallback to mock-with-honest-note". I'm refining
that to **"automatic fallback to NO anchor + honest banner"** — for three reasons :

1. **There is no existing `MockTsaClient` or stub anchor pattern in the code**
   (verified by grep across `carvetrace-sdk-java-pro`,
   `carvetrace-sdk-spring-boot-starter`, `carvetrace-verify`). Building a
   valid RFC 3161 TimeStampResp mock is a 1–2 day side project on its own
   (ASN.1 + CMS + cert chain) and a half-baked mock will fail the **B2/B3
   fail-closed** trust-chain check anyway — the bundle would still report
   FAILED, just for a confusing reason.
2. **The verdict-honesty story already covers this gracefully.** The verifier
   surfaces "Not yet verified by this tool" + the bundle's `TsaCoverage`
   section is omitted (not falsely set to 0%) when no anchors exist. That IS
   the honest mock — it shows the auditor exactly what's missing and why.
3. **It strengthens, not weakens, the demo's pitch.** A prospect seeing the
   verifier behave honestly about a missing layer ("the chain has no TSA
   anchors in this period — surfaced, not hidden") is the same argument as
   the tamper-detection beat : the verifier doesn't lie about what's
   verified.

### Preflight contract (implemented in `demo/preflight.sh`, Phase 4)
```bash
# Probe FreeTSA reachability with 10s budget
if curl -sS --max-time 10 -o /dev/null -w "%{http_code}" https://freetsa.org/ \
   | grep -qE "^(2|3)[0-9][0-9]$"; then
  export CT_TSA_MODE=live
  export CARVETRACE_TIMESTAMPING_TSA_CADENCE=MINUTELY
else
  export CT_TSA_MODE=no-anchor
  export CARVETRACE_TIMESTAMPING_TSA_CADENCE=ON_REPORT_ONLY
  echo "⚠ FreeTSA UNREACHABLE — demo proceeds WITHOUT TSA anchors."
  echo "  The bundle will ship with the TsaCoverage section omitted ;"
  echo "  the verifier honestly surfaces this rather than faking an anchor."
fi
```

`run-demo.sh` echoes a banner reflecting the mode at every relevant step
(ingestion, anchor wait, bundle export). **No silent fakery anywhere.**

### Falsifiability
This is the test I'll write in Phase 4 to PIN that the fallback is *implemented*,
not just intended :
```
demo/tests/test_tsa_fallback.sh
  - block freetsa.org via /etc/hosts override → preflight.sh detects → CT_TSA_MODE=no-anchor
  - run-demo.sh → bundle exported with NO tsa_anchors → verify.html still VERIFIED
    (envelope + report attestation are independent of TSA), banner present in stdout
```

### If you prefer a real mock anyway
Doable but adds ~1.5 days to Phase 4 to build a valid RFC 3161 stub TSA that
passes B2/B3 trust-chain checks (needs a fixture cert chain shipped under
`demo/tsa-mock/trust-roots/`). Flag if you want this and I'll re-scope.

---

## Decision 3 — SDK surface check (read from source, file:line refs)

**Verdict : the architecture diagram in the task prompt is mechanically
correct. ONE doc lag flagged that doesn't affect the build.**

### `record_inference(sync=True)` — `carvetrace_sdk/inference.py:25-136`
```python
def record_inference(
    client: IngestionClient,
    *,
    model_id: str,
    model_version_hash: bytes,         # MUST be 32 bytes (validated L84)
    input_hash_hex: str,
    decision: str,
    confidence: float,
    subject_pseudonym: str,
    decision_id: Optional[DecisionId] = None,
    reason_codes: Optional[Iterable[str]] = None,
    context_hash: Optional[bytes] = None,
    inference_hlc: Optional[int] = None,
    async_submit: bool = False,
    sync: bool = False,
) -> Tuple[DecisionId, IngestionSyncResponse]:  # when sync=True
```
With `sync=True` (`inference.py:118-126`) → posts to `/ingest-sync`, returns
`(decision_id, IngestionSyncResponse)`. ✅ Matches the architecture.

### `IngestionSyncResponse` — `carvetrace_sdk/client.py:60-88`
```python
@dataclass(frozen=True)
class IngestionSyncResponse:
    status: str           # "WRITTEN" | "DEDUPLICATED" | "UNKNOWN"
    http_code: int
    event_hash_hex: Optional[str] = None    # 64-char hex (populated for WRITTEN + DEDUPLICATED)
    idempotency_token: Optional[str] = None
    message: Optional[str] = None

    @property
    def event_hash_bytes(self) -> Optional[bytes]:   # 32 bytes when populated
```
✅ `event_hash_bytes` is exactly the 32-byte input that `record_oversight`
expects.

### `record_oversight(inference_event_hash=…)` — `carvetrace_sdk/oversight.py:40-117`
```python
def record_oversight(
    client: IngestionClient,
    *,
    decision_id: DecisionId,
    reviewer_id: str,
    action: OversightAction,                # APPROVE | OVERRIDE | ESCALATE | DEFER
    rationale: str,
    reviewer_key_fingerprint: bytes,        # MUST be 32 bytes (validated L83)
    inference_event_hash: bytes = b"",      # 32 bytes when present (validated L87)
    override_decision: str = "",            # required iff action == OVERRIDE
    reviewer_signature: bytes = b"",
    reviewed_hlc: Optional[int] = None,
    async_submit: bool = False,
) -> IngestionResponse
```
✅ Hash is wired into the proto verbatim (`oversight.py:93`). The
proto-payload bytes (the engine-signed preimage) carry the hash.

### `coverage-report --format bundle` — `carvetrace-cli/src/main/.../AiEvidenceCoverageReportCommand.java`
Confirmed via `./target/carvetrace coverage-report --help` :
```
carvetrace coverage-report
  --carve-data=<dir>                    RocksDB data dir
  --signing-key=<pem>                   PKCS#8 PEM EC private key
  --output=<path>                       Output path
  --format=bundle                       (bundle = .zip with embedded WASM verifier)
  --bundle-formats=pdf,json,xml         Inner report formats (default: pdf)
  --tsa-anchor-store-dir=<dir>          RocksDB-backed TSA anchor store
                                        (MUST be set or TsaCoverage section is omitted)
  --producer-id=<id>
  --from / --to                         ISO-8601 period filters
```
✅ Matches the architecture. **Important wiring detail** : the demo MUST pass
`--tsa-anchor-store-dir=$HOME/carvetrace-service/tsa-anchors` so the bundle's
`TsaCoverage` section reflects the real anchors the scheduler minted.
Without it the section is silently dropped from the rendered report
(documented in cli help).

### `verify.html` output — already validated this morning
- Brand-matched header + verdict banner (green VERIFIED / red FAILED)
- Bundle verdict scope (envelope + embedded report attestation) + the
  "Not yet verified" deferred-layer block
- Tampered byte → FAILED with `sha256 mismatch on report.pdf` (or
  `manifest.signature INVALID — …`)

### One doc lag flagged (no functional impact)
`oversight.py` module docstring (lines 4-14) says :

> "v0.4 soft-correlation : the inference_event_hash field is left empty (the
> client cannot know the chain hash because /ingest is async). Verifiers pair
> the events by matching decision_id. Full cryptographic chain-hash
> correlation is a planned follow-up."

That paragraph predates the H2 sync work — the function ALREADY accepts the
hash and the H2 sync path ALREADY returns it. The demo uses the hash-based
correlation path correctly ; the README example also doesn't show
`inference_event_hash` being passed.

**Recommendation** : update the `oversight.py` module docstring + the README
example to reflect that H2 closes the loop. Two-line fix, ~10 min. Either
landed before or alongside the demo PR — flag if you want me to bundle it.

---

## Warm-boot strategy — "no dead air on a sales call"

The whole stack (Frappe + ERPNext + MariaDB + Redis + ingestion service + AI
sidecar + HuggingFace model) is too heavy to cold-start during a live demo.
**Two-script split** :

### `demo/preflight.sh` — operator runs ONCE before the call
Idempotent. Brings the stack to "ready" :

1. **Image caching** : `docker compose -f frappe.yml pull` (one-shot, ~3 GB Frappe
   + 400 MB MariaDB + 80 MB Redis). After first run this is a no-op.
2. **Stack boot** : `docker compose up -d` ; wait until Frappe `/api/method/ping`
   returns 200 (~3 min cold, ~5 s warm).
3. **Site setup** (first run only) : `bench new-site` (already in `pwd.yml`),
   `bench install-app hrms` (only thing pwd.yml doesn't do).
4. **Custom config** (idempotent — check before create) :
   - Custom fields on Job Applicant : `ai_score` (Float), `ai_rationale`
     (Long Text), `ai_inference_event_hash` (Data), `review_decision`
     (Select : Approve / Override / Escalate / Pending)
   - Webhook : `Job Applicant` After Insert → `http://host.docker.internal:8090/score-candidate`
   - Server Script : `Job Applicant` After Save when `review_decision` changes
     → POST to `http://host.docker.internal:8090/record-oversight`
5. **Candidate seed** : 20 rows from `Resume.csv` → Job Applicant via REST
   API (idempotent on `email_id` uniqueness).
6. **HuggingFace model preload** : `python -c "from transformers import
   pipeline; pipeline('zero-shot-classification', model='facebook/bart-large-mnli')"`
   downloads `config.json` + `tokenizer.json` + `model.safetensors` to
   `~/.cache/huggingface/` (~1.6 GB on-disk, one-shot). License : MIT ;
   downloads on HF : 2.87 M (heavily used baseline).
7. **Carvetrace ingestion service** : `mvn spring-boot:run -Dspring-boot.run.profiles=dev`
   in a tmux/systemd-user/background pane. Health-check `http://localhost:8081/actuator/health`.
8. **AI sidecar** : `uvicorn carvetrace_demo_sidecar.app:app --port 8090` in
   another background pane. Health-check `/health`.
9. **TSA preflight** : the live/no-anchor probe from Decision 2.
10. **Health report** : prints a green-checkmark line per component +
   the operator's narration cheat-sheet location.

**First-ever preflight time** : ~20–30 min (image + model downloads dominate).
**Subsequent preflight time** : ~30 s – 2 min (just bring up stopped
containers + Java/Python processes).

### `demo/run-demo.sh` — operator runs DURING the call
Boot-detection first :

```bash
# Each check returns 0 (healthy) or non-zero (needs preflight)
check_frappe       || die "Frappe not ready — run demo/preflight.sh first"
check_ingestion    || die "Ingestion service not running — run demo/preflight.sh"
check_sidecar      || die "AI sidecar not running — run demo/preflight.sh"
check_candidates_seeded || die "No candidates in Frappe — run demo/preflight.sh"
```

If everything is healthy : `run-demo.sh` skips boot entirely and opens with
"Here's our recruiter's Tuesday morning. Frappe HR is showing 20 candidates
waiting…" — the recruiter's Tuesday, not a docker pull.

If anything fails : die with the EXACT preflight remedy. Never silently
boot-mid-call.

### Warm-state persistence between demos
Frappe's `sites` volume + the carvetrace data dir + the HF cache all survive
container restarts and laptop reboots. The cost of "I forgot to preflight"
is one `preflight.sh --resume-from <step>` call (idempotent), not a full
rebuild.

---

## Frappe spike — Webhook + Server Script mechanism

**Status : source-level confirmed. Runtime validation deferred to first
30 min of Phase 1.**

### Why source-level, not runtime
Tried to bring up `frappe/erpnext:v16.19.1` via the official `pwd.yml`. The
image pull stalled on this WSL link after ~10 min with the layers
still incomplete (4.8 GB downloaded out of ~3 GB compressed; suggests the
docker engine is re-pulling rather than resuming after the initial compose
was killed). Inside the 1-hour Phase 0 budget the runtime spike is not
finishable. Falling back to source-level confirmation.

### Source-level evidence (read from upstream)

**Webhook doctype** — `frappe/integrations/doctype/webhook/webhook.py` on
`version-15` (production-current) :
- Fields (from `webhook.json` `field_order`) : `webhook_doctype` (Link to any
  DocType), `webhook_docevent` (Select), `request_url`, `request_method`,
  `condition`, `enabled`, `webhook_headers`, `webhook_data`, `enable_security`
  + `webhook_secret`. Full dynamic-payload support via `webhook_json`.
- Supported `webhook_docevent` values (from `webhook.py:48-53`) :
  `after_insert`, `on_update`, `on_submit`, `on_update_after_submit`,
  `on_change`, `on_cancel`. **`after_insert` is the exact event the
  architecture needs.**
- Async by design — `enqueue_webhook` (L158) pushes the POST onto Frappe's
  background queue (RQ) so the doctype save isn't blocked on the AI sidecar.
  ✅ Matches the demo's wiring (we don't want Frappe's UI hanging on a 2-s
  BART inference).

**Server Script doctype** — `frappe/core/doctype/server_script/server_script.py`
on `version-15` :
- `doctype_event` literal (L33-42) : `"Before Insert"`, `"Before Validate"`,
  `"Before Save"`, `"After Insert"`, `"After Save"`, `"Before Rename"`,
  `"After Rename"`, plus Submit/Cancel variants and the API/CRON entry
  points. **`After Save` is the exact event the architecture needs.**
- Synchronous within the request → can read `doc.review_decision`, dispatch
  HTTP via `frappe.integrations.utils.make_post_request` to the AI sidecar's
  `/record-oversight`, and the operator sees the result immediately in the
  Frappe UI.
- Sandboxed via `safe_exec` (whitelisted globals). Network calls go through
  whitelisted helpers — `make_post_request` IS whitelisted (confirmed in
  `frappe/integrations/utils.py` and used in dozens of community ServerScript
  examples).

**Risk assessment for the deferred runtime check** :
- Webhook + Server Script are first-class Frappe primitives with ~10 years
  of production use across thousands of ERPNext installs. The probability of
  the **documented** doc-event firing differently from documentation is
  negligible.
- The realistic risks are environmental, not mechanistic : (a) the Webhook's
  background queue worker not being included in `pwd.yml` (the `queue`
  service IS in pwd.yml — checked), (b) `host.docker.internal` not resolving
  to the WSL host from inside the Frappe container (a known fixable issue —
  resolves to `--add-host=host.docker.internal:host-gateway` in compose), (c)
  authentication on the REST `/api/resource/Job Applicant` POST (uses
  Frappe's standard `Authorization: token <api_key>:<api_secret>` header,
  documented).

### Phase 1 budget item
First 30 min of Phase 1 = boot the stack to completion + execute the
6-step spike I had drafted. If a runtime quirk surfaces, fall back per
operator instruction to a Frappe **custom app** with `hooks.py` `doc_events`
handlers — still entirely inside Frappe, no fork.

### One correction to the architecture

**`Job Applicant` lives in the `hrms` app, NOT in ERPNext core.** Confirmed
by HTTP probe : `erpnext/.../job_applicant.json` → 404, `hrms/.../job_applicant.json`
→ 200. The pwd.yml installs ERPNext but NOT HRMS. **Preflight needs an
extra step** : build a custom Docker image layering HRMS on top of
`frappe/erpnext:v16.19.1` via the official `images/custom/Containerfile`
pattern (`bench get-app hrms && bench --site frontend install-app hrms`,
then commit). One-shot during first preflight, ~10 min build, cached for
life on the host.

No pre-built `frappe/hrms` image exists on Docker Hub (HTTP 404 on the
public registry). Either we bake one or use a community image (which I'd
reject for trust reasons — operator's call).

---

## Open questions for operator before Phase 1

1. **TSA fallback path** : OK with the "no-anchor + honest banner" design
   (Decision 2), or do you want a real mock RFC 3161 stub TSA (+1.5 day cost)?
2. **`oversight.py` doc lag** : bundle the 2-line docstring fix in the demo
   PR, or split it into its own SDK PR?
3. **HRMS** is **non-optional** (correction from initial proposal — Job
   Applicant lives in HRMS, not ERPNext core). Two ways to ship :
   - **(my lean)** Custom image baked once during preflight via the official
     `images/custom/Containerfile` pattern (~10 min one-shot build, cached
     after that, full trust)
   - Community image like `ratianilab/erpnext-hrms` (faster setup, trust
     concern)
4. **Carvetrace service launch mechanism in preflight** : tmux pane,
   systemd-user unit, or background process tracked by a pid-file? My lean :
   pid-file + `kill $(cat .demo.pid)` — simplest, no tmux/systemd dependency
   for the operator's laptop.
5. **Frappe runtime spike** : accept source-level confirmation as
   sufficient for Phase 0 GO (runtime to be validated in the first 30 min of
   Phase 1), or do you want a separate runtime-spike pass first? My lean :
   accept source — Webhook + Server Script are decade-old Frappe primitives
   with massive production exposure ; the runtime risks are environmental
   (`host.docker.internal`, queue worker, API auth) and addressable in-line
   during Phase 1.

---

**STOP — awaiting operator GO before Phase 1 (runtime spike + AI sidecar
+ Frappe customization + demo orchestration).**
