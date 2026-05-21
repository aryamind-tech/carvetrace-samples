# Runtime spike report — Frappe boot on this WSL did not complete

Status : **STOP per operator exit criterion** (`si pas de hook qui tire
réellement vers un endpoint local au bout du temps imparti → STOP, présente
le coût réel, on rediscute Frappe vs UI plus simple`).

Elapsed on this attempt : ~2 h 15 min (from `git clone frappe_docker` to
this report).

## What actually happened

1. **First attempt** (~10 min) : `docker compose -f pwd.yml up -d` with
   tail-piped output. Pull stalled with all layers in `Pulling fs layer`
   state ; output was buffered behind the tail pipe so no visible progress.
   Killed.

2. **Smoke pulls** to benchmark the channel :
   - `alpine:3.20` (4 MB) → 16 s (~250 KB/s — slow for a tiny image)
   - `mariadb:10.6` (~150 MB compressed) → 1 min 57 s (~1.3 MB/s — better
     but still poor for WSL on a residential link)
   - **Conclusion at this point** : channel is real but slow, frappe/erpnext
     at 804 MB compressed would need ~10 min minimum on a clean run.

3. **Second pull** (`docker pull frappe/erpnext:v16.19.1`, ~50 min) :
   started moving — 4/14 layers complete after ~10 min — then plateaued.
   Throughput cycled between 230 KB/s and 470 KB/s with long flat stretches.
   The orchestrator killed the bg task at its hard 50-min budget while the
   pull was still incomplete.

4. **Third attempt** : `docker compose up -d` (it would re-pull the
   missing layers) — failed almost immediately with `failed to copy: read
   tcp 192.168.255.163:42694->104.16.101.215:443: read: connection reset by
   peer`. **Cloudflare CDN (which fronts Docker Hub) reset the large
   transfer**, the proximate cause of the failed boot.

5. **Net result** : image is **not** in the local cache (`docker images
   frappe/erpnext` empty), no stack is running, **no hook ever fired**.

## What I'd already prepared (so the work isn't lost)

- **`/tmp/frappe-spike/run-spike.sh`** : the spike script is written and
  ready. It would have :
  - polled `/api/method/ping` until 200
  - logged in as `Administrator/admin` (cookie session)
  - **enabled `server_script_enabled` via `bench set-config`** (caught
    upstream : Frappe v15 disables Server Scripts by default ; pwd.yml does
    NOT set this — this would have bitten us silently)
  - started a `socat` listener container on `frappe_docker_frappe_network`
  - created a Webhook (ToDo / after_insert → listener container)
  - created a Server Script (ToDo / After Save → `frappe.log_error`)
  - inserted a ToDo via REST API
  - asserted both hooks fired (listener log + Error Log query)
  - exit 0/3 with a clear verdict
- Source-level confirmation from Phase 0 still holds : Webhook + Server
  Script are well-defined Frappe primitives. The risk that surfaced
  (`server_script_enabled` default-off) confirms the operator's reasoning
  that source-only confirmation isn't enough — runtime catches these.

## The real cost we now know

For Frappe on this WSL :

| Cost item | Estimate (this environment) |
|---|---|
| First-ever image pull | 30 min – 3 h, **unreliable** (Cloudflare CDN resets large transfers) |
| Re-pull if cache cleared | same — no incremental advantage |
| Stack boot (after image cached) | 3–5 min (DB init + site creation) |
| HRMS bake (custom Containerfile) | +10 min one-shot |
| Per-demo warm boot | 30 s – 2 min (just bring up stopped containers) |
| Per-demo cold boot from scratch | 45 min – 3 h |
| Preflight infra dependency | reliable network (WSL hotel-wifi : not reliable) |

The operational risk : **on demo day, if the operator runs `preflight.sh`
on a hotel/coworking link, the Frappe pull will likely fail with a CDN
reset.** Pre-warming on a beefy home/office link mitigates this — but a
laptop reboot, a `docker system prune`, or a sales trip means
re-downloading. The demo is fragile against environmental factors that
have nothing to do with CarveTrace.

## Options to discuss

### A — Stay with Frappe HR, harden the pull
- Pre-bake the full `frappe + erpnext + hrms` image on a machine with a
  beefy link, then ship the resulting image as a `docker save` tarball
  (committed to the demo repo as a Git-LFS asset, or hosted on a CarveTrace
  CDN). Operator's preflight does `docker load < frappe.tar.gz` — no pull
  ever, deterministic timing.
- One-shot cost : ~2 GB Git LFS storage or a small object-storage bucket.
- Per-demo cost : same fast `docker load` everywhere.
- Trade-off : we maintain the bake pipeline (re-bake on Frappe security
  updates).

### B — Step back to a simpler HR-recognizable stack
- Skip Frappe. Build a minimal recruiter-shaped UI in
  **Streamlit / Gradio / FastAPI + HTML** ourselves, with :
  - a candidate list view (looks like an ATS shortlist)
  - per-candidate detail view with AI score + rationale
  - Approve / Override / Escalate buttons that fire `record_oversight`
  - same `record_inference(sync=True)` integration on the AI sidecar
- Loses the "real product" credibility, **but the Article 14 cryptographic
  story is identical** — the demo's whole point is the cryptographic link,
  not the HR UI chrome.
- Phase 1–4 effort : ~2 days instead of 4–5.
- Runs from a single `python -m streamlit run` — boot in 5 s, no docker
  pull risk on demo day.

### C — Hybrid : Frappe for the bake/demo-prep machine, Streamlit for live demos
- Operator's home/office machine runs Frappe HR (slow first time, fast
  afterwards) for "real product" screenshots in pitch decks.
- The live demo at prospect sites uses the Streamlit shell.
- More to maintain. Realistic if you want both audiences.

### D — Accept the cost, keep trying
- Run the pull at a less-loaded time (overnight) on this WSL, hope the
  resets are transient. I don't have evidence this will work — the resets
  happened at multiple time-points during the spike, suggesting they're
  not load-related.

## My recommendation

**B (Streamlit shell).** Reasons :

1. The demo's point is the **cryptographic Article 14 link**, not the HR
   product chrome. A prospect impressed by Frappe's UI but bored by the
   crypto story has misunderstood the pitch. A prospect who sees a
   recognizable shortlist → click Approve/Override → bundle exported → byte
   flipped → red FAILED has the right takeaway from either UI.
2. The deployment risk profile of Frappe (3 GB Docker image, CDN-fragile
   pull, ~3-min cold boot, MariaDB + Redis + Nginx dependencies) is
   anti-aligned with "no dead air on a sales call" — the whole reason
   warm-boot was Phase 0 work.
3. Operator-time-to-confidence : Streamlit is something a non-Frappe-expert
   operator can adapt during a call (different role, different dataset, new
   field) ; Frappe customization needs `bench` muscle memory.
4. Cost halving : 2 days vs 4–5 days = redirect the saved budget to
   verdict-honesty polish + a better narration cheat-sheet.

If you want the "real OSS product" credibility specifically, **A**
(pre-baked tarball) is the right hardening — not B. Tell me which signal
matters more for your prospects : "we wired into ERPNext" or "we caught a
flipped byte cryptographically".

## What's committed

- `demo/PHASE0_DECISIONS.md` (commit `8a4e2d4`, branch `service-mode`, not
  pushed) — the original Phase 0 doc.
- This file (about to be committed in a follow-up commit on the same branch
  to keep the record honest).
- Nothing else built. No Phase 1 work started.

**Waiting for your decision : A, B, C, D, or some variant.**
