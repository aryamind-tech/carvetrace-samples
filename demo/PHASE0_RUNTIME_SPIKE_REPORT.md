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

---

# Follow-up — Retry from Windows-native Docker Desktop (2026-05-22)

Status : **STOP again — hypothesis refuted, throttle is at Docker Hub's CDN,
not WSL.**

Elapsed on this attempt : ~45 min (pull attempts + direct-curl
characterisation + this writeup).

## What was tested

Docker Desktop 4.74.0 is now installed on Windows (engine running in its own
WSL2-backed VM). Pulls from the `othman` Ubuntu-22.04 distro route through
Docker Desktop's VM, so the egress is Windows-side networking — not the
Ubuntu distro's WSL2 NAT. Same residential link as the first attempt.

The operator's hypothesis to test : *"the Cloudflare reset that killed the
WSL attempt was a WSL-networking artefact ; pulling natively from Windows
will let the image come down."*

## Smoke results (fast)

| Test | Result | Time |
|---|---|---|
| `docker pull alpine:3.20` | ✓ pulled cleanly | seconds |
| `curl https://registry-1.docker.io/v2/` from inside docker network | ✓ HTTP 200 | 0.5 s |
| `curl https://production.cloudflare.docker.com/` | ✓ reachable (HTTP 403 as expected unauthenticated) | 0.6 s |

Basic registry + CDN connectivity is fine from Windows-Docker-Desktop's
network. No DNS, no firewall, no MTU issue.

## The Frappe pull (slow / stuck)

Two attempts back-to-back. Each behaved identically :
- 13 of 15 amd64 layers reach `Download complete` within the first 3–4 min
  (these are the small layers, ~138 MB combined).
- The two large layers stall :
  - `sha256:e29ef63e4022…` — **200.9 MB**
  - `sha256:87774f48e82b…` — **445.7 MB**
- `docker system df` size frozen at 150.4 MB (138 MB Frappe small + 12 MB
  alpine) for **6+ min of continuous polling** in attempt 1, then **16+ min**
  in attempt 2.
- No `connection reset by peer` error appeared in either attempt — failure
  mode this time is **silent throttle**, not abrupt reset.

## Direct-curl characterisation (the smoking gun)

To rule out a Docker-CLI bug, I authenticated against the registry, fetched
the multi-arch manifest, drilled into the amd64 manifest, and pulled the
**200.9 MB layer blob** directly with `curl`:

```
HTTP=200  SIZE=39,219,851 / 210,637,578  TIME=300 s (curl --max-time 300 hit)
Sustained throughput : ~130 KB/s
```

39 MB of 200 MB in 5 min, then curl timed out. **HTTP 200 the whole way, no
reset.** At ~130 KB/s sustained, the 200 MB layer needs ~25 min and the
445 MB layer needs ~57 min — assuming the throttle holds and nothing else
breaks. ~80–90 min minimum for these two layers alone, and that's the
optimistic floor.

`alpine:3.20` (separate manifest, different blob set) pulls in seconds. The
**throttle is per-image** — specifically applied to Frappe's blob endpoint at
the Cloudflare edge serving this origin.

## What this means

- The **WSL hypothesis is refuted**. Windows-native Docker Desktop has the
  same problem. The throttle is at Docker Hub's CDN for the Frappe image,
  not in WSL.
- The failure mode is **different** (silent stall vs explicit reset) but the
  practical outcome is identical : pull does not complete in any usable
  window.
- Likely cause : Docker Hub's anonymous-pull rate-limiting degrading
  throughput, or per-edge bandwidth shaping on large unauthenticated
  transfers. Could also be ISP-side throttle on this residential link
  specifically against Cloudflare's CDN — but `curl` had no problem at
  all with the registry's small endpoints, only with the layer blobs.

## Gate status (operator's stated exit criterion)

| Gate | Status |
|---|---|
| 1. Pull frappe/erpnext from Windows | ❌ stalls on the 2 large layers (646 MB combined) |
| 2. Boot stack with HRMS baked + `server_script_enabled` | ⛔ unreachable, blocked by gate 1 |
| 3. Webhook + Server Script fire on Job Applicant insert | ⛔ unreachable, blocked by gate 1 |

**No hook fired this attempt either.** Same exit criterion fires : STOP →
present cost → re-decide.

## Mitigations that would unblock gate 1

In order of operator effort / latency :

1. **Authenticated pull** (`docker login` against a free Docker Hub account).
   Anonymous pulls share a tight global bucket ; authenticated pulls get a
   different, usually-faster bucket. **Cheapest test, ~30 s to try.**
2. **Use a Docker Hub mirror or proxy registry** (`mirror.gcr.io`,
   `public.ecr.aws`, or a GitHub Container Registry mirror of
   `frappe/erpnext` if one exists). Most public mirrors have no anonymous
   throttle on blob endpoints.
3. **Pre-bake the image on a different network** (operator's home/office
   fibre, a cloud VM, or a CI runner) and ship the result as a
   `docker save` tarball — this is **Option A** from the prior report,
   unchanged.
4. **Wait it out** on a clean overnight pull with `docker pull --quiet` and
   a no-timeout wrapper. Even at 130 KB/s, 700 MB ≈ 1 h 30 min if the
   throttle is steady. Could work, no guarantee.

## Verdict and recommendation

The operator's instinct was right that runtime is the only reliable check —
and runtime confirms what source-only review couldn't see. **Pivoting on the
"Windows fixes the pull" hypothesis didn't change the answer.**

Recommendation order (unchanged in substance, refined by the new data) :

1. **Try gate 1 once more with `docker login` first.** 30-second test. If
   the authenticated pull completes in a reasonable time, gates 2 + 3 are
   back on the table and the original Frappe plan resumes. This is the
   only cheap experiment that hasn't been done.
2. If `docker login` doesn't unblock it : **B (Streamlit shell, 2 days,
   zero docker-pull risk)** is the cleanest path forward. The Article 14
   cryptographic story is identical to Frappe's — the HR UI chrome is
   replaceable.
3. **A (pre-baked tarball)** stays viable if the operator specifically
   wants the "real OSS product" signal for prospects. The bake step itself
   has not been tried — it needs a beefy link or a cloud VM, which we
   haven't lined up.

## What's committed

Nothing additional. The pulled small layers (138 MB) sit in the local
Docker cache and don't need cleaning ; they're free re-use for any future
Frappe attempt.

This appendix is the only artefact of attempt 2.

**Waiting for operator call : (1) try `docker login` + re-pull, (2)
pivot to B, (3) line up an A pre-bake on a beefy network, or something
else.**

