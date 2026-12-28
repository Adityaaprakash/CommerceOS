# CommerceOS — Phase 10A Report (Self-Service Onboarding & Atomic Provisioning)

Last updated: `2026-12-28` | Scope: **Phase `10A.0`–`10A.3`** (Formal roadmap deferral ADR + backend self-service signup, verified identity ownership, atomic tenant provisioning, trial initialization & onboarding state; **frontend UI deferred to `10A.4`, actual production deployment NOT performed**).

Starting baseline: Phase `10P.4A` closure commit **`72959807c610197f6a8d035d9b75c62bc9a71f2b`** (remote CI **`52252139834`**, **`5/5` passed**; `699/699` backend tests across `133` suites; `427/427` Vitest across `96` files; Flyway `V061`, `61/61` applied, `0` failed, `80` `FORCE RLS` tables).

## Checkpoint Matrix

| Checkpoint | Scope | Commit | Remote CI | Status / Marker |
| --- | --- | --- | --- | --- |
| **10A.0** | Formal roadmap revision & Assisted Pilot deferral (`ADR-017`) | Pending commit | Pending push | `PHASE_10A0_ROADMAP_DEFERRAL_RECORDED` |
| **10A.1** | Self-service merchant signup contracts, validation & verified identity foundation | Not started | — | Pending |
| **10A.2** | Atomic tenant provisioning, permanent subdomain reservation & `OWNER` membership | Not started | — | Pending |
| **10A.3** | Trial initialization, onboarding persistence, idempotency & concurrency verification | Not started | — | Pending |

---

## 10A.0 — Formal Roadmap Revision & Assisted Pilot Deferral (`PHASE_10A0_ROADMAP_DEFERRAL_RECORDED`)

### Decision Recorded (`ADR-017`)

Recorded **`ADR-017: Defer Assisted Pilot Production Validation Until SaaS Productization Is Complete`** in [`ARCHITECTURE_DECISIONS.md`](./ARCHITECTURE_DECISIONS.md):

- **Owner approval:** Aditya approved **Option B** — complete permanent SaaS productization (`10A–10G`) locally before executing actual production infrastructure provisioning and the live Assisted Pilot (`Remaining 10P`).
- **Approved execution order:** `Milestones 0–III` -> `10P.1–10P.4A` engineering preparation -> `10A` -> `10B` -> `10C` -> `10D` -> `10E` -> `10F` -> `10G` -> `Remaining 10P` (authorized production deployment & live Assisted Pilot) -> `11A–11E` (hardening & Commercial v1 release).
- **Preserved gates:** Every Phase `10P` exit criterion (Indian-region deployment, managed PostgreSQL PITR `RPO <= 1h` / `RTO <= 4h`, real Razorpay/Shiprocket/email verification, India CA/legal review `R-05`, `>= 1` real pilot merchant completing live sale, dispatch invoice, and refund/exception rehearsal) and every Commercial v1 checklist item remain mandatory before `11E`.

### Honest Blocker Reclassification

| Blocker | Revised Treatment (`ADR-017`) | Current Status |
| --- | --- | --- |
| **`PROV-01`** | Permanent resolution scheduled in `Phase 10A` (replaces temporary pilot CLI/API; **not marked resolved** until `10A` passes acceptance) | `BLOCKED` _(scheduled in `10A`)_ |
| **`ENT-01`** | Permanent resolution scheduled in `Phase 10E` (replaces temporary `pilot_entitlement_grants`; `FailClosedEntitlementChecker` remains fail-closed until `10E` passes acceptance) | `BLOCKED` _(scheduled in `10E`)_ |
| **`EMAIL-01`** | Production email provider selection (`R-07`), DNS SPF/DKIM/DMARC (`R-01`), and production `EmailProviderPort` adapter remain required (`REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`) | `BLOCKED` / `PENDING_USER_DECISION` |
| **`KMS-01`** | Local env-var KEK rotation verified in `10P.3`; actual production cloud KMS integration pending `R-07` | `PENDING_USER_ACTION` |
| **`TLS-01`** | Custom domain/TLS engineering scheduled in `Phase 10C`; real production DNS & CA TLS activation pending `R-01`/`R-07` | `PENDING_USER_ACTION` |
| **`PITR-01`** | Local logical backup/restore verified in `10P.3`; actual managed production PostgreSQL PITR restore evidence pending `R-07` | `PENDING_EXTERNAL_VERIFICATION` |
| **`MON-01`** | Internal Prometheus/worker endpoints & latency histograms verified in `10P.4A`; external alert delivery pending account/DPA selection | `PENDING_USER_DECISION` |
| **`CADDY-CVE`** | `22 HIGH` Go `stdlib v1.27.3` CVEs (`0` CRITICAL) in `caddy:2.11.9-alpine` tracked for upstream Go `>= 1.27.5` rebuild | `PENDING_EXTERNAL_VERIFICATION` |
| **Actual pilot merchant (`R-02` / `10P`)** | Deferred until after `10G`, **never waived**; mandatory prerequisite for `11A–11E` | `PENDING_USER_ACTION` |
