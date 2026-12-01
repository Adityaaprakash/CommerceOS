# CommerceOS

CommerceOS is a white-label, multi-tenant e-commerce SaaS platform engineered as a reusable core product.
`Kitroom` is planned solely as the first reference storefront tenant; core packages, modules, and applications remain domain-neutral.

## Architecture Baseline

- **Backend (`apps/backend`)**: Domain-neutral modular monolith (`Spring Boot 4.2.0`, `Spring Modulith 2.2.0` + `ArchUnit 1.5.1`, `Java 21 LTS`) enforcing an acyclic 12-module DAG (`shared` kernel + `identity`, `tenancy`, `catalog`, `inventory`, `customers`, `orders`, `payments`, `fulfilment`, `checkout`, `storefront`, `platformops`), `Money` integer minor-unit math, UTC `Clock`, RFC 9457 redacted `ProblemDetail`, fail-closed `ExecutionProfileGuard` (`api`, `worker`, `local`, `test`), stateless Spring Security (`/actuator/health` & `/actuator/health/**` permitted without details; `/internal/domains/tls-eligible` gated behind internal token/CIDR controls & excluded from OpenAPI), `open-in-view: false`, `ddl-auto: validate`, `spring.flyway.enabled` disabled by default, PostgreSQL `FORCE ROW LEVEL SECURITY` bound per transaction via `TenantTransactionExecutor` (`set_config('app.tenant_id', ..., true)`), `SECURITY DEFINER` `resolve_verified_domain` (`rls_lookup_owner`), HMAC-signed `X-Internal-Tenant-Host` boundary (`TenantHostResolver`), append-only `audit_logs` / `platform_audit_logs` (`JdbcAuditRecorder`), and `FOR UPDATE SKIP LOCKED` transactional outbox (`TransactionalOutboxPublisher`, `OutboxCoordinator`, `WorkerOutboxScheduler` for `OutboxScope.PLATFORM` and bounded cursor-paginated `OutboxScope.TENANT`). `springdoc-openapi` (`3.2.1`) is disabled outside opt-in `local` usage.
- **Local Infrastructure (`compose.yaml`, project `commerceos`)**:
  - **PostgreSQL (`postgres:16.15-alpine`)**: Loopback `127.0.0.1:5432`, UTC timezone, separated bootstrap administrator (`commerceos_admin`), `migration_owner` (`NOSUPERUSER`, `NOBYPASSRLS`, schema `public` & Flyway owner), `app_runtime` (`NOSUPERUSER`, `NOBYPASSRLS`, `NOINHERIT`, DML-only runtime role), and `NOLOGIN rls_lookup_owner` (prepared for Phase 2B `SECURITY DEFINER` lookups).
  - **Redis (`redis:7.4.12-alpine`)**: Loopback `127.0.0.1:6379`, authenticated via `REDISCLI_AUTH`, disposable cache (`128mb` cap, `allkeys-lru` eviction, RDB/AOF disabled).
  - **MinIO-Compatible Storage (`pgsty/silo:RELEASE.2026-11-12T00-00-00Z`, `GNU AGPLv3`)**: Pigsty/PGSTY-maintained open-source MinIO-compatible server (`sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329`), selected solely for local development/CI after upstream `minio/minio` Docker Hub/Quay images were archived/auth-gated in late 2025; loopback API (`127.0.0.1:9000`) & Web Console (`127.0.0.1:9001`), idempotent provisioning of private-by-default `commerceos-quarantine` and `commerceos-media` buckets (`anonymous = none`). Separate production Indian-region managed S3 vendor selection/approval remains pending (`R-07`).
  - **ClamAV (`clamav/clamav:1.5.5-debian13-slim`, optional profile `media-scan`)**: Internal Compose network only (`clamav:3310` on `commerceos_net`, never exposed to host ports), persistent `commerceos_clamav_data` signature volume (`daily.cld`, `main.cvd`, `bytecode.cvd`, updated via `freshclam`), ~1–1.5 GB RAM footprint (`mem_limit: 2048m`). Backend containers inside `commerceos_net` connect to `clamav:3310`; if future host-run backend development needs live scanning, use a local loopback-only `compose.override.yaml` (`127.0.0.1:3310:3310`) or run the backend inside Compose (never expose `0.0.0.0:3310`).
- **Storefront (`apps/storefront`)**: Public SSR storefront application (`Next.js 16.4.6`, `React 19.3.1`, `Tailwind CSS 4.3.5`).
- **Merchant Dashboard (`apps/merchant-dashboard`)**: Merchant operations portal (`Vite 8.4.0`, `React 19.3.1`, `React Router 8.5.3`, `TanStack Query 5.108.4`, `Recharts 3.11.2`, `Zustand 5.1.0`, `React Hook Form 7.92.0`, `Zod 4.6.7`).
- **Platform Admin (`apps/platform-admin`)**: SaaS operator console (`Vite 8.4.0`, `React 19.3.1`, `React Router 8.5.3`).
- **Shared Workspace Packages (`packages/*`)**: `@commerceos/ui`, `@commerceos/api-client`, `@commerceos/validation`.

## Repository Layout

```text
.
├── .ai/                                  # Authoritative architecture, requirements, ADR, and roadmap specs
├── .env.example                          # Tracked local environment template (placeholders only)
├── apps/
│   ├── backend/                          # Java 21 / Spring Boot 4.2.0 Maven Wrapper application & Flyway V001–V023
│   ├── merchant-dashboard/               # Merchant web portal (Vite + React 19)
│   ├── platform-admin/                   # Platform admin console (Vite + React 19)
│   └── storefront/                       # Customer SSR storefront (Next.js 16 + React 19)
├── compose.yaml                          # Local CommerceOS infrastructure (PG 16.15, Redis 7.4.12, Silo/MinIO, ClamAV profile)
├── infrastructure/
│   └── docker/
│       ├── backend.Dockerfile            # Non-root UID 1001 Spring Boot container image
│       ├── storefront.Dockerfile         # Non-root UID 1001 Next.js standalone image
│       └── postgres/01-init-roles.sh     # Bootstrap admin DB role & privilege initialization script
├── packages/
│   ├── api-client/                       # Shared HTTP / API error envelope types
│   ├── ui/                               # Shared design tokens and UI primitives
│   └── validation/                       # Shared Zod validation schemas
├── eslint.config.mjs                     # Root ESLint 10 flat configuration
├── package.json                          # Root pnpm workspace scripts and devDependencies
├── pnpm-lock.yaml                        # Pinned lockfile
├── pnpm-workspace.yaml                   # pnpm workspace definition
└── tsconfig.base.json                    # Shared TypeScript strict baseline
```

## Pinned Toolchain & Infrastructure Versions

| Component                             | Pinned Version                                                                                                                                  |
| ------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------- |
| Java / Maven Wrapper                  | `21 LTS` (Temurin `21.0.13.1`) / `3.9.16`                                                                                                       |
| Spring Boot / Modulith                | `4.2.0` (`Framework 7.1.0`, `Security 7.2.0`, `Hibernate 7.4.15.Final`, `Flyway 12.11.0`, `Jackson 3.1.8`, `PostgreSQL JDBC 42.7.14`) / `2.2.0` |
| Springdoc / Testcontainers            | `3.2.1` / `2.0.5`                                                                                                                               |
| Node.js / pnpm / TypeScript           | `22.18.0` / `11.28.6` / `6.0.3`                                                                                                                 |
| Next.js / Vite / React / Tailwind     | `16.4.6` / `8.4.0` / `19.3.1` (`react-is 19.1.10`) / `4.3.5`                                                                                    |
| PostgreSQL (Compose & Testcontainers) | `postgres:16.15-alpine@sha256:aa6cb33cf4c19c765cefcf48d96176258800870a9a1e930ad126200f9d825139`                                                 |
| Redis (Compose)                       | `redis:7.4.12-alpine@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe`                                                   |
| S3 / MinIO-Compatible (Local Compose) | `pgsty/silo:RELEASE.2026-11-12T00-00-00Z@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329` (`GNU AGPLv3`)                |
| ClamAV (Compose `media-scan` profile) | `clamav/clamav:1.5.5-debian13-slim@sha256:85f35b3eee903dbd96c5ca250c5aa13d230d97987c0f876f7d46f001f9414239`                                     |

## Local Setup & One-Command Infrastructure Startup

### 1. Prerequisites

- **Java 21 LTS** on `PATH` and `JAVA_HOME`
- **Node.js `>=22.18.0 <23`** and **pnpm `>=11.0.0 <12`**
- **Docker Engine / Docker Desktop** running (`>= 4 GB` RAM recommended if enabling optional `media-scan` ClamAV profile)

### 2. Generate Local Ignored `.env`

Copy `.env.example` to `.env` (already ignored in `.gitignore`) and generate random CSPRNG development credentials.

**PowerShell (from repository root):**

```powershell
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
function New-Secret { $b = New-Object byte[] 24; $rng.GetBytes($b); ([Convert]::ToBase64String($b)).TrimEnd('=').Replace('+','-').Replace('/','_') }
$bootPw = New-Secret; $migPw = New-Secret; $appPw = New-Secret; $redisPw = New-Secret; $minioPw = New-Secret
$raw = (Get-Content .env.example -Raw) `
  -replace '<generate-strong-bootstrap-password>', $bootPw `
  -replace '<generate-strong-migration-password>', $migPw `
  -replace '<generate-strong-runtime-password>', $appPw `
  -replace '<generate-strong-redis-password>', $redisPw `
  -replace '<generate-strong-minio-password>', $minioPw `
  -replace '<must-match-COMMERCEOS_RUNTIME_PASSWORD>', $appPw `
  -replace '<must-match-COMMERCEOS_MIGRATION_PASSWORD>', $migPw `
  -replace '<must-match-COMMERCEOS_MINIO_ROOT_PASSWORD>', $minioPw
[System.IO.File]::WriteAllText((Join-Path (Get-Location) '.env'), $raw.Replace("`r`n", "`n"), [System.Text.UTF8Encoding]::new($false))
```

### 3. Start Infrastructure (`postgres`, `redis`, `minio`)

```powershell
# Default local stack (PostgreSQL, Redis, MinIO + private buckets)
docker compose up -d --wait

# Optional ClamAV antivirus profile (~1-1.5 GB RAM; internal network only)
docker compose --profile media-scan up -d --wait
```

Inspect logs and status cleanly:

```powershell
docker compose ps
docker compose logs --tail=50
```

### 4. Local Service Endpoints

| Service                                | Host Binding (Loopback Only)            | Local Console / Notes                                                                                                                     |
| -------------------------------------- | --------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| PostgreSQL (`commerceos-postgres`)     | `127.0.0.1:5432`                        | DB `commerceos`; runtime connections use `app_runtime`, Flyway uses `migration_owner`                                                     |
| Redis (`commerceos-redis`)             | `127.0.0.1:6379`                        | Authenticated disposable cache (`128mb`, `allkeys-lru`)                                                                                   |
| MinIO API (`commerceos-minio`)         | `127.0.0.1:9000`                        | Private buckets: `commerceos-quarantine`, `commerceos-media`                                                                              |
| MinIO Web Console (`commerceos-minio`) | `127.0.0.1:9001`                        | `http://127.0.0.1:9001`                                                                                                                   |
| Backend API (`local` profile)          | `http://127.0.0.1:8080`                 | Health: `http://127.0.0.1:8080/actuator/health`; OpenAPI UI (`local` only): `http://127.0.0.1:8080/swagger-ui/index.html`                 |
| ClamAV (`commerceos-clamav`)           | Internal Docker network (`clamav:3310`) | Enabled via `--profile media-scan`; never bound to host (`127.0.0.1:3310:3310` requires opt-in local override if running backend on host) |

### 5. Backend Startup & Database Migrations

Because Spring Boot does not auto-read root `.env` files by default, activate the `local` profile (`application-local.yml` imports root `.env` via `spring.config.import` and runs Flyway `V001`–`V023` as `migration_owner` while the runtime `DataSource` uses `app_runtime` with PostgreSQL `FORCE ROW LEVEL SECURITY` and `rls_lookup_owner` `SECURITY DEFINER` pre-tenant lookups), or run headless background workers via `--spring-boot.run.profiles=worker` when database env vars are exported:

```powershell
# Ensure Phase 2A/2B non-committed keys exist in .env first (COMMERCEOS_AUTH_*, COMMERCEOS_TENANCY_*)
cd apps/backend
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local"
```

In `local` (non-`prod`) mode when `COMMERCEOS_TENANCY_SEED_DEMO_TENANTS=true`, `DevDemoTenantSeeder` idempotently provisions two independent fictional reference tenants (`kitroom.commerceos.local` and `loomcraft.commerceos.local`) with published demo subdomains and unverified placeholder onboarding/payment readiness flags. Internal edge TLS readiness verification is exposed exclusively to authenticated internal ingress callers at `GET /internal/domains/tls-eligible?domain=<host>` (`X-Internal-Control-Token`, cookie-rejected, excluded from public OpenAPI).

_Platform Admin Provisioning & Auth Endpoints (`/api/v1/auth/**`):_ Platform operators have no self-registration, email verification, or self-service email password reset endpoints (`PlatformAdminProvisioner` provisions `platform_users` programmatically/CLI, enforcing mandatory TOTP enrollment via `MFA_ENROLL_REQUIRED` on first sign-in; credential recovery uses administrative ops procedure). Audience cookies use `__Host-cos_{shopper,merchant,platform}` when `commerceos.auth.cookie.secure=true` (`prod`) and `cos_{...}` when explicitly disabled for local HTTP dev. Auth UI flows and browser-level WCAG 3.3.8 accessible authentication verification belong to `Phase 8F` (`apps/storefront`), `Phase 9A` (`apps/merchant-dashboard`), `Phase 10F` (`apps/platform-admin`), and QA gates `8G`/`11D`.

_Production Execution & Migration Model:_ Base `application.yml` sets `spring.flyway.enabled` to `${COMMERCEOS_FLYWAY_ENABLED:false}` and supplies no default datasource URL or credentials, while `ExecutionProfileGuard` rejects unprofiled starts, conflicting `api`+`worker`, or `prod`+`local`/`test`. Runtime `api` instances run servlet web endpoints with scheduling disabled; `worker` instances boot headlessly (`web-application-type: none`) with scheduling enabled and zero HTTP listeners; schema migrations execute via isolated `migration_owner` deployment jobs.

### 6. Verification, Formatting, OpenAPI & Security Commands

```powershell
# Backend quality gates (Spotless + Checkstyle + Testcontainers PG 16.15 + Modulith + CycloneDX SBOM)
cd apps/backend
.\mvnw.cmd -B -ntp spotless:check
.\mvnw.cmd -B -ntp checkstyle:check
.\mvnw.cmd -B -ntp clean verify
cd ../..

# Auto-format Java & backend config when needed
cd apps/backend
.\mvnw.cmd -B -ntp spotless:apply
cd ../..

# Frontend & workspace suite (pinned pnpm 11 via packageManager)
pnpm install --frozen-lockfile
pnpm format:check
pnpm peers check
pnpm typecheck
pnpm lint
pnpm test
pnpm build

# OpenAPI schema -> packages/api-client TypeScript codegen & drift check
pnpm openapi:generate
pnpm openapi:check

# Supply-chain & workspace audit (0 High/Critical expected)
pnpm audit --audit-level=high
```

#### Pre-Push Developer Checklist

1. Run `.\mvnw.cmd -B -ntp spotless:apply` (if Java/YAML changed) and verify `.\mvnw.cmd -B -ntp clean verify`.
2. Regenerate `packages/api-client` (`pnpm openapi:generate`) whenever backend HTTP contracts change, then run `pnpm format` and `pnpm openapi:check`.
3. Confirm `pnpm format:check && pnpm peers check && pnpm typecheck && pnpm lint && pnpm test && pnpm build` pass cleanly and never commit `.env` or secret material.

#### CI/CD, Container Security Gates & Direct Git Workflow (`.github/workflows/ci.yml`)

- **Jobs (`ubuntu-24.04`, `permissions: contents: read`, SHA-pinned actions):** `Workflow, Secret & Repo Hygiene` (`actionlint v1.7.12`, `gitleaks v8.30.1`), `Backend Quality & PostgreSQL Tests` (`Spotless`, `Checkstyle`, `clean verify`, `sbom-backend-maven` upload), `Frontend Quality, Types, Tests & Build` (`peers check`, `format:check`, `lint`, `typecheck`, `test`, `build`), `OpenAPI Contract & Client Drift` (`pnpm openapi:check`), and `SCA, SBOM & Container Security` (depends on `backend` to reuse `sbom-backend-maven`, runs `pnpm audit --audit-level=high`, builds non-root `UID 1001` images, runs Trivy `v0.76.2` config/fs/SBOM/image scans, and uploads `commerceos-cyclonedx-sboms`).
- **Local Docker Security & Lint Checks (when Docker is running):**
  - `docker compose config --quiet`
  - Gitleaks (`zricethezav/gitleaks:v8.30.1`), Actionlint (`rhysd/actionlint:1.7.12`), and Trivy (`ghcr.io/aquasecurity/trivy:0.76.2`, see [docs/security/vulnerability-policy.md](docs/security/vulnerability-policy.md)).
- **Owner-Approved Direct Git Workflow:**
  1. Synchronize local `main` (`git switch main && git pull --ff-only origin main`).
  2. Implement one approved subphase.
  3. Perform targeted implementation and security review.
  4. Run local quality, contract, and security gates.
  5. Commit changes to `main`.
  6. Push directly to `main` (`git push origin main`).
  7. Verify all five remote GitHub Actions CI checks pass.
  8. Proceed to the next subphase only after remote CI passes.
  - _Direct Integration Note:_ With direct integration, remote CI executes on GitHub Actions **after** changes are pushed to `main` rather than pre-merge on a PR; all automated security and quality gates remain unchanged and enforced. Public repository `main` branch protection is currently disabled (`MAIN_PROTECTED=False`, `RULES_COUNT=0`).

### 7. Safe Shutdown, Restart & Troubleshooting

```powershell
# Pause containers while preserving persistent volumes
docker compose stop
docker compose start

# Stop & remove containers/networks (preserves commerceos_pg_data, commerceos_minio_data, commerceos_clamav_data)
docker compose down

# Optional: stop high-memory ClamAV container while keeping default Postgres/Redis/MinIO running
docker compose --profile media-scan stop clamav
```

> **WARNING — Destructive Reset:** Never run `docker compose down -v` on an active development database unless you intend to permanently erase **all CommerceOS local database, object storage, and ClamAV signature volumes** (`commerceos_*_data`) and re-run fresh bootstrap initialization.

**Troubleshooting:**

- _Docker Engine unavailable:_ Open **Docker Desktop** from the Windows Start Menu and confirm `docker info --format "{{.ServerVersion}}"` succeeds before running Testcontainers or Compose.
- _Port conflict (`5432`, `6379`, `9000`, `9001`):_ Unrelated local Postgres stacks may occupy `5432` or `5433`. Change `COMMERCEOS_PG_PORT` (plus matching `COMMERCEOS_DB_URL`), `COMMERCEOS_REDIS_PORT`, or `COMMERCEOS_MINIO_*_PORT` in `.env` without disturbing other projects.
- _ClamAV slow startup / memory / exit code `137`:_ `clamd` loads ~168 MB of virus signatures into ~1 GB RAM (`start_period: 180s`). Set `COMMERCEOS_CLAMAV_NO_FRESHCLAM=true` in `.env` if offline after initial pull. When stopping `clamav` (`docker compose --profile media-scan stop clamav`), `/init` (`tail -f`) does not catch `SIGTERM` within Compose's 10s grace period and stops cleanly via `SIGKILL` (`ExitCode 137`, `OOMKilled=false`).

## Current Implementation Scope

- **Completed through Phase 1D (Remote CI Verified; Manual Branch Protection Pending)**: Phase 1A monorepo foundation + Phase 1B Docker Compose/PostgreSQL role separation/`V001__foundation.sql` + Phase 1C `shared` kernel (`Money` INR-only integer paise with checked math & `HALF_UP`, UTC `Clock`, RFC 9457 `ProblemDetail`), 12-module Spring Modulith/ArchUnit DAG, `V002__shared_audit_outbox.sql`, append-only `JdbcAuditRecorder`, at-least-once `FOR UPDATE SKIP LOCKED` transactional outbox + lease fencing (`TransactionalOutboxPublisher`, `OutboxCoordinator`, platform-scoped `WorkerOutboxScheduler`), `FailClosedEntitlementChecker`, `OutboxNotificationPublisher`, `LoggingEmailProviderAdapter`, `StoragePort`, `api`/`worker` fail-closed profiles + **Phase 1D** automated CI/CD & security gates: Spotless (`3.12.0`/`palantir-java-format:2.103.0`), Checkstyle (`14.4.0`), `28/28` backend tests + `8/8` frontend tests, OpenAPI schema -> `@hey-api/openapi-ts` TypeScript client codegen & SHA256 sync check, all `6` verified negative controls, `actionlint v1.7.12`, `gitleaks v8.30.1`, hardened non-root Alpine Dockerfiles (`UID 1001`), Trivy (`v0.76.2`) config/fs/SBOM/image scans (`0` detected CVEs/misconfigs; not a guarantee software is vulnerability-free), `4` CycloneDX SBOMs (`sbom-backend-maven` + `commerceos-cyclonedx-sboms` uploaded on GitHub Actions Run [`46293452632`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46293452632) across commit `8818949`, `5/5` jobs passing), `pnpm audit --audit-level=high` remediation (`js-yaml@4.3.2`), and [docs/security/vulnerability-policy.md](docs/security/vulnerability-policy.md).
- **Phase 2A (`main`, `853987e`):** Audience-isolated identity pools (`V003__identity_auth.sql` + `V004__remove_platform_verification_tokens.sql`: 10 tables across `shopper_*`, `merchant_*`, `platform_*`), `shared.security` SPI, Argon2id (`19456 KiB` / `t=2` / `p=1`) with equalized unknown-user work, isolated HttpOnly session cookies & idle/absolute TTL rotation (`24h`/`30d` shopper, `30m`/`12h` merchant, `15m`/`8h` platform), HMAC-SHA256 pre-auth + session CSRF synchronizer tokens + strict Origin/CORS filtering, RFC 6238 TOTP MFA (`AES-256-GCM` secrets, atomic replay prevention, `10m` step-up, 8 single-use hashed recovery codes), Redis Lua rate limiting (`FAIL_CLOSED` `503`), single-use email verification/password reset tokens (platform self-service reset disabled fail-closed), redacted audit/email delivery boundaries, and regenerated OpenAPI / `@commerceos/api-client` contracts (`50/50` baseline backend tests, `10/10` frontend tests).
- **Phase 2B (Implemented, Security-Reviewed & Locally Verified; Direct Push to `main`):** Multi-tenancy schema (`V005`–`V008`: `tenants`, `reserved_subdomains` canonical/archival lock, `tenant_domains`, `tenant_settings`, `onboarding_states`, `platform_idempotency_records`, provisional `plans`/`entitlements` seed `Starter ₹799` / `Growth ₹1,499` / `Pro ₹2,999`), `tenants(id)` FKs & PostgreSQL `FORCE ROW LEVEL SECURITY` across all 7 tenant tables, `SECURITY DEFINER resolve_verified_domain(text)` owned by `rls_lookup_owner`, `shared.tenancy` transaction-local `app.tenant_id` binding (`TenantContextHolder`, `@RequiresTenantTransaction`, `TenantTransactionExecutor`; application-established DB context rather than an independent DB credential against compromised runtime SQL), atomic idempotent provisioning, HMAC-signed `X-Internal-Tenant-Host` (short-lived freshness window, not single-use replay protection) & trusted proxy CIDR resolution (`TenantHostResolver`), internal TLS oracle (`/internal/domains/tls-eligible`), tenant-scoped shopper auth/audit integration, bounded cursor-paginated at-least-once tenant outbox polling, `PlanCatalogService`, and dual local demo tenants (`kitroom` & `loomcraft`), verified locally (`64/64` backend tests across 17 suites, `10/10` frontend tests across 6 suites, OpenAPI check, live Compose JAR check, Docker `UID 1001` build, Gitleaks & Trivy config/fs/SBOM; fresh container image Trivy scan executed in remote CI; full custom-domain DNS verification remains deferred to Phase `10C`).
- **Phase 2C (`main`, `00ad4cf` / CI Run [`46450064392`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46450064392) `5/5`):** Fixed-role RBAC (`SystemRole`: `OWNER`, `MANAGER`, `CATALOG`, `FULFILMENT`, `FINANCE`; `18` `WorkspacePermission` values with `MANAGER` explicit extra overrides limited to `REFUND_INITIATE`, `FINANCE_EXPORT`, `THEME_PUBLISH`), Flyway `V009`–`V011` (`memberships`, `staff_invitations`, dual-control `<= 60m` `support_grants`, composite `fk_audit_logs_tenant_support_grant`, `FORCE ROW LEVEL SECURITY` across all `9` tenant-scoped tables, `SECURITY DEFINER` `list_merchant_memberships(uuid)` & `resolve_staff_invitation(text)`), `GET /api/v1/auth/workspaces`, explicit `X-Tenant-Id` multi-tab workspace switching & live DB revalidation (`MerchantWorkspaceFilter`, `MerchantAuthorizationGuard`), `/api/v1/merchant/staff/**` (`If-Match` `412`, race-safe last-owner `409 LAST_OWNER_CONFLICT`, single-use expiring `staff_invitations`, suspended-member invite/reactivation prevention), dynamic role-dependent mandatory MFA + step-up enforcement (`MerchantMfaRequirementPort`), dual-control `/api/v1/platform/support-grants/**` + `SupportGrantGuard` with correlated lock-safe dual audits, and regenerated `@commerceos/api-client` contracts.
- **Phase 2D (`main`, `d79583b` / CI Run [`46469602371`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46469602371) `5/5`):** Composition-based `TenantIsolationSuite` harness (`Milestone1AdversarialIsolationIntegrationTest`, `PostgresRlsAndContextIsolationIntegrationTest`, `IngressRedisOutboxAndSecretsIsolationIntegrationTest`), local PostgreSQL synchronized safely (`V008` -> `V011`), dynamic `app_runtime` SQL isolation & composite FK tests across all `9` `FORCE RLS` tables, single-connection HikariCP PID reuse verification, parameterized cross-tenant IDOR & multi-tab concurrency tests, hardened multi-header `X-Tenant-Id` storefront rejection (`TenantHostResolver`) & duplicate `X-Internal-Control-Token` rejection (`TenancySecurityConfigurer`), hashed Redis tenant-scoped rate limiting, outbox worker isolation & negative controls, `@commerceos/api-client` concurrent isolation Vitest checks, [docs/security/tenant-isolation-testing.md](docs/security/tenant-isolation-testing.md), and Milestone I acceptance evidence ([.ai/MILESTONE_I_SIGNOFF.md](.ai/MILESTONE_I_SIGNOFF.md)), passing **`195/195` backend tests across `24` suites** and **`13/13` frontend Vitest tests across `6` suites**.
- **Phase 3A (`main`, `fefd424` / CI Run [`46603315582`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46603315582) `5/5`):** Flyway `V012__catalog_size_guides.sql` & `V013__catalog_products.sql` (`11/11` `FORCE RLS` tenant tables, composite `fk_products_tenant_size_guide`), `com.commerceos.catalog` domain-neutral products & reusable/override size guides (`CM`/`IN`, deterministic `BigDecimal` `2.54` conversion without mutating persisted values, whole-section overrides + replacement-table check on template unit change), `DRAFT`/`PUBLISHED`/`ARCHIVED` lifecycle, tenant-scoped slug uniqueness (immutable post-publication), 4/6/8-digit string HSN (provisional pending `R-05` CA review; Phase 5A tax engine handles statutory slabs) + ISO 3166-1 alpha-2 `countryOfOrigin`, centralized `ProductPublicationValidator`, `CatalogEntitlementPolicy` preserving fail-closed `FailClosedEntitlementChecker` in `prod`, `OWNER`/`MANAGER`/`CATALOG` write & `FULFILMENT`/`FINANCE` read RBAC + in-TX `tenants` `FOR UPDATE` + `size_guides` `FOR SHARE` checks, strong-comparison `If-Match` `412` optimistic locking, `CatalogStartupValidator` fail-closed `commerceos.catalog.cursor-hmac-key` check in `prod`, HMAC-bound keyset pagination, append-only tenant audit logs, `/api/v1/merchant/products/**` & `/api/v1/merchant/size-guides/**`, `cross-spawn@7.1.2` supply-chain override (`GHSA-ghv9-86vm-4v8m`), and regenerated OpenAPI / TypeScript validation contracts (`212/212` backend tests across `30` suites, `15/15` frontend Vitest tests).
- **Phase 3B (`main`, `d3aa3b1` / CI Run [`46632772135`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46632772135) `5/5`):** Flyway `V014__catalog_attributes.sql`, `V015__catalog_variants.sql`, and `V016__catalog_product_images.sql` (`16/16` `FORCE RLS` tenant tables; `app_runtime` `DELETE` grant strictly limited to `variant_attribute_values` only), domain-neutral `attributes` (`is_variant_axis`) & `attribute_values`, `product_variants` with tenant-scoped `sku` uniqueness (`uk_product_variants_tenant_sku`), deterministic SHA-256 `option_signature`, integer-paise `Money.inr` pricing (`MAX_SAFE_JS_PAISE`, `compare_at_paise >= price_paise`), shipping `weight_g` (`1..1,000,000`) & `PackageDimensions` (`AttributeService`, `VariantService`, `If-Match` `412`, `PUBLISHED` last-active-variant safety lock; future `Phase 6+` order checkout must snapshot line-item `sku`, pricing, and attributes), S3-compatible private storage & antivirus pipeline (`S3StorageAdapter`, `StorageStartupValidator`, SigV4 `QUARANTINE`-scoped presigned `POST`, immutable quarantine-to-staging `source_checksum` snapshots defeating replacement races, real `ClamAvMalwareScanner` `zINSTREAM\0` fail-closed scanning, TwelveMonkeys `SafeImageProcessor` pre-allocation dimension-bomb & SVG/HTML/PDF/`MZ`/`PK`/polyglot blocking + EXIF rotation baking and metadata removal, `attempt_id`-fenced async `MediaProcessingOutboxHandler` & `WorkerOutboxScheduler` outbox execution; [docs/security/media-processing.md](docs/security/media-processing.md)), `RealProductPublicationReadiness` unlocking real `POST /publish` readiness, fail-closed `max_skus`/`max_storage_mb` entitlement checks in `prod`, `13` new merchant catalog endpoints (`/api/v1/merchant/attributes/**`, `/api/v1/merchant/products/{productId}/variants/**`, `/api/v1/merchant/media/**`, `/api/v1/merchant/products/{productId}/images/**`), extended `TenantIsolationSuite` & OpenAPI/Zod contracts, **`229/229` backend tests across `33` suites**, **`181`-component CycloneDX BOM**, and **`16/16` frontend Vitest tests across `6` suites**.
- **Phase 3C (`main`, `bed693c` / CI Run [`46691817893`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46691817893) `5/5`):** Flyway `V017`–`V021` (`24/24` `FORCE RLS` tables, `pg_trgm 1.6` in `public` installed strictly by `migration_owner`, weighted GIN `'simple'` `search_vector` backfill under `FORCE RLS`, GIN trigram title & SKU indexes, `product_attribute_values`, acyclic `categories`, `product_categories`, manually ordered `collections`, `collection_products`, `themes`, `pages`, `page_sections`; [docs/architecture/catalog-search.md](docs/architecture/catalog-search.md)), descriptive attribute cardinality & axis-switch conflict protection, `tenants FOR UPDATE`-serialized concurrent category reparenting (`MAX_TREE_DEPTH = 10`) with inherited `effectiveActive`, atomic `DEFERRABLE` collection swaps & archival suppression, variant-accurate multi-attribute filtering, inactive variant price & variant-bound media exclusion, tenant/filter/sort-bound HMAC keyset pagination (`NEWEST`/`RELEVANCE`/`PRICE_ASC`/`PRICE_DESC`), deterministic `422` rejection on Phase 3C stock filters, `StorefrontProvisioningInitializer` via `TenantProvisionedEvent`, fail-closed unauthored legal pages (`404`), `StorefrontSchemaPolicy`, anonymous public storefront routes (`/api/v1/storefront/{config,pages/*,products,products/*,collections,collections/*,search/suggestions,media/*}`) rejecting `X-Tenant-Id` spoofing (`403`) & streaming sanitized images safely (`nosniff`, `default-src 'none'`, `no-store`), tenant-isolated Redis suggestion rate limiting (`RedisPublicRateLimiter` right-to-left multi-hop `X-Forwarded-For` peeling and `FAIL_CLOSED` `prod` enforcement via `StorefrontStartupValidator`), regenerated OpenAPI/Zod contracts, **`248/248` backend tests across `36` suites**, **`18/18` frontend Vitest tests across `6` suites**, and persistent Postgres synchronized `V016 -> V021`.
- **Phase 3D (Generic Add-Ons, Customization Validation & Component Links — Targeted Security Review Complete; Ready for Push to `main`):** Flyway `V022`–`V023` (`addon_definitions`, `product_addons`, `26/26` `FORCE RLS` tenant tables), domain-neutral `TEXT`/`NUMBER`/`OPTION_COMPONENT` add-ons with closed `TextCharacterClass` allowlists, `MAX_RAW_TEXT_UTF16_UNITS = 160`, Unicode NFC normalization + JDK 21 `BreakIterator` grapheme limits (`1..20`) + pre/post-NFC BiDi/control/`Format`/non-ASCII space/surrogate blocking, strict `^[0-9]{1,2}$` numeric strings without JSON type coercion, intersected product-level constraint narrowing & `NUMBER` update conflict rejection, physical component SKU links with reverse-dependency deactivation/archival & self-component update guards, checked `Money` price deltas, deterministic length-prefixed SHA-256 `configurationHash`, reusable `ProductCustomizationService` / `CatalogReadFacade.validateProductConfiguration` contract, `6` merchant endpoints (`/api/v1/merchant/addons/**` & `/api/v1/merchant/products/{productId}/addons`), `PublicProductDetail.addons` projection, text-free audit logs, fail-closed `feature_addons_enabled` entitlement hook, [docs/architecture/catalog-customization.md](docs/architecture/catalog-customization.md), [.ai/PHASE_3_SIGNOFF.md](.ai/PHASE_3_SIGNOFF.md), **`259/259` backend tests across `38` suites**, **`19/19` frontend Vitest tests across `6` suites**, and persistent Postgres synchronized `V021 -> V023` (remote CI acceptance pending push).
- **Not Yet Implemented (Phase 4A+):** Inventory, customers, checkout, payments, and fulfilment (`4A–7E`), transactional email templates & DLQ workers (`7D`), external KMS key integration (`R-07`), Auth/workspace UI screens & browser WCAG 3.3.8 / axe checks (`8F`/`8G`/`9A`/`10F`/`11D`), SaaS billing & entitlement enforcement (`10D–10E`), production S3 adapter (`R-07`), and remaining Milestone II–VI features. Note: outbox `claim_token` fencing provides at-least-once delivery with DB lease protection, requiring idempotent consumers and provider-level reconciliation in Phases 6C/7B/7D. `LoggingEmailProviderAdapter` is active only for non-`prod` profiles (`local`/`test`, `delivered = false`), while `DefaultStaffInvitationEmailAdapter` fails closed in `prod` without a real provider.
