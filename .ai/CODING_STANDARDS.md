# CommerceOS — Coding Standards and Engineering Workflow

Status: Phase 0 remediated v0.2. Mandatory for all human and AI contributors unless superseded by an approved ADR. Prefer clear, minimal code over speculative abstractions; never weaken business invariants, tenant isolation, or observability.

## 1. Source of Truth & Working Protocol
Read all `.ai/` planning docs and `ARCHITECTURE_DECISIONS.md` before phase work. On conflict, stop and propose an ADR—never change scope silently. Work on dedicated feature branches (`feature/phase-X-description`), implement one approved phase at a time, verify with real commands, update `CURRENT_STATE.md`, and review diffs before committing. Never claim test or build success without actual output evidence.

## 2. Java 21 / Spring Boot Standards
- **Language & DI:** Java 21 LTS, Maven Wrapper (`mvnw`), constructor injection only (zero field injection). Immutable Java `record` DTOs; explicit value objects (`Money`, `TenantId`) where invariants warrant. **No Lombok by default** and **no mandatory MapStruct** (`ADR-008`)—write explicit, compile-checked static mapper functions inside module application/API layers.
- **Module Boundaries (`ADR-001`):** 11 cohesive modules (`identity`, `tenancy`, `catalog`, `inventory`, `customers`, `orders`, `payments`, `fulfilment`, `checkout`, `storefront`, `platformops`) + `shared`. Zero cross-module repository/entity imports; enforce DAG via Spring Modulith `ApplicationModules.verify()` + ArchUnit.
- **Transactions & Locks:** `spring.jpa.open-in-view=false`. Explicit `@Transactional` boundaries in application services (`@Transactional(readOnly = true)` for reads). **Never make network/HTTP calls inside DB transactions or under DB row locks.** Ensure `TenantTransactionInterceptor` fails closed if a tenant query runs without an active transaction (`ADR-002`). Use optimistic `@Version` on admin edits and `ORDER BY id FOR UPDATE` + conditional SQL for inventory/coupons/refunds/usage counters.
- **Safety & Time:** Jakarta Bean Validation at boundaries, centralized `@RestControllerAdvice` emitting RFC 9457 Problem Details (`traceId`, `code`, `violations[]`), `FAIL_ON_UNKNOWN_PROPERTIES` on sensitive mutations. Inject `java.time.Clock` (UTC). Integer paise (`long`) + `BigDecimal` (`HALF_UP`) only—zero `float`/`double` money. Structured logging with strict secret/PII redaction; zero `System.out.println`.
- **Data Access:** Parameterized SQL only. Never call un-scoped `findAll()` on tenant entities. Application runtime role `app_runtime` has no `BYPASSRLS`; pre-tenant lookups use audited `SECURITY DEFINER` SQL functions (`SET search_path = pg_catalog, public`).

## 3. TypeScript / React Standards
- **Strictness & Packages:** Strict TS (`strict: true`, zero unchecked `any` or unexplained `@ts-ignore`). Use `packages/api-client` (OpenAPI-generated), `packages/ui` (design tokens + `shadcn/ui` primitives), and `packages/validation` (Zod). Represent INR money in safe integer paise (`number` bounded `< 2^53 - 1`) and format via shared `en-IN` formatter.
- **State & Caching:** TanStack Query for server state; query keys MUST include `[tenantId, ...]`. Switching merchant workspaces (`X-Tenant-Id`) or logging out MUST cancel in-flight queries and clear private caches immediately. Zustand strictly for ephemeral UI state (never tokens or long-lived server data). Next.js uses `cache: 'no-store'` / shared backend Redis caching—never leak private data or stale cross-instance route caches. Never expose secret env vars via `NEXT_PUBLIC_*` or `VITE_*`.
- **Forms, Retries & A11y:** React Hook Form + Zod, persistent `<label>`, inline errors (`aria-describedby`), disabled/loading submit buttons, stable `Idempotency-Key` per logical checkout/refund attempt, input preservation on failure. Never block paste on password/MFA inputs (WCAG 2.2 SC 3.3.8). Respect `prefers-reduced-motion`, semantic HTML, `lucide-react` SVGs, and `DESIGN_SYSTEM.md` verified tokens.

## 4. API & Integration Standards
- Versioned REST `/api/v1` + OpenAPI 3.1; commit or deterministically verify generated `packages/api-client` in CI.
- Provider adapters isolate SDKs behind explicit ports (`PaymentGatewayPort`, `CourierPort`, `EmailProviderPort`), enforce deadlines/timeouts, and reconcile ambiguous requests (`GET /v1/orders?receipt=...`) before retrying money movement.
- **Test vs Mock Adapters:** Fake/mock adapters are strictly restricted to `local`/`test` profiles and **impossible to enable in `prod`**. Onboarding merchant verification in production uses `payment_connections.mode = TEST` (real gateway test credentials + `orders.is_test = true`), never in-memory mock payment acceptance.
- **Webhooks:** Provider-specific `WebhookAuthenticator` (`HMAC-SHA256` raw body for Razorpay; constant-time `x-api-key` + API check for Shiprocket) persisting into durable inbox before `200 OK`.

## 5. Database & Migrations
Flyway forward-only migrations (`V001__...`), `spring.jpa.hibernate.ddl-auto=validate` in all non-scratch environments. Composite `(tenant_id, id)` FKs, `FORCE ROW LEVEL SECURITY`, explicit `CHECK` constraints, append-only financial/stock/audit logs, and automated data retention purge jobs (`worker` profile only).

## 6. Testing & Quality Gates
| Layer | Required Tooling & Focus |
|---|---|
| Unit | JUnit 5 + Mockito; deterministic `Clock`, GST/paise rounding, state machines, `NFC`/BiDi sanitization |
| Integration | Spring Boot + Testcontainers (PostgreSQL + Redis + MinIO); real `FORCE RLS`, HikariCP pool reuse, `CountDownLatch` multi-SKU/patch lock races |
| Architecture | Spring Modulith `ApplicationModules.verify()` + ArchUnit DAG rules |
| Contract | OpenAPI generation + CI drift check + MockMvc/REST Assured `401`/`403`/`404`/`409`/`412`/`422` tests |
| Frontend | Vitest + Testing Library + MSW; user-visible behavior, workspace switch cache isolation |
| E2E | Playwright: guest & account checkout, `QUOTE_CHANGED` recovery, `303` callback/pending, merchant fulfil/refund, WCAG axe checks |
| Security & Perf | `gitleaks`, SCA/SBOM, Trivy, ZAP staging DAST, `k6` baseline + `EXPLAIN ANALYZE` |

Use real PostgreSQL (never H2) for tenant, RLS, or concurrency tests. Test both tenants, stale/duplicate webhooks, and negative permissions.

Expected workspace scripts once scaffolded in Phase 1A/1D:
```powershell
cd apps/backend
.\mvnw.cmd verify
cd ../..
pnpm install --frozen-lockfile
pnpm lint
pnpm typecheck
pnpm test
pnpm build
pnpm exec playwright test
```

## 7. Git, Reviews & Definition of Done
Conventional commits (`feat:`, `fix:`, `docs:`, `test:`, `refactor:`, `chore:`), PR template verifying tenant/security/migration/a11y impact, protected `main`, no secrets or build artifacts committed (enforced by `.gitignore` and `.gitattributes`). A phase is done ONLY when code, automated tests, OpenAPI sync, accessibility, and `CURRENT_STATE.md` evidence are verified and reviewed.
