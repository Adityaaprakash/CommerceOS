# CommerceOS — Current State

Last updated: 2026-11-29 | Baseline: Phase 0 v0.2 (Owner Approved) | Maintainer: Adityaaprakash

## 1. Status Summary
| Item | Current evidence |
|---|---|
| Product concept | Domain-neutral, white-label, multi-tenant CommerceOS SaaS; Kitroom (fictional jersey store) as reference config |
| Phase 0 documentation | **Owner-approved v0.2 baseline**: all 13 `.ai/` documents present (`11` core specs + `ARCHITECTURE_DECISIONS.md` `ADR-001..016` + `PHASE_0_SIGNOFF.md`) |
| Architecture & UX review | `C-01..C-06`, `H-01..H-07`, `M-01..M-07` remediated; 11-module DAG cycle-free on paper; `border-strong` `#85858E` WCAG contrast verified (`>=3.33:1` across 7 backgrounds); zero secrets or machine paths in repo files |
| Local Workstation Env | Verified `2026-11-29`: **Eclipse Temurin JDK `21.0.13.1` LTS** installed & configured (`User JAVA_HOME` + `User PATH`, plus MSI `Machine PATH` entry; JDK 17/22/25 preserved); **Maven `3.9.16`**, **Node `v22.18.0`**, **npm `10.9.3`**, **pnpm `11.28.6`**, **Git `2.49.0.windows.1`**, **Docker Desktop `4.99.0` / Engine `29.9.3` / Compose `v5.7.0`** |
| Docker Smoke Test | Verified `2026-11-29`: `docker desktop start --timeout 90` succeeded, `docker info` returned `OSType=linux Driver=overlayfs`, `docker run --rm hello-world` pulled `hello-world:latest` and passed (`Hello from Docker!`). *Limitation:* daemon exited when runner job closed (`task-204`); start Docker Desktop from Windows UI before Phase 1A/1B |
| Git Repository | Initialized on `main`; `origin` set to `https://github.com/Adityaaprakash/CommerceOS.git`; valid global identity (`Adityaaprakash`); `.gitignore` & `.gitattributes` active; **initial commit & push pending owner execution** |
| Backend / frontend code | Not scaffolded or implemented (Phase 1A not started) |
| Database / migrations | Logical design `v0.2` (`90` tables) only; zero Flyway SQL files |
| Unexecuted / Open Gates | Merchant interviews, India CA/legal GST/DPDP review, Razorpay/Shiprocket approvals, prod infra, runtime RLS isolation tests, Spring Boot 4 starter compatibility smoke build, and full WCAG implementation audit remain **NOT COMPLETED** |

## 2. Approved Architecture Baseline (`ADR-001` – `ADR-016`)
- **Backend (`ADR-001`, `ADR-008`, `ADR-014`):** Modular monolith with **11 cohesive modules + `shared`** (`identity`, `tenancy`, `catalog`, `inventory`, `customers`, `orders`, `payments`, `fulfilment`, `checkout`, `storefront`, `platformops`), Java 21 LTS, explicit Java mappers (no MapStruct/Lombok), Spring Boot 4.x (`Spring Modulith 2.x`, `springdoc-openapi 3.1.x`, Flyway, Hibernate 7, Jackson 3) with documented `3.5.x` fallback ONLY via ADR if Phase 1A proves incompatibility.
- **Security & Isolation (`ADR-002`, `ADR-003`, `ADR-007`):** Shared PostgreSQL + `FORCE RLS`, non-`BYPASSRLS` `app_runtime`, `SECURITY DEFINER` pre-tenant lookups (`SET search_path`), active-TX fail-closed `set_config`, separated `shopper_identities` / `merchant_users` / `platform_users`, fixed `SystemRole` + `extra_permissions`, ClamAV + MinIO/S3 (`ADR-013`).
- **Frontend (`ADR-004`, `ADR-016`):** **3 apps** (`apps/storefront` Next.js, `apps/merchant-dashboard` Vite, `apps/platform-admin` Vite) + **3 packages** (`ui`, `api-client`, `validation`), `Path=/` SSR cookies, HMAC `X-Internal-Tenant-Host`, `X-Tenant-Id` workspace header, `#85858E` `border-strong`.
- **Commerce & Release (`ADR-005`, `ADR-006`, `ADR-009`–`012`, `ADR-015`):** Merchant-owned Razorpay accounts (no pooled funds/Route), sorted `FOR UPDATE` stock+patch locking, `INITIATING` lease, audited late-capture coupon overage, dispatch-based GST invoicing (provisional), permanent subdomain reservation, Assisted Pilot (`10P`) vs Commercial v1 (`11E`) release gates.

## 3. Environment Limitations (Observed `2026-11-29`)
1. **Parent IDE Process Env Cache:** Although `User JAVA_HOME` (`C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot`), `User PATH`, and Adoptium's `Machine PATH` resolve **Java `21.0.13.1`** in fresh Windows registry-loaded shells, an **already-running IDE session** started before JDK 21 installation continues inheriting `JDK 17`/`JDK 25` until the IDE/terminal host is restarted (or until activating JDK 21 in-session).
2. **Docker Desktop Persistence Under Command Runner:** Starting Docker Desktop inside an ephemeral sub-shell succeeds (`hello-world` passed), but the runner job object shuts down child GUI processes upon command completion. Docker Desktop must be launched from the Windows Start Menu / Desktop before Phase 1A/1B Compose & Testcontainers runs.
3. **Existing Host Containers:** Docker contains two unrelated existing containers (`worldcup-postgres` on `5555`, `ranga-postgres` on `5433`) belonging to other projects—do not disturb them; reserve port `5432` (or non-conflicting ports) for CommerceOS local Compose in Phase 1B.

## 4. Open Risks & Validation Gates (Unresolved — Do NOT Mark Complete)
| ID | Issue | Category | Resolve by |
|---|---|---|---|
| R-01 | CommerceOS / Kitroom trademark & domain registration | Commercial | Before public branding |
| R-02 | Merchant discovery interviews (10–15) & tier pricing validation (`₹799`/`₹1,499`/`₹2,999`) | Commercial | Parallel from `1A`, before `10D`/`11E` |
| R-03 | Razorpay merchant credential vs Partner OAuth & RBI e-mandate commercial approval | Commercial | Feasibility before `6B`; live approval before `10P`/`10D` |
| R-04 | Shiprocket API rate limits, COD settlement & reverse pickup commercial terms | Commercial | Before `7B`/`10P` |
| R-05 | India CA/legal review: GST (`UNREGISTERED`/`REGULAR`/`COMPOSITION`), dispatch invoicing vs advances, HSN slabs, Credit Notes, `country_of_origin`, DPDP Act (full enforcement May 2027) | Legal / Tax | Before `10P` live customer orders |
| R-06 | Spring Boot 4.x + Jackson 3 third-party starter compatibility smoke verification | Implementation | **Phase 1A gate** (`ADR-014`) |
| R-07 | Production Indian cloud host/region, budget, ClamAV/S3 sizing, email vendor | Infrastructure | Before `10P`/`11C` |
| R-08 | Runtime RLS, `SECURITY DEFINER`, pool reuse & webhook authenticator verification | Security Impl | `2A–2D`, `6C`, `11A` |
| R-09 | Solo bandwidth (`25–35 hrs/wk`) vs full P0 scope | Schedule | Mitigated via `10P` Assisted Pilot cutover |
| R-10 | Fictional Kitroom artwork/club assets only | IP / Legal | Before any public demo |
| R-11 | Restart IDE for JDK 21 env pickup, keep Docker Desktop running via Start Menu, push initial GitHub checkpoint | Local Pre-1A | **Before Phase 1A** |

## 5. Initial GitHub Checkpoint & Exact Phase 1A Prerequisites
**Initial GitHub Checkpoint Status:** Ready locally on branch `main` (uncommitted by design). User runs:
```powershell
# From the repository root:
git status --short
git add .ai .gitignore .gitattributes
git diff --cached --stat
git commit -m "docs: finalize Phase 0 baseline architecture and governance"
git push -u origin main
```
**Exact Prerequisites to Begin Phase 1A:**
1. Push initial Phase 0 checkpoint commit to `https://github.com/Adityaaprakash/CommerceOS.git` and confirm clean `git status`.
2. Restart Antigravity IDE / open a fresh Windows terminal so default process `java -version`, `javac -version`, and `mvn -version` resolve **`21.0.13.1`** natively without manual session overrides.
3. Launch **Docker Desktop** from Windows Start Menu so the Linux engine stays persistently available for Testcontainers/Compose.
4. Approve Phase 1A branch creation (`git switch -c feature/phase-1a-foundation`) to bootstrap monorepo skeletons and verify Spring Boot 4.x compatibility (`ADR-014`).

## 6. Phase Status Tracker
| Range | Status |
|---|---|
| Phase 0 (`0A–0C`, Audit, Closure & Env Setup) | **Technically Ready for Initial GitHub Checkpoint** (docs v0.2 approved; JDK 21 installed; Docker smoke-tested; Git initialized on `main`) |
| `1A–2D` (Milestone I) | Not started (blocked until initial GitHub push + IDE restart/persistent Docker start) |
| `3A–7E` (Milestone II) | Not started |
| `8A–9G` (Milestone III) | Not started |
| `10P` (Milestone IV Assisted Pilot) | Not started |
| `10A–10G` (Milestone V SaaS) | Not started |
| `11A–11E` (Milestone VI Commercial v1) | Not started |

## 7. Append-Only Phase Evidence Log
```text
Date: 2026-11-29
Phase / feature IDs: Phase 0 Final Closure & Workstation Setup
Branch / commit / PR: main (uncommitted initial checkpoint; remote origin = https://github.com/Adityaaprakash/CommerceOS.git)
Status: COMPLETE (Technical Closure — Ready for Initial GitHub Push)
Implemented:
  - Verified all 13 .ai/ documents exist and contain zero secrets or machine-specific paths.
  - Installed Eclipse Temurin JDK 21.0.13.102 (C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot) via winget; preserved JDK 17, 22, 25.
  - Configured User JAVA_HOME and User PATH for JDK 21; verified java 21.0.13.1, javac 21.0.13.1, and Maven 3.9.16 (using JDK 21.0.13.1) in a fresh child shell loading Registry Machine+User env.
  - Started Docker Desktop 4.99.0 (Engine 29.9.3, OSType=linux, Driver=overlayfs) and passed `docker run --rm hello-world`.
  - Initialized Git on `main`, set `origin` remote, validated existing global Git identity (`Adityaaprakash`), and verified `.gitignore`/`.gitattributes` rules.
Commands actually executed:
  - winget install --exact --id EclipseAdoptium.Temurin.21.JDK --accept-package-agreements --accept-source-agreements -> exit 0
  - powershell.exe -NoProfile (Registry Machine+User env) -> java 21.0.13.1 LTS, javac 21.0.13.1, mvn 3.9.16 (JDK 21.0.13.1), node v22.18.0, npm 10.9.3, pnpm 11.28.6, git 2.49.0.windows.1, docker 29.9.3, docker compose v5.7.0
  - docker desktop start --timeout 90 + docker version + docker info + docker ps + docker run --rm hello-world -> Hello from Docker!
  - git init -b main + git remote add origin + git status + git check-ignore -> verified .ai/ tracked; .env/.env.local/credentials.json/private.key/target/node_modules/.idea ignored
Decisions / ADRs: Owner approved Phase 0 v0.2 and ADR-001..ADR-016 (provisional commercial/legal assumptions retained).
Unresolved risks / blockers: IDE parent process env refresh (restart IDE), persistent Docker Desktop launch via Windows UI, initial GitHub push, plus open Phase 1A+/commercial gates R-01..R-10.
Next phase and prerequisites: Commit & push Phase 0 checkpoint to origin/main, restart IDE & launch Docker Desktop via Windows UI -> start Phase 1A.
```

## 8. Release Evidence
No release artifacts, Testcontainers suites, or production deployments exist. Assisted Pilot (`10P`) and Commercial v1 (`11E`) release gates remain open.
