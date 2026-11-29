# CommerceOS — Current State

Last updated: 2026-11-29 | Baseline: Phase 0 v0.2 (`8041256`) + Phase 1A Foundation | Maintainer: Adityaaprakash

## 1. Status Summary
| Item | Current evidence |
|---|---|
| Product concept | Domain-neutral, white-label, multi-tenant CommerceOS SaaS; Kitroom (fictional jersey store) as reference config |
| Phase 0 documentation | **Owner-approved v0.2 baseline**: all 13 `.ai/` documents present (`11` core specs + `ARCHITECTURE_DECISIONS.md` `ADR-001..016` + `PHASE_0_SIGNOFF.md`) |
| Architecture & UX review | `C-01..C-06`, `H-01..H-07`, `M-01..M-07` remediated; 11-module DAG cycle-free on paper; `border-strong` `#85858E` WCAG contrast verified (`>=3.33:1` across 7 backgrounds); zero secrets or machine paths in repo files |
| Local Workstation Env | Verified `2026-11-29`: **Eclipse Temurin JDK `21.0.13.1` LTS** installed & configured (`User JAVA_HOME` + `User PATH`, plus MSI `Machine PATH` entry; JDK 17/22/25 preserved); **Maven `3.9.16`**, **Node `v22.18.0`**, **npm `10.9.3`**, **pnpm `11.28.6`**, **Git `2.49.0.windows.1`**, **Docker Desktop `4.99.0` / Engine `29.9.3` / Compose `v5.7.0`** |
| Docker Smoke Test | Verified `2026-11-29`: `docker desktop start --timeout 90` succeeded, `docker info` returned `OSType=linux Driver=overlayfs`, `docker run --rm hello-world` pulled `hello-world:latest` and passed (`Hello from Docker!`). *Limitation:* daemon exited when runner job closed (`task-204`); start Docker Desktop from Windows UI before Phase 1A/1B |
| Git Repository | `main` synchronized with `origin/main` (`https://github.com/Adityaaprakash/CommerceOS.git`), Phase 0 baseline `8041256` -> Phase 1A checkpoint (`feat: establish phase 1a monorepo and application foundation`) |
| Backend / frontend code | **Phase 1A complete (compiling monorepo baseline)**: `apps/backend` (`Spring Boot 4.2.0`, `Spring Modulith 2.2.0`), `apps/storefront` (`Next.js 16.4.6`), `apps/merchant-dashboard` & `apps/platform-admin` (`Vite 8.4.0` + `React 19.3.1`), `packages/{ui,api-client,validation}`, `infrastructure/docker/{backend,storefront}.Dockerfile` |
| Database / migrations | Logical design `v0.2` (`90` tables) only; zero Flyway SQL files (`Phase 1B` scope) |
| Unexecuted / Open Gates | Merchant interviews, India CA/legal GST/DPDP review, Razorpay/Shiprocket approvals, prod infra, runtime RLS isolation tests (`2B–2D`), full WCAG implementation audit, and Compose/Flyway local stack (`1B`) remain **NOT COMPLETED**; Spring Boot 4.x compatibility gate (`ADR-014`) **VERIFIED PASSING** on `4.2.0` |

## 2. Approved Architecture Baseline (`ADR-001` – `ADR-016`)
- **Backend (`ADR-001`, `ADR-008`, `ADR-014`):** Modular monolith with **11 cohesive modules + `shared`** (`identity`, `tenancy`, `catalog`, `inventory`, `customers`, `orders`, `payments`, `fulfilment`, `checkout`, `storefront`, `platformops`), Java 21 LTS, explicit Java mappers (no MapStruct/Lombok), Spring Boot `4.2.0` (`Spring Modulith 2.2.0`, `springdoc-openapi 3.2.1`, `Flyway 12.11.0`, `Hibernate 7.4.15.Final`, `Jackson 3.1.8`) verified in Phase 1A (`3.5.x` fallback only via ADR if future external SDKs prove incompatible), and production `/actuator/**` ingress restricted to internal network (`show-details: never` in base config).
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
| R-06 | Spring Boot 4.x + Jackson 3 third-party starter compatibility smoke verification | Implementation | **Verified Passing (`Phase 1A`, `ADR-014`)**: `Spring Boot 4.2.0` + `Spring Modulith 2.2.0` + `springdoc 3.2.1` + `Flyway 12.11.0` + `Hibernate 7.4.15.Final` + `Jackson 3.1.8` + `Testcontainers 2.0.5` pass `mvnw clean verify` & container build cleanly |
| R-07 | Production Indian cloud host/region, budget, ClamAV/S3 sizing, email vendor | Infrastructure | Before `10P`/`11C` |
| R-08 | Runtime RLS, `SECURITY DEFINER`, pool reuse & webhook authenticator verification | Security Impl | `2A–2D`, `6C`, `11A` |
| R-09 | Solo bandwidth (`25–35 hrs/wk`) vs full P0 scope | Schedule | Mitigated via `10P` Assisted Pilot cutover |
| R-10 | Fictional Kitroom artwork/club assets only | IP / Legal | Before any public demo |
| R-11 | Restart IDE for JDK 21 env pickup, keep Docker Desktop running via Start Menu, push initial GitHub checkpoint | Local Pre-1A | **Resolved for Phase 1A**: Phase 0 committed/pushed (`8041256`), JDK `21.0.13.1` & Docker Engine `29.9.3` active |

## 5. GitHub Checkpoints & Phase 1B Prerequisites
**Phase 0 Baseline Commit:** Verified at `8041256` on `origin/main`.
**Phase 1A Checkpoint Status:** Verified and checkpointed on branch `main` (`feat: establish phase 1a monorepo and application foundation`).
**Exact Prerequisites to Begin Phase 1B:**
1. Confirm `main` and `origin/main` match at the Phase 1A checkpoint commit (`https://github.com/Adityaaprakash/CommerceOS.git`).
2. Keep Docker Engine running for local `compose.yaml` (`PostgreSQL 16/17`, `Redis`, `MinIO`, `ClamAV` profile) on non-conflicting ports (avoiding host containers on `5555`/`5433`).
3. Implement `V001__foundation.sql` (`migration_owner`, non-`BYPASSRLS` `app_runtime`, `rls_lookup_owner`), `.env.example`, and local Compose verification per `DEVELOPMENT_ROADMAP.md` Phase 1B.

## 6. Phase Status Tracker
| Range | Status |
|---|---|
| Phase 0 (`0A–0C`, Audit, Closure & Env Setup) | **Complete & Pushed (`8041256`)** |
| Phase `1A` (Monorepo & Application Foundation) | **Complete (Verified & Checkpointed on `main`)** |
| Phase `1B` (Infra, DB Roles & Flyway) | Next |
| `1C–2D` (Milestone I Kernel, CI, Identity, Tenancy, Isolation Gate) | Not started |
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

```text
Date: 2026-11-29
Phase / feature IDs: Phase 1A — Monorepo & Application Foundation
Branch / commit / PR: main (built atop Phase 0 commit 80412561f5b8e5505b27e591e8b3a78a985a7ad1; commit: "feat: establish phase 1a monorepo and application foundation")
Status: COMPLETE (Verified & Checkpointed on main)
Implemented:
  - Root pnpm 11.28.6 workspace (package.json, pnpm-workspace.yaml, pnpm-lock.yaml, tsconfig.base.json, .prettierrc.json, .prettierignore, .editorconfig, .dockerignore, eslint.config.mjs, README.md, updated .gitignore).
  - Backend foundation in apps/backend: Maven Wrapper 3.9.16 (only-script), Spring Boot 4.2.0, Spring Modulith 2.2.0, springdoc-openapi-starter-webmvc-ui 3.2.1, Flyway 12.11.0, Hibernate 7.4.15.Final, Jackson 3.1.8, PostgreSQL JDBC 42.7.14, Testcontainers 2.0.5. Configured fail-closed stateless SecurityConfig (/actuator/health permitted without details, all else denied), open-in-view=false, ddl-auto=validate, springdoc disabled outside local.
  - Shared packages: packages/ui (Tailwind v4 tokens including #85858E border-strong, Button, Badge, AppShell), packages/validation (Zod 4.6.7 baseline schemas), packages/api-client (API error & base client contracts).
  - Frontend apps: apps/storefront (Next.js 16.4.6 + React 19.3.1 + Tailwind 4.3.5 standalone config), apps/merchant-dashboard (Vite 8.4.0 + React 19.3.1 + React Router 8.5.3 + TanStack Query 5.108.4 + Recharts 3.11.2 + RHF 7.92.0 + Zod 4.6.7 + Zustand 5.1.0), apps/platform-admin (Vite 8.4.0 + React 19.3.1 + React Router 8.5.3).
  - Non-root production Dockerfile baselines: infrastructure/docker/backend.Dockerfile and storefront.Dockerfile (UID 1001).
Commands actually executed:
  - apps/backend\.\mvnw.cmd -version -> Apache Maven 3.9.16, Java 21.0.13.1 LTS (Eclipse Adoptium)
  - apps/backend\.\mvnw.cmd clean verify -> BUILD SUCCESS, Tests run: 2, Failures: 0, Errors: 0, Skipped: 0 (Testcontainers PostgreSQL 16.15 on postgres:16-alpine + ApplicationModules.verify() + MockMvc /actuator/health 200 without details & /api/v1/unimplemented 403)
  - pnpm install --frozen-lockfile && pnpm peers check -> No peer dependency issues found
  - pnpm typecheck && pnpm lint && pnpm format:check -> all exit 0
  - pnpm test -> 6 workspace packages passed (6 test files, 8 tests total; includes React 19 + Recharts compatibility test)
  - pnpm build -> all 6 workspace packages built cleanly (Vite 8.4.0 + Next.js 16.4.6 Turbopack static routes)
  - docker build backend.Dockerfile & storefront.Dockerfile -> exit 0; docker run --entrypoint id -> uid=1001 on both runtime images
  - Clean temp clone reproducibility test (git ls-files staging outside repo): pnpm install --frozen-lockfile, peers check, typecheck, lint, test, build, and mvnw clean verify -> exit 0
Decisions / ADRs:
  - ADR-014 verified PASSING on Spring Boot 4.2.0 + Spring Modulith 2.2.0 + Springdoc 3.2.1 + Flyway 12.11.0 + Hibernate 7.4.15.Final + Jackson 3.1.8 + Testcontainers 2.0.5 on Java 21 LTS; fallback to Spring Boot 3.5.x is NOT needed.
  - Replaced eslint-config-next with @next/eslint-plugin-next 16.4.6 for clean ESLint 10 peer resolution; added direct vite devDependency to platform-admin for strict pnpm Vite client TS typings; excluded generated next-env.d.ts in .gitignore/.prettierignore.
Unresolved risks / blockers: Open commercial/legal/infra/runtime gates R-01..R-05 and R-07..R-10 remain pending future phases; Phase 1B local Compose & Flyway V001__foundation.sql not yet started.
Next phase and prerequisites: Verify pushed Phase 1A checkpoint commit on origin/main -> begin Phase 1B (compose.yaml, DB roles, V001__foundation.sql, .env.example).
```

## 8. Release Evidence
No production release artifacts or deployments exist. Phase 1A backend Testcontainers context boot and Spring Modulith boundary verification pass; domain/RLS suites (`1B–9G`), Assisted Pilot (`10P`), and Commercial v1 (`11E`) release gates remain open.
