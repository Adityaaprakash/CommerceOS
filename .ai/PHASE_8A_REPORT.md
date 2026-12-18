# Phase 8A Incremental Report

| Checkpoint | Implementation | Tests | Git | CI | Status |
|---|---|---|---|---|---|
| 8A.1 | Complete | Passed (`3` files / `16/16` `@commerceos/storefront` Vitest tests; `34/34` workspace Vitest tests across `6` projects; `next typegen && tsc --noEmit`, `next build`, `eslint .`, `prettier --check .`, zero server-only symbols in `.next/static`) | Pending | Pending | Ready to Commit |
| 8A.2 | Pending | | | | |
| 8A.3 | Pending | | | | |
| 8A.4 | Deferred | | | | |
| 8A.5 | Deferred | | | | |
| 8A.6 | Deferred | | | | |

## 8A.1 — Next.js Skeleton & Package Integration

- **Framework & Workspace Versions Preserved:** `next@16.4.6` (Turbopack), `react@19.3.1`, `react-dom@19.3.1`, `tailwindcss@4.3.5`, `typescript@6.0.3`, `vitest@5.1.2`, `eslint@10.16.0`, `prettier@3.8.1`, `lucide-react@1.83.0`.
- **Storefront Directory Structure (`apps/storefront`):**
  - `next.config.ts` (`output: "standalone"`, `poweredByHeader: false`, `transpilePackages: ["@commerceos/ui", "@commerceos/api-client", "@commerceos/validation"]`)
  - `src/app/{layout.tsx, page.tsx, error.tsx, not-found.tsx, globals.css}` (`layout.tsx` and `page.tsx` remain Server Components with `dynamic = "force-dynamic"` and non-indexable foundation metadata; `error.tsx` is a Client Component boundary with `role="alert"` and zero secret/stack leakage; `not-found.tsx` is a neutral Server Component 404 shell)
  - `src/lib/config/{env.public.ts, env.server.ts}` (strict separation between `NEXT_PUBLIC_*` public relative API path validation and server-only `STOREFRONT_BACKEND_ORIGIN`, Base64 32-byte `COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET`, `COMMERCEOS_TENANCY_BASE_DOMAIN`, trusted proxy flags, and bounded timeout validation; production fails closed on missing secrets/origin; runtime guard prevents browser execution)
  - `src/lib/api/{errors.ts, browser-client.ts, server-client.ts}` (normalized `StorefrontApiError` / `ProblemDetails`, browser same-origin client using `@commerceos/api-client` `createApiClientConfig` + `createPublicStorefrontRequestInit` + `buildStorefrontProductsQuery`, and request-scoped `createServerBackendClient` with zero global mutable tenant state, `cache: "no-store"`, `redirect: "manual"`, bounded `AbortController` timeouts, path-traversal/SSRF guard, reserved internal header stripping, and no automatic mutation retries)
  - `.env.example` updated with documented `[PUBLIC]` vs `[SERVER-ONLY]` storefront configuration placeholders.
- **Next Unfinished Requirement:** Commit, push, and verify remote CI for `8A.1`, then begin `8A.2` (design tokens, typography, and shared UI primitives).
