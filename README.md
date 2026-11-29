# CommerceOS

CommerceOS is a white-label, multi-tenant e-commerce SaaS platform engineered as a reusable core product.
`Kitroom` is planned solely as the first reference storefront tenant; core packages, modules, and applications remain domain-neutral.

## Architecture Baseline

- **Backend (`apps/backend`)**: Domain-neutral modular monolith (`Spring Boot 4.2.0`, `Spring Modulith 2.2.0`, `Java 21 LTS`), configured fail-closed with stateless Spring Security (`only /actuator/health` and `/actuator/health/**` permitted unauthenticated without details; all other endpoints denied by default until Phase 2A+ — in production, restrict all `/actuator/**` ingress to the internal network/probe path only), `spring.jpa.open-in-view: false`, `spring.jpa.hibernate.ddl-auto: validate`, `spring.flyway.enabled: true`, and `springdoc-openapi` (`3.2.1`) disabled outside `local`.
- **Storefront (`apps/storefront`)**: Public SSR storefront application (`Next.js 16.4.6`, `React 19.3.1`, `Tailwind CSS 4.3.5`).
- **Merchant Dashboard (`apps/merchant-dashboard`)**: Merchant operations portal (`Vite 8.4.0`, `React 19.3.1`, `React Router 8.5.3`, `TanStack Query 5.108.4`, `Recharts 3.11.2`, `Zustand 5.1.0`, `React Hook Form 7.92.0`, `Zod 4.6.7`).
- **Platform Admin (`apps/platform-admin`)**: SaaS operator console (`Vite 8.4.0`, `React 19.3.1`, `React Router 8.5.3`).
- **Shared Workspace Packages (`packages/*`)**:
  - `@commerceos/ui`: Design tokens (`#85858E` `border-strong`, `#FAFAF8` page background, `#2563EB` focus ring) and shared UI primitives (`Button`, `Badge`, `AppShell`).
  - `@commerceos/api-client`: Minimal transport/client base package (generated OpenAPI types added in later phases).
  - `@commerceos/validation`: Shared Zod validation schemas (`Zod 4.6.7`).

## Repository Layout

```text
.
├── .ai/                         # Authoritative architecture, requirements, ADR, and roadmap specs
├── apps/
│   ├── backend/                 # Java 21 / Spring Boot 4.2.0 Maven Wrapper application
│   ├── merchant-dashboard/      # Merchant web portal (Vite + React 19)
│   ├── platform-admin/          # Platform admin console (Vite + React 19)
│   └── storefront/              # Customer SSR storefront (Next.js 16 + React 19)
├── infrastructure/
│   └── docker/                  # Non-root production Dockerfiles (backend & storefront)
├── packages/
│   ├── api-client/              # Shared HTTP / API error envelope types
│   ├── ui/                      # Shared design tokens and UI primitives
│   └── validation/              # Shared Zod validation schemas
├── eslint.config.mjs            # Root ESLint 10 flat configuration
├── package.json                 # Root pnpm workspace scripts and devDependencies
├── pnpm-lock.yaml               # Pinned lockfile
├── pnpm-workspace.yaml          # pnpm workspace definition
└── tsconfig.base.json           # Shared TypeScript strict baseline
```

## Pinned Toolchain & Key Dependencies (Phase 1A)

| Component           | Pinned Version                                                                                                                                      |
| ------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------- |
| Java                | `21 LTS` (verified on Eclipse Temurin `21.0.13.1`)                                                                                                  |
| Maven Wrapper       | `3.9.16`                                                                                                                                            |
| Spring Boot         | `4.2.0` (`Spring Framework 7.1.0`, `Spring Security 7.2.0`, `Hibernate 7.4.15.Final`, `Flyway 12.11.0`, `Jackson 3.1.8`, `PostgreSQL JDBC 42.7.14`) |
| Spring Modulith     | `2.2.0`                                                                                                                                             |
| Springdoc OpenAPI   | `3.2.1`                                                                                                                                             |
| Testcontainers      | `2.0.5`                                                                                                                                             |
| Node.js / pnpm      | `22.18.0` / `11.28.6`                                                                                                                               |
| TypeScript          | `6.0.3`                                                                                                                                             |
| Next.js / Vite      | `16.4.6` / `8.4.0`                                                                                                                                  |
| React / React DOM   | `19.3.1` (`react-is 19.1.10`)                                                                                                                       |
| Tailwind CSS        | `4.3.5`                                                                                                                                             |
| Vitest / Playwright | `5.1.2` / `1.65.1`                                                                                                                                  |

## Prerequisites

- **Java 21 LTS** on `PATH` and `JAVA_HOME` (or executed via Maven Wrapper)
- **Node.js `>=22.18.0 <23`** and **pnpm `>=11.0.0 <12`**
- **Docker Engine** running locally (required for Testcontainers `postgres:16-alpine` integration tests and container image builds)

## Workspace Verification Commands

### Frontend & Shared Packages (from repository root)

```powershell
pnpm install --frozen-lockfile
pnpm peers check
pnpm typecheck
pnpm lint
pnpm format:check
pnpm test
pnpm build
```

### Backend (from `apps/backend`)

```powershell
# Windows PowerShell
.\mvnw.cmd clean verify

# macOS / Linux / Git Bash
./mvnw clean verify
```

### Production Container Baseline Builds (from repository root)

```powershell
docker build -f infrastructure/docker/backend.Dockerfile -t commerceos-backend:local .
docker build -f infrastructure/docker/storefront.Dockerfile -t commerceos-storefront:local .
```

Both runtime images drop privileges and execute as non-root `UID 1001` (`commerceos` and `nextjs`).

## Current Implementation Scope

- **Completed through Phase 1A**: Monorepo workspace, backend/frontend compiling skeletons, Testcontainers context & Spring Modulith boundary verification, React 19 / Tailwind CSS v4 / Recharts / ESLint 10 peer resolution, non-root Dockerfiles, and Spring Boot `4.2.0` compatibility validation (`ADR-014`).
- **Not Yet Implemented (Phase 1B+)**: Local Docker Compose dependencies (`PostgreSQL`, `Redis`, `MinIO`, `ClamAV`), Flyway database migrations (`V001+`), shared domain kernel/outbox/audit SPI (`1C`), GitHub Actions CI (`1D`), authentication/RLS/RBAC (`2A–2D`), and commerce domain modules (`3A+`).
