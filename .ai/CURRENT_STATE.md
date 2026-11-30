# CommerceOS — Current State

Last updated: 2026-11-30 | Baseline: Phase 0 (`8041256`) + Phase 1A (`1b06d9b`) + Phase 1B (`c674b5b`) + Phase 1C (`138c45c`) + Phase 1D (`8818949`, CI Run `46293452632` Passed; `494f970` CI Run `46296818119` Passed) + Phase 2A (`9a943a5` merged into `main` at `e95fce4`, `853987e`) + Phase 2B (implemented, security-reviewed & locally verified; pushing directly to `main`) | Maintainer: Adityaaprakash

## 1. Status Summary
| Item | Current evidence |
|---|---|
| Product concept | Domain-neutral, white-label, multi-tenant CommerceOS SaaS; Kitroom and Loomcraft Goods configured strictly as independent fictional demo tenants |
| Phase 0 documentation | **Owner-approved v0.2 baseline**: all 13 `.ai/` documents present (`11` core specs + `ARCHITECTURE_DECISIONS.md` `ADR-001..016` + `PHASE_0_SIGNOFF.md`) |
| Architecture & UX review | `C-01..C-06`, `H-01..H-07`, `M-01..M-07` remediated; 12-module DAG cycle-free in code (`ApplicationModules.verify()` + ArchUnit `1.5.1`); `border-strong` `#85858E` WCAG contrast verified (`>=3.33:1` across 7 backgrounds); zero secrets or machine paths in repo files |
| Local Workstation Env | Verified `2026-11-29`: **Eclipse Temurin JDK `21.0.13.1` LTS** installed & configured (`User JAVA_HOME` + `User PATH`, plus MSI `Machine PATH` entry; JDK 17/22/25 preserved); **Maven `3.9.16`**, **Node `v22.18.0`**, **npm `10.9.3`**, **pnpm `11.28.6`**, **Git `2.49.0.windows.1`**, **Docker Desktop `4.99.0` / Engine `29.9.3` / Compose `v5.7.0`** |
| Docker Smoke Test | Verified `2026-11-29`: `docker desktop start --timeout 90` succeeded, `docker info` returned `OSType=linux Driver=overlayfs`, `docker run --rm hello-world` pulled `hello-world:latest` and passed (`Hello from Docker!`). *Limitation:* daemon exited when runner job closed (`task-204`); start Docker Desktop from Windows UI before Phase 1A/1B |
| Git Repository | `main` (`https://github.com/Adityaaprakash/CommerceOS.git`), Phase 1D (`8818949`, CI Run `46293452632` `5/5` passed; `494f970`, CI Run `46296818119` `5/5` passed), Phase 2A integrated at `9a943a5` / `e95fce4` -> `853987e`; Phase 2B uncommitted locally pending review; `MAIN_PROTECTED=False`, `RULES_COUNT=0` |
| Backend / frontend code | **Phase 1A–2B implemented**: 12 Spring Modulith modules + ArchUnit `1.5.1` (`64/64` backend tests across 17 suites), `10/10` frontend Vitest tests across 6 suites, `shared.tenancy` TX binding (`TenantContextHolder`, `@RequiresTenantTransaction`, `TenantTransactionExecutor`), `tenancy` provisioning/domain verification/HMAC ingress/`/internal/domains/tls-eligible`, `identity` (`15` `/api/v1/auth/**` endpoints, tenant-scoped shopper RLS + `audit_logs`), `platformops` audit/tenant-aware outbox/bounded worker/plans catalog (`Starter`/`Growth`/`Pro`), Spotless/Checkstyle/OpenAPI codegen (`@hey-api/openapi-ts 0.99.0`), SHA-pinned `.github/workflows/ci.yml`, `gitleaks v8.30.1`, Trivy `v0.76.2`, CycloneDX SBOM (`141` backend Maven components), non-root `UID 1001` Alpine images |
| Local Infrastructure (`compose.yaml`) | **Phase 1B complete (`commerceos`)**: `postgres:16.15-alpine` (`sha256:aa6cb33cf4c19c765cefcf48d96176258800870a9a1e930ad126200f9d825139`, `127.0.0.1:5432`), `redis:7.4.12-alpine` (`sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe`, `127.0.0.1:6379` auth/128mb/`allkeys-lru`), `pgsty/silo:RELEASE.2026-11-12T00-00-00Z` (`sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329`, `GNU AGPLv3`, `127.0.0.1:9000/9001`, private `commerceos-quarantine` & `commerceos-media`; separate from pending prod S3 vendor `R-07`), optional `media-scan` `clamav/clamav:1.5.5-debian13-slim` (`sha256:85f35b3eee903dbd96c5ca250c5aa13d230d97987c0f876f7d46f001f9414239`, verified & intentionally stopped: `OOMKilled=false`, `ExitCode=137`) |
| Database / migrations | PostgreSQL role separation (`commerceos_admin`, `migration_owner`, `app_runtime`, `NOLOGIN rls_lookup_owner`) + Flyway `V001`–`V008`: `audit_logs`/`platform_audit_logs`, `outbox_events`/`platform_outbox_events`, `10` identity tables, `tenants`, `reserved_subdomains` (with canonical reserved slugs), `tenant_domains`, `tenant_settings`, `onboarding_states`, `platform_idempotency_records`, `plans` & `entitlements` seed (`Starter`/`Growth`/`Pro`), `tenants(id)` FKs & `FORCE ROW LEVEL SECURITY` on all 7 tenant-scoped tables, and `SECURITY DEFINER resolve_verified_domain(text)` owned by `rls_lookup_owner` |
| Unexecuted / Open Gates | Optional GitHub `main` branch protection rules, merchant interviews (`R-02`), India CA/legal GST/DPDP review (`R-05`), Razorpay/Shiprocket approvals (`R-03`/`R-04`), prod infra/KMS & email/S3 adapters (`R-07`/`7D`), fixed RBAC/`memberships`/`staff_invitations`/`X-Tenant-Id` workspace switching/`support_grants` (`2C`), formal adversarial multi-tenant isolation gate (`2D`), auth UI & browser WCAG `3.3.8`/axe checks (`8F`/`8G`/`9A`/`10F`/`11D`), subscription runtime enforcement (`10D`/`10E`), and business tables (`3A–7E`) remain **NOT COMPLETED** |

## 2. Approved Architecture Baseline (`ADR-001` – `ADR-016`)
- **Backend (`ADR-001`, `ADR-008`, `ADR-014`):** Modular monolith with **11 cohesive modules + `shared`** (`identity`, `tenancy`, `catalog`, `inventory`, `customers`, `orders`, `payments`, `fulfilment`, `checkout`, `storefront`, `platformops`), Java 21 LTS, explicit Java mappers (no MapStruct/Lombok), Spring Boot `4.2.0` (`Spring Modulith 2.2.0`, `springdoc-openapi 3.2.1`, `Flyway 12.11.0`, `Hibernate 7.4.15.Final`, `Jackson 3.1.8`) verified in Phase 1A (`3.5.x` fallback only via ADR if future external SDKs prove incompatible), and production `/actuator/**` ingress restricted to internal network (`show-details: never` in base config).
- **Security & Isolation (`ADR-002`, `ADR-003`, `ADR-007`):** Shared PostgreSQL + `FORCE RLS`, non-`BYPASSRLS` `app_runtime`, `SECURITY DEFINER` pre-tenant lookups (`SET search_path`), active-TX fail-closed `set_config`, separated `shopper_identities` / `merchant_users` / `platform_users`, fixed `SystemRole` + `extra_permissions`, ClamAV + MinIO/S3 (`ADR-013`).
- **Frontend (`ADR-004`, `ADR-016`):** **3 apps** (`apps/storefront` Next.js, `apps/merchant-dashboard` Vite, `apps/platform-admin` Vite) + **3 packages** (`ui`, `api-client`, `validation`), `Path=/` SSR cookies, HMAC `X-Internal-Tenant-Host`, `X-Tenant-Id` workspace header, `#85858E` `border-strong`.
- **Commerce & Release (`ADR-005`, `ADR-006`, `ADR-009`–`012`, `ADR-015`):** Merchant-owned Razorpay accounts (no pooled funds/Route), sorted `FOR UPDATE` stock+patch locking, `INITIATING` lease, audited late-capture coupon overage, dispatch-based GST invoicing (provisional), permanent subdomain reservation, Assisted Pilot (`10P`) vs Commercial v1 (`11E`) release gates.

## 3. Environment Limitations (Observed `2026-11-29`)
1. **Parent IDE Process Env Cache:** Although `User JAVA_HOME` (`C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot`), `User PATH`, and Adoptium's `Machine PATH` resolve **Java `21.0.13.1`** in fresh Windows registry-loaded shells, an **already-running IDE session** started before JDK 21 installation continues inheriting `JDK 17`/`JDK 25` until the IDE/terminal host is restarted (or until activating JDK 21 in-session).
2. **Docker Desktop Persistence Under Command Runner:** Starting Docker Desktop inside an ephemeral sub-shell succeeds (`hello-world` passed), but the runner job object shuts down child GUI processes upon command completion. Docker Desktop must be launched from the Windows Start Menu / Desktop before Phase 1A/1B Compose & Testcontainers runs.
3. **Existing Host Containers & VM Memory:** Docker runs an unrelated container (`ranga-postgres` on `5433`) and holds exited containers for `worldcup`, `spotify-youtube-migrator`, `distributedreal-timecollaborationplatform`, and `docker`—do not modify them. CommerceOS defaults cleanly to loopback ports `5432`/`6379`/`9000`/`9001` (`127.0.0.1`), all overridable via `.env`. Total Docker Desktop VM memory is `3583 MB`; optional `clamav` (`--profile media-scan`) consumes ~`987 MiB` RSS and is left stopped after verification while core `postgres`/`redis`/`minio` run.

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

## 5. GitHub Checkpoints, Future Git Workflow & Phase 2A Prerequisites
**Phase 0 Baseline Commit:** Verified at `8041256` on `origin/main`.
**Phase 1A Checkpoint Commit:** Verified at `1b06d9b` (`1b06d9be120a11c9793422a8fc51b0af41b91cb8`) on `origin/main`.
**Phase 1B Checkpoint Commit:** Verified at `c674b5b` (`c674b5b1eb0e655a0aed329370e0a45224d2fbef`) on `origin/main`.
**Phase 1C Checkpoint Commit:** Verified at `138c45c` (`138c45cf67135534bae4475c98342411e92a0d55`) on `origin/main` (`feat: implement phase 1c shared kernel and transactional outbox`).
**Phase 1D Engineering Checkpoints:** `9de250c` (`9de250c386c7c6bf49db59fc7fc9de8b3489cfbe`, Run `46292740686`: 4/5 passed, security job failed on redundant `mvnw` SBOM generation) -> fixed cleanly in `8818949` (`8818949d9c6df4f9b6fa20ac9b9f89090a5fbd47`, Run `46293452632`: **5/5 jobs passed**, 2 SBOM artifacts uploaded).
**Branch Protection Status:** Public repository; `MAIN_PROTECTED=False` and `RULES_COUNT=0` (pending optional manual owner setup if PR gating is later desired; do not bypass if enabled).
**Owner-Approved Direct Git Workflow:**
The repository owner has explicitly selected direct `main` integration rather than mandatory pull requests. Under this workflow, automated remote GitHub Actions CI runs **after** code reaches `main` rather than before integration, while preserving all automated local and CI quality/security gates:
1. Synchronize local `main` (`git switch main && git pull --ff-only origin main`).
2. Implement one approved subphase.
3. Perform targeted implementation and security review.
4. Run all local quality, contract, and security gates.
5. Commit changes (`Conventional Commits`).
6. Push directly to `main` (`git push origin main`).
7. Verify all five remote GitHub Actions CI checks complete `success`.
8. Proceed to the next subphase only after remote CI passes.
**Phase 2B Prerequisites:** Confirm Phase 2A commit (`9a943a5` / `e95fce4`) passes all five remote CI jobs on `main`, then implement Phase `2B` (`tenants`, `tenant_domains`, `shopper_*` FKs & `FORCE RLS`, `SECURITY DEFINER` lookups) directly on synchronized `main` under the workflow above.

## 6. Phase Status Tracker
| Range | Status |
|---|---|
| Phase 0 (`0A–0C`, Audit, Closure & Env Setup) | **Complete & Pushed (`8041256`)** |
| Phase `1A` (Monorepo & Application Foundation) | **Complete & Pushed (`1b06d9b`)** |
| Phase `1B` (Infra, DB Roles & Flyway) | **Complete & Pushed (`c674b5b`)** |
| `1C` (Shared Kernel, DAG & Outbox/Audit/Email SPI) | **Complete & Pushed (`138c45c`)** |
| `1D` (CI/CD, OpenAPI Client Codegen & Security Gates) | **Engineering Complete & CI Passed (`8818949` / Run `46293452632`; Manual Branch Protection Pending)** |
| `2A` (Identity Pools, Auth, Sessions, MFA & CSRF) | **Complete & Pushed (`853987e`)** |
| `2B` (Multi-Tenancy, Trusted Host Resolution, `FORCE RLS` & Plans Seed) | **Implemented, Security-Reviewed & Locally Verified** (`V005`–`V008`, `FORCE RLS`, `resolve_verified_domain`, HMAC ingress, `Starter`/`Growth`/`Pro` seed; `64/64` backend + `10/10` frontend tests) |
| `2C–2D` (Fixed RBAC, `support_grants` & Adversarial Isolation Gate) | Next (`memberships`, `staff_invitations`, `X-Tenant-Id` workspace switcher, `support_grants`, and cross-tenant isolation gate `2D`) |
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

```text
Date: 2026-11-29
Phase / feature IDs: Phase 1B — Infrastructure, Database Roles & Flyway
Branch / commit / PR: main (built atop Phase 1A commit 1b06d9be120a11c9793422a8fc51b0af41b91cb8; commit: "feat: implement phase 1b infrastructure and database foundation")
Status: COMPLETE (Verified & Checkpointed on main)
Implemented:
  - compose.yaml (Compose project `commerceos`, isolated bridge `commerceos_net`, named volumes `commerceos_pg_data`, `commerceos_redis_data`, `commerceos_minio_data`, `commerceos_clamav_data`).
  - Services (digest-pinned): `postgres:16.15-alpine@sha256:aa6cb33cf4c19c765cefcf48d96176258800870a9a1e930ad126200f9d825139` (`127.0.0.1:5432`, UTC, bootstrap script `infrastructure/docker/postgres/01-init-roles.sh`), `redis:7.4.12-alpine@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe` (`127.0.0.1:6379`, authenticated disposable cache `128mb`/`allkeys-lru`), `pgsty/silo:RELEASE.2026-11-12T00-00-00Z@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329` (`GNU AGPLv3`, `127.0.0.1:9000/9001`, idempotent private buckets `commerceos-quarantine` & `commerceos-media`, `anonymous = none`), optional `media-scan` profile `clamav/clamav:1.5.5-debian13-slim@sha256:85f35b3eee903dbd96c5ca250c5aa13d230d97987c0f876f7d46f001f9414239` (internal `commerceos_net` `3310/tcp` only).
  - Tracked `.env.example` placeholder template (real `.env` excluded in `.gitignore`, checked via `git check-ignore`).
  - PostgreSQL roles separated: bootstrap admin `commerceos_admin`, `migration_owner` (`NOSUPERUSER`, `NOBYPASSRLS`, schema `public` & `flyway_schema_history` owner, `NOINHERIT` member of `rls_lookup_owner`), `app_runtime` (`NOSUPERUSER`, `NOBYPASSRLS`, `NOINHERIT`, DML-only runtime role), `NOLOGIN rls_lookup_owner`. `PUBLIC` privileges locked on database, schema `public`, functions, and types (`pg_default_acl`).
  - Flyway `apps/backend/src/main/resources/db/migration/V001__foundation.sql` (default-privilege locks for `migration_owner` and `rls_lookup_owner`, zero premature business tables).
  - Spring Boot config updated (`application.yml` fail-closed without credentials + `flyway.enabled: false` default + UTC JDBC/Hibernate; `application-local.yml` imports root `.env` and uses separated `migration_owner` Flyway / `app_runtime` runtime datasource).
  - Extended Testcontainers integration tests (`CommerceOsApplicationTests`, `FailClosedStartupTest`, `PostgresRolesAndFlywayIntegrationTest`).
Commands actually executed:
  - apps/backend\.\mvnw.cmd clean verify -> BUILD SUCCESS, Tests run: 7, Failures: 0, Errors: 0, Skipped: 0 (bootstrapped PG 16.15 via 01-init-roles.sh, V001 clean + repeat migrate 0 duplicate migrations, pg_roles & pg_default_acl assertions, NOLOGIN failure, app_runtime negative DDL/Flyway/SET ROLE checks, disposable fixture + SECURITY DEFINER probe, fail-closed prod test)
  - docker compose up -d --wait -> exit 0 (`commerceos-postgres`, `commerceos-redis`, `commerceos-minio` healthy)
  - java -jar apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar --spring.profiles.active=local (2 runs) -> Flyway V001 applied Run #1, up-to-date Run #2, `/actuator/health` 200 without details, `/api/v1/unimplemented` 403
  - Compose smoke & persistence checks -> PG role denial + restart persistence passed; Redis auth + maxmemory/allkeys-lru + SET/GET/DEL passed; MinIO private buckets + HTTP 403 anonymous GET/PUT + console 200 + restart persistence passed; ClamAV `--profile media-scan` healthy (~987 MiB RSS, 168M signatures, `clamdscan --stream` clean OK & EICAR FOUND), stopped cleanly (`OOMKilled=false`, intentional stop `ExitCode=137`)
  - pnpm install --frozen-lockfile && pnpm format:check && pnpm peers check && pnpm typecheck && pnpm lint && pnpm test && pnpm build -> all exit 0
Decisions / ADRs:
  - Updated ADR-002 verification status (NOINHERIT `rls_lookup_owner` membership on `migration_owner`, global `pg_default_acl` overrides, and strict `SET search_path`/`REVOKE PUBLIC`/`GRANT app_runtime` requirements for future Phase 2B lookup functions).
  - Updated ADR-013 verification status (`pgsty/silo:RELEASE.2026-11-12T00-00-00Z` GNU AGPLv3 verified local replacement distinct from pending production Indian S3 vendor `R-07`, plus internal-only ClamAV host-vs-Compose connectivity policy).
Unresolved risks / blockers: Open commercial/legal/infra/security gates R-01..R-05, R-07..R-10 remain pending future phases; tenant RLS enforcement & 90 business tables belong to Phases 1C–7E.
Next phase and prerequisites: Verify pushed Phase 1B checkpoint commit on origin/main -> begin Phase 1C (shared kernel, 11-module DAG, outbox/audit/email SPI).
```

```text
Date: 2026-11-29
Phase / feature IDs: Phase 1C — Shared Kernel, Module DAG, Audit & Transactional Outbox
Branch / commit / PR: main (built atop Phase 1B commit c674b5b1eb0e655a0aed329370e0a45224d2fbef; commit: "feat: implement phase 1c shared kernel and transactional outbox")
Status: COMPLETE (Verified & Checkpointed on main)
Implemented:
  - Enforced 12 Spring Modulith @ApplicationModule descriptors (shared + 11 acyclic business modules: identity, tenancy, catalog, inventory, customers, orders, payments, fulfilment, checkout, storefront, platformops) with explicit @NamedInterface exports in shared (`money`, `error`, `audit`, `entitlement`, `outbox`, `notification`, `storage`) and ArchUnit 1.5.1 verification (cycle freedom, shared isolation, shared.internal encapsulation, web/repository boundary).
  - Implemented `Money` immutable minor-unit value object (`long` integer paise, INR-only in v1 per BR-MONEY-01 rejecting unsupported/differently scaled ISO currencies, checked `Math.*Exact`, controlled `BigDecimal` `HALF_UP` conversion, explicit negative delta support vs `requireNonNegative`), UTC `Clock` injection (`ClockConfig`), and RFC 9457 `GlobalProblemExceptionHandler` + fail-closed `SecurityConfig` (`shared.internal.web`, suppressing stack traces/SQL/secrets).
  - Configured fail-closed execution mode separation via `ExecutionProfileGuard` (`BeanFactoryPostProcessor`, `Ordered.HIGHEST_PRECEDENCE`), `application-api.yml`, `application-worker.yml`, `application-local.yml`, and `application-test.yml`, ensuring OpenAPI (`/v3/api-docs`) remains disabled by default outside opt-in `local` usage and `worker` boots headless without Tomcat or servlet security.
  - Added Flyway `V002__shared_audit_outbox.sql` creating `audit_logs`, `platform_audit_logs` (append-only `SELECT`/`INSERT` for `app_runtime`), `outbox_events`, and `platform_outbox_events` (`SELECT`/`INSERT`/`UPDATE` for `app_runtime`) with `PUBLIC` revoked, `tenant_id NOT NULL` prepared for Phase 2B `tenants` FK + `FORCE ROW LEVEL SECURITY`, and zero `event_publication` table.
  - Implemented `platformops.internal.*` adapters: `JdbcAuditRecorder`, word-token/regex defense-in-depth `SafeMetadataSanitizer` preserving legitimate commerce delivery keys while requiring restricted caller contracts, `TransactionalOutboxPublisher` (`Propagation.MANDATORY`), `OutboxCoordinator` (at-least-once `FOR UPDATE SKIP LOCKED` atomic claims, `claim_token` DB lease fencing, lock-free handler execution, expired lease recovery, bounded exponential retry backoff, dead-letter transitions — requiring idempotent consumers & provider reconciliation in Phases 6C/7B/7D), `WorkerOutboxScheduler` (`@Profile("worker")`, strictly restricted to `OutboxScope.PLATFORM` until Phase 2B tenant RLS contexts), `FailClosedEntitlementChecker` (`2B` seed / `10D` billing / `10E` enforcement), `OutboxNotificationPublisher`, and non-prod `LoggingEmailProviderAdapter` (`local & !prod`, `test & !prod`, `delivered = false`).
  - Added comprehensive verification suites: `ModuleArchitectureTests`, `MoneyAndClockTests`, `ProblemDetailWebTests`, `ExecutionProfileAndSpiTests`, `AuditAndOutboxIntegrationTest`, plus updates to `CommerceOsApplicationTests` and `PostgresRolesAndFlywayIntegrationTest` (V001->V002 upgrade & role/privilege denial).
Commands actually executed:
  - docker compose config --quiet && docker compose ps -> exit 0 (`commerceos-postgres`, `commerceos-redis`, `commerceos-minio` healthy)
  - apps/backend\.\mvnw.cmd clean verify -> BUILD SUCCESS, Tests run: 27, Failures: 0, Errors: 0, Skipped: 0 (8 test suites)
  - apps/backend\.\mvnw.cmd dependency:tree -> exit 0 (Modulith 2.2.0 + ArchUnit 1.5.1 + Springdoc 3.2.1; zero modulith-events/Kafka/AMQP starters)
  - java -jar apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar --spring.profiles.active=local -> V002 applied onto live Compose DB, /actuator/health UP; --spring.profiles.active=worker -> headless startup succeeded; `event_publication` table count = 0
  - pnpm install --frozen-lockfile && pnpm format:check && pnpm peers check && pnpm typecheck && pnpm lint && pnpm test && pnpm build -> all exit 0 (6 workspace packages, 8 Vitest tests passed)
  - Isolated clean-environment verification (160 staged repo files without .env/node_modules/target/.next, disposable CSPRNG .env removed afterward): `docker compose config --quiet`, `pnpm install --frozen-lockfile`, `peers check`, `format:check`, `typecheck`, `lint`, `test` (8/8), `build`, and `.\mvnw.cmd clean verify` (27/27) -> all exit 0
Decisions / ADRs:
  - Explicitly restricted `Money` to `INR` in v1 (`BR-MONEY-01`) so differently scaled ISO currencies (e.g. `JPY`, `KWD`, `USD`) fail loudly rather than silently scaling by `10^2`.
  - Scoped `WorkerOutboxScheduler` strictly to `OutboxScope.PLATFORM` in Phase 1C; `outbox_events` auto-polling and PostgreSQL `FORCE ROW LEVEL SECURITY` / `tenants` FKs await Phase 2B `TenantTransactionContext`.
  - Documented explicitly that `claim_token` fencing protects DB state transitions under at-least-once delivery semantics rather than guaranteeing exactly-once external side effects.
Unresolved risks / blockers: Open commercial/legal/infra/security gates R-01..R-05, R-07..R-10 remain pending; full tenant RLS isolation (`2B–2D`), Phase 1D CI/OpenAPI codegen, Phase 2A Auth/MFA, billing/entitlements (`10D`/`10E`), production email/S3 adapters (`R-07`), and business tables (`3A–7E`) remain unimplemented.
Next phase and prerequisites: Verify pushed Phase 1C checkpoint commit on origin/main -> begin Phase 1D (CI/CD pipeline, Spotless/Checkstyle/gitleaks/Trivy gates, and OpenAPI client generation).
```

### Phase 1D — CI/CD Pipelines & Automated Quality Gates (Engineering Complete & Remote CI Passed; Manual Branch Protection Pending)
- **Backend formatting, static analysis, tests & SBOM (`apps/backend`):**
  - Spotless `3.12.0` (`palantir-java-format:2.103.0`, UNIX LF) + Checkstyle `14.4.0` (`maven-checkstyle-plugin:3.6.0`, no Lombok/MapStruct/`System.out|err`, `CyclomaticComplexity <= 12`, `NestedIfDepth <= 3`, `LineLength <= 120`) + `cyclonedx-maven-plugin:2.9.3` (execution `<id>default</id>` overridden cleanly to schema `1.5` JSON -> `target/bom.json`).
  - Refactored `ExecutionProfileGuard` complexity and cleaned test/logging fixtures; `.\mvnw.cmd -B -ntp clean verify` passed **`28/28` tests across 9 suites** with `0` Checkstyle violations and Spotless clean.
- **OpenAPI schema & TypeScript codegen (`packages/api-client`, `scripts/openapi.mjs`):**
  - Exported deterministic OpenAPI schema (`OpenApiContractSyncTest` + `OpenApiConfig` server `/` + `springdoc.writer-with-order-by-keys: true` + `show-actuator: false`) and generated `packages/api-client` using `@hey-api/openapi-ts@0.99.0` (peer-compatible with `typescript@6.0.3`, enforced via `pnpm openapi:generate` and SHA256 drift gate `pnpm openapi:check`); workspace passed `pnpm install --frozen-lockfile`, `pnpm peers check`, `pnpm format:check`, `pnpm typecheck`, `pnpm lint`, **`8/8` frontend Vitest tests across 6 suites**, `pnpm build`, and `pnpm audit --audit-level=high`.
- **Workspace & supply-chain remediation (`pnpm-workspace.yaml`, `pnpm-lock.yaml`):**
  - Pinned `"js-yaml@^4.0.0": "4.3.2"` under `overrides` and `minimumReleaseAgeExclude: [lucide-react@1.83.0, js-yaml@4.3.2]` in `pnpm-workspace.yaml` to remediate `GHSA-52cp-r559-cp3m`, `GHSA-5p4m-2wfm-xmqj`, and `GHSA-2883-xcg3-v3hh` (`pnpm audit --audit-level=high` clean).
- **CI workflow, secret hygiene, hardened containers & negative controls:**
  - Added `.github/workflows/ci.yml` (`ubuntu-24.04`, `permissions: contents: read`, SHA-pinned actions: `checkout@3d3c42...`, `setup-java@d1374f...`, `setup-node@949feb...`, `pnpm/action-setup@73e469...`, `upload-artifact@cf430e...`, `download-artifact@900082...` v8.0.2, `setup-buildx-action@f87e59...`, `trivy-action@ed142f...` v0.76.2; SHA256-verified `actionlint v1.7.12` and `gitleaks v8.30.1`).
  - Hardened `infrastructure/docker/backend.Dockerfile` (`DS-0013` non-empty `WORKDIR`, `apk upgrade --no-cache`, `UID 1001`) and `infrastructure/docker/storefront.Dockerfile` (`apk upgrade --no-cache`, unused runtime `npm`/`corepack`/`yarn` CLI removal, `UID 1001`); Trivy config/fs/SBOM/image scans passed with `0` detected CVEs and `0` misconfigurations (**note:** zero detected vulnerabilities do not constitute a guarantee that the software is vulnerability-free).
  - Local CycloneDX SBOMs verified across `sbom-backend-maven.cdx.json` (118 components, v1.5), `sbom-frontend-pnpm.cdx.json` (153 components, v1.7), `sbom-backend-image.cdx.json` (178 components, v1.7), and `sbom-storefront-image.cdx.json` (39 components, v1.7), with `0` secret leaks.
  - Added `.gitleaks.toml`, `.gitleaksignore` (strictly 2 Phase 1C synthetic test-fixture line fingerprints from `138c45cf`), and `docs/security/vulnerability-policy.md`.
  - **Negative controls (6/6 verified fail-closed):** Spotless violation (`exit 1`), Checkstyle violation (`exit 1`), ESLint violation (`exit 1`), TypeScript compilation violation (`exit 2`), OpenAPI contract drift (`exit 1`), and Gitleaks synthetic secret detection (`exit 1` verified cleanly in follow-up and isolated re-check after the initial combined script's synthetic string returned `0`); all temporary probes cleaned up.
- **Remote CI Verification & Branch Protection:**
  - Initial commit `9de250c386c7c6bf49db59fc7fc9de8b3489cfbe` triggered Run `46292740686` (`4/5` passed; `SCA, SBOM & Container Security` failed Step 8 when re-running `./mvnw -B -ntp cyclonedx:makeAggregateBom`).
  - Targeted fix commit `8818949d9c6df4f9b6fa20ac9b9f89090a5fbd47` updated `security-supply-chain` to depend on `backend` and download `sbom-backend-maven`; GitHub Actions Run **`46293452632`** (`https://github.com/Adityaaprakash/CommerceOS/actions/runs/46293452632`) completed **`success`** across **all 5 jobs**: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `Frontend Quality, Types, Tests & Build`, `OpenAPI Contract & Client Drift`, and `SCA, SBOM & Container Security`, uploading artifacts `sbom-backend-maven` (`61,487` bytes) and `commerceos-cyclonedx-sboms` (`90,483` bytes).
  - Repository `main` branch protection remains **disabled** (`MAIN_PROTECTED=False`, `RULES_COUNT=0`), pending manual owner configuration in GitHub Settings.
- **Unresolved risks / open gates:** Manual `main` branch protection setup; commercial/legal/infra gates `R-01..R-05`, `R-07..R-10`; Phase `2A` identity/auth/MFA; runtime tenant `FORCE RLS` & adversarial isolation (`2B–2D`); business tables (`3A–7E`); billing/entitlements (`10D–10E`).

### Phase 2A — Identity Pools, Authentication, Sessions, MFA & CSRF (Integrated into `main`; Remote CI Pending Push)
- **Integration checkpoint:** Feature commit `9a943a54bbf546e0d2d1268d2fbfe0e0f6a4fa95` (`feature/phase-2a-identity-authentication`) merged cleanly (`--no-ff`) into `main` at `e95fce4` atop verified Phase 1 closure `494f9702f91947cfabedde3997dfa826c6e2b96a`; `50/50` backend tests across 13 suites, `10/10` frontend Vitest tests across 6 suites, full clean-env verification (`211` files), Spotless, Checkstyle (`0` violations), OpenAPI drift check, Gitleaks (`0` leaks), and Trivy SBOM (`0` HIGH/CRITICAL) passed locally prior to push.
- **Database Migrations (`V003__identity_auth.sql` + `V004__remove_platform_verification_tokens.sql`):**
  - Strictly isolated identity tables matching `DATABASE_DESIGN.md` (`10` tables total): **Shopper** (`shopper_identities`, `shopper_sessions`, `shopper_verification_tokens`), **Merchant** (`merchant_users`, `merchant_sessions`, `merchant_verification_tokens`, `merchant_mfa_factors`), and **Platform** (`platform_users`, `platform_sessions`, `platform_mfa_factors`), with normalized-email `CHECK` constraints, partial unique indexes, `PUBLIC` revoked, and `GRANT SELECT, INSERT, UPDATE TO app_runtime` only (`V004` drops unused `platform_verification_tokens` without modifying `V003`).
  - Platform operator self-service registration, email verification, and email password reset fail closed (`403 FORBIDDEN` + audited `PLATFORM_PASSWORD_RESET_DENIED`); platform recovery is restricted to break-glass administrative/ops procedures (`DATABASE_DESIGN.md`).
  - **Deferred to Phase 2B (Tenancy & RLS):** `shopper_*` foreign keys to `tenants(id)`, `FORCE ROW LEVEL SECURITY` policies, `TrustedTenantContextPort` domain/tenant resolution (`403 TENANCY_NOT_RESOLVED` fail-closed in `prod` meantime), tenant-scoped `audit_logs` writes via `TenantTransactionContext` (`SHOPPER` auth audit events log coarse redacted entries to `platform_audit_logs` only until `2B`), and tenant-scoped outbox worker polling.
- **Shared Security SPI & Error Mapping (`shared.security`, `shared.error`, `shared.internal.web`):**
  - Exported `@NamedInterface("security")` (`AuthAudience`, `AuthSessionState`, `AuthenticatedActor`, `StepUpVerifier`, `ResolvedTenantContext`, `TrustedTenantContextPort`, `SecurityChainContribution`) so `identity` and future modules consume auth/tenant context without circular module dependencies.
  - Extended `ApiErrorCode` (`RATE_LIMIT_EXCEEDED` `429` with `Retry-After`, `ORIGIN_REJECTED` `403`, `CSRF_INVALID` `403`, `AUDIENCE_MISMATCH` `403`, `TENANCY_NOT_RESOLVED` `403`, `MFA_ENROLL_REQUIRED` `403`, `MFA_VERIFICATION_REQUIRED` `403`, `MFA_STEP_UP_REQUIRED` `403`, `AUTH_INFRASTRUCTURE_UNAVAILABLE` `503`, `INVALID_OR_EXPIRED_TOKEN` `400`, `CONFLICT` `409`), enabled Jackson `fail-on-unknown-properties: true`, and plugged `IdentitySecurityConfigurer` into `SecurityConfig` cleanly via `SecurityChainContribution` (without exposing `IdentityAuthFilter` as a separate servlet-container filter bean).
- **Audience Isolation, Session Lifecycle & CSRF/CORS:**
  - `AudienceResolver` + `IdentityAuthFilter` (ordered before `CorsFilter` for `/api/v1/auth/**` non-`OPTIONS` requests so missing/`null`/unallowlisted origins return structured RFC 9457 `ORIGIN_REJECTED` `ProblemDetail` + audit events) and fail-closed `ObjectProvider<TrustedTenantContextPort>`.
  - Isolated HttpOnly cookies (`__Host-cos_shopper`, `__Host-cos_merchant`, `__Host-cos_platform` when `commerceos.auth.cookie.secure=true`, falling back to `cos_*` only when `secure=false` explicitly for HTTP `localhost`; `HttpOnly`, `SameSite=Lax`, `Path=/`, duplicate cookie rejection).
  - Session idle/absolute timeouts and rotation per `SECURITY_ARCHITECTURE.md`: `SHOPPER` (`24h` idle / `30d` abs), `MERCHANT` (`30m` idle / `12h` abs), `PLATFORM` (`15m` idle / `8h` abs); login, MFA confirm/verify, and recovery rotate 256-bit SHA-256-hashed session tokens; `MfaService` locks the identity row (`FOR UPDATE`) to serialize against concurrent password resets; pre-auth and post-auth HMAC-SHA256 CSRF synchronizer tokens (`X-CSRF-Token`) invalidate automatically on session rotation or state changes.
- **Cryptography, MFA & Abuse Controls:**
  - Argon2id (`BouncyCastle` `19456 KiB`, `iterations=2`, `parallelism=1`) with equivalent dummy verification work on missing accounts and `upgradeEncoding` support.
  - RFC 6238 6-digit TOTP (`java-otp:1.0.0`) with AES-256-GCM secret encryption (`AAD = audience:userId:factorId`; production KMS/envelope integration deferred to infra gate `R-07`), atomic `last_verified_step` single-use replay prevention, `MFA_ENROLL_REQUIRED` / `MFA_CHALLENGE` states, `10m` step-up (`StepUpVerifier`), and 8 single-use hashed recovery codes (`RecoveryCodeEntry`).
  - Atomic Redis Lua rate limiter (`INCR + PEXPIRE` with SHA-256 hashed dimension keys and `RemoteAddr` default) protecting login, registration, verification resend, reset request & completion (`PASSWORD_RESET_COMPLETE` prior to Argon2id), and MFA attempts; fails closed with `503 AUTH_INFRASTRUCTURE_UNAVAILABLE` (`FAIL_CLOSED` default).
  - Single-use email verification and password reset tokens (SHA-256 hashed, `FOR UPDATE` + `credential_version` optimistic fence revoking all sessions while preserving active MFA factors); `DefaultAuthEmailDeliveryAdapter` keeps plaintext tokens out of `platform_outbox_events` and fails closed in `prod` if `EmailProviderPort` is absent or returns `delivered=false` (production transactional email templates and async outbox/DLQ workers belong to Phase `7D` / `R-07`).
- **OpenAPI & `@commerceos/api-client`:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*` covering all 15 `/api/v1/auth/**` endpoints and re-exported typed auth contracts + credentialed `X-CSRF-Token` fetch helper.
- **Deferred Phase Dependencies (`DEVELOPMENT_ROADMAP.md`):**
  - `Phase 2C`: Fixed-role RBAC (`memberships`, `SystemRole` + `extra_permissions`), `staff_invitations`, `X-Tenant-Id` workspace switching, `support_grants`, and role-based mandatory MFA enforcement.
  - `Phase 7D` & `R-07`: Production email vendor adapter, async outbox notification templates, and external KMS/HSM key management.
  - `Phases 8F`, `8G`, `9A`, `10F`, `11D`: Storefront (`/auth/*`), Merchant Dashboard (shell + MFA enroll/step-up), and Platform Admin UI auth flows plus browser-level WCAG 2.2 AA / SC `3.3.8` axe & keyboard/AT verification (no browser accessibility testing has occurred yet).

### Phase 2B — Multi-Tenancy, Trusted Host Resolution, PostgreSQL `FORCE RLS` & Plans Seed (Implemented, Security-Reviewed & Locally Verified)
- **Database Migrations (`V005`–`V008`):**
  - `V005__tenancy_registry_domains.sql`: created `tenants` (`PROVISIONING|ACTIVE|RESTRICTED|SUSPENDED|ARCHIVED`, `storefront_published`, `timezone`, `INR`, `provision_key`), `reserved_subdomains` (29 seeded canonical platform reserved slugs + permanent archival retention), `tenant_domains` (`SUBDOMAIN|CUSTOM`, `PENDING|VERIFIED|DISCONNECTED`, `tls_status`, partial unique primary verified index), RLS-governed `tenant_settings` and `onboarding_states`, and `platform_idempotency_records`; revoked `PUBLIC` and granted non-destructive `SELECT/INSERT/UPDATE` only to `app_runtime`.
  - `V006__plans_entitlements_seed.sql`: created versioned `plans` & `entitlements` (`SELECT`-only for `app_runtime`) and idempotently seeded provisional `Starter` (`79900` paise), `Growth` (`149900` paise), and `Pro` (`299900` paise) plans with their 11 documented entitlement matrices (33 rows total, provisional pending commercial validation `R-02`); `FailClosedEntitlementChecker` stays fail-closed (`403 FORBIDDEN`) until Phase `10D`/`10E` subscriptions/usage counters.
  - `V007__tenant_fks_and_force_rls.sql`: attached `tenants(id)` foreign keys to `audit_logs`, `outbox_events`, `shopper_identities`, `shopper_sessions`, `shopper_verification_tokens` and enforced fail-closed `ENABLE` + `FORCE ROW LEVEL SECURITY` (`tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid`) across all 7 tenant-scoped tables (`tenant_settings`, `onboarding_states`, `shopper_identities`, `shopper_sessions`, `shopper_verification_tokens`, `audit_logs`, `outbox_events`).
  - `V008__rls_lookup_functions.sql`: created `public.resolve_verified_domain(p_host text)` owned by `NOLOGIN rls_lookup_owner` with `SECURITY DEFINER`, pinned `SET search_path = pg_catalog, public`, schema-qualified `public.tenants`/`public.tenant_domains`, `REVOKE ALL FROM PUBLIC`, and `GRANT EXECUTE TO app_runtime`.
- **Shared Transaction Binding (`shared.tenancy`, `shared.internal.tenancy`):**
  - Exported `@NamedInterface("tenancy")` (`TenantContext`, `TenantContextHolder`, `@RequiresTenantTransaction`, `TenantTransactionExecutor`, `TenantTransactionBinding` extending `TransactionSynchronization`) implemented by `JdbcTenantTransactionExecutor` & `TenantTransactionInterceptorConfig` (`@Role(ROLE_INFRASTRUCTURE)` + `ObjectProvider`), tracking active transaction tenant bindings inside Spring's transaction-suspended synchronization list so `REQUIRED`, `readOnly`, and `REQUIRES_NEW` (`IdentityAuditHelper` & `OutboxCoordinator`) reliably bind `set_config('app.tenant_id', :tenantId, true)` cleanly across single-connection and pooled HikariCP reuse. Note: transaction-local `app.tenant_id` GUC establishes application-level tenant isolation under `app_runtime`, not an independent cryptographic DB credential against arbitrary SQL by a compromised runtime DB principal.
- **Tenancy Domain, Ingress & Internal TLS Boundary (`com.commerceos.tenancy`):**
  - `HostnameNormalizer`, `SubdomainPolicy`, `TenantProvisioningService` (`provision_key` + `platform_idempotency_records` SHA-256 request hash check + dual audit, custom domain challenge/verification/promotion/disconnect without public self-service domain API, permanent archival subdomain reservation, `/internal/domains/tls-eligible` eligibility evaluation distinct from `storefront_published` & pre-active `tls_status`), and `TenantDirectory` (`@NamedInterface("application")`).
  - `TenantHostResolver` (`TrustedTenantContextPort`), `InternalHostSignatureVerifier` (HMAC-SHA256 `STOREFRONT_HOST\nMETHOD\nPATH\nTIMESTAMP\nHOST` with configurable `2m` TTL & `+30s` future skew providing short-lived freshness rather than single-use nonce replay protection; replay-sensitive routes rely on CSRF, one-time tokens, rate limits, and idempotency keys), `CidrMatcher`, `TenancyStartupValidator` (fail-closed `prod` checks), `TenancySecurityConfigurer` + `InternalTlsController` (`@Hidden` + `OpenApiConfig` `/internal/**` exclusion + cookie/token isolation), and `local`-only `DevDemoTenantSeeder` (`kitroom` & `loomcraft`).
- **Identity, Audit, Tenant Outbox & Plans Catalog Integration:**
  - Updated `IdentityAuthFilter`, `IdentitySecurityConfigurer`, `SessionService`, `AuthService`, and `IdentityAuditHelper` so `SHOPPER` requests run inside verified `TenantContext` + transaction-local `app.tenant_id` bindings and record isolated failure audits in `audit_logs` via `REQUIRES_NEW`; updated `JdbcAuditRecorder`, `TransactionalOutboxPublisher`, `OutboxCoordinator` (strictly at-least-once delivery with `claim_token` DB lease fencing), `WorkerOutboxScheduler` (cursor-paginated anti-starvation bounded tenant outbox polling), and added read-only `PlanCatalogService`.
- **Remaining Production Dependencies & Scope Boundaries:** Full custom-domain DNS verification lifecycle remains deferred to Phase `10C`; production transactional email templates/SMTP adapters & KMS envelope encryption remain deferred to Phase `7D`/`R-07`; formal adversarial cross-tenant isolation gate belongs to Phase `2D`; Next.js storefront/merchant/platform UIs and browser WCAG `3.3.8` checks belong to Phases `8F`/`8G`/`9A`/`10F`/`11D`; Phase `2C` prerequisites (synchronized `main` with remote CI `5/5` green on Phase 2B) lead into fixed-role `memberships`, `staff_invitations`, `X-Tenant-Id` workspace switching, and `support_grants`.

## 8. Release Evidence
No production release artifacts or deployments exist. Phases 0–1D (`8818949`, CI Run [`46293452632`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46293452632); `494f970`, CI Run [`46296818119`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46296818119)) and Phase 2A (`853987e`) are verified on `main`. Phase 2B delivers the multi-tenancy registry, trusted host/HMAC boundary, `FORCE ROW LEVEL SECURITY`, transaction-local `app.tenant_id` guard, tenant-scoped shopper auth/audit/outbox runtime integration, internal TLS oracle (`/internal/domains/tls-eligible`), and Starter/Growth/Pro plan catalog seed (`V005`–`V008`), verified locally (`64/64` backend tests across 17 suites, `10/10` frontend Vitest tests across 6 suites, OpenAPI check, packaged local JAR smoke test, Gitleaks `0` leaks, Trivy config/fs/SBOM `0` HIGH/CRITICAL, Docker `UID 1001` image build; fresh Trivy container image scan deferred to remote CI `SCA, SBOM & Container Security`) for direct Git integration to `main`. RBAC/memberships (`2C`), adversarial cross-tenant gate (`2D`), production email/KMS (`7D`/`R-07`), frontend UIs + browser WCAG 3.3.8 QA (`8F`/`8G`/`9A`/`10F`/`11D`), Assisted Pilot (`10P`), and Commercial v1 (`11E`) release gates remain open.
