# CommerceOS — Assisted Pilot Deployment Architecture (`10P.1`)

Last updated: `2026-12-27` | Target Region: **India (`ap-south-1` Mumbai or `ap-south-2` Hyderabad / Bengaluru Indian cloud region)** — subject to user approval under **`R-07`**.

> **Important:** This document defines the **minimum production architecture** for the Assisted Pilot (`1–5` pilot tenants) without Kubernetes or distributed-service sprawl. **No cloud infrastructure has been purchased, provisioned, or exposed publicly.** All prices are **unverified estimates / quote-required**.

---

## 1. Network & Service Topology

```mermaid
flowchart TD
  subgraph Internet["Public Internet (TLS 1.2/1.3 Only)"]
    Shopper["Shopper Browser"]
    Merchant["Merchant Browser"]
    Operator["Platform Operator"]
    Providers["Razorpay / Shiprocket Webhooks"]
  end

  subgraph Edge["Public Ingress Tier (HTTPS 443 -> TLS Terminated)"]
    Caddy["Caddy 2 / Cloudflare Edge + WAF\nStrips client X-Forwarded-Host & X-Internal-*"]
  end

  subgraph PrivateApp["Private Application Network (No Public IPs)"]
    Storefront["apps/storefront (Next.js standalone, UID 1001, :3000)"]
    MerchantUI["apps/merchant-dashboard (Static SPA, UID 1001, :8080)"]
    PlatformUI["apps/platform-admin (Static SPA, separate origin, optional)"]
    Api["Spring Boot API (profile: prod,api, UID 1001, :8080 | mgmt :8081 internal)"]
    Worker["Spring Boot Worker (profile: prod,worker, UID 1001, web=none)"]
    ClamAV["ClamAV 1.5.5 (:3310 internal only, freshclam enabled)"]
    Monitor["Prometheus / Alerting Scraper (internal :9090 -> scrapes :8081)"]
  end

  subgraph ManagedData["Private Managed Data & External Services (Indian Region)"]
    PG[("Managed PostgreSQL 16 (TLS + PITR)\nmigration_owner / app_runtime / rls_lookup_owner")]
    Redis[("Managed Redis 7 (TLS + AUTH)\nFail-closed rate limits & cache")]
    S3[("Private S3-Compatible Storage\n4 distinct buckets: quarantine, media, documents, exports")]
    KMS["KMS / Secret Manager\n(envelope KEKs & runtime secrets)"]
    Email["Transactional Email Provider\n(SPF/DKIM/DMARC verified sender)"]
  end

  Shopper -->|https://pilot-store.domain| Caddy
  Merchant -->|https://app.domain| Caddy
  Operator -->|https://admin.domain (VPN/IP allowlist)| Caddy
  Providers -->|https://api.domain/api/v1/webhooks/*| Caddy

  Caddy -->|"/* (verified host)"| Storefront
  Caddy -->|"/api/* (blocks /actuator, /internal)"| Api
  Caddy -->|"/* on app.domain"| MerchantUI
  Caddy -->|"on_demand_tls ask (internal)"| Api
  Storefront -->|"internal /api + HMAC X-Internal-Tenant-Host"| Api

  Api --> PG
  Api --> Redis
  Api --> S3
  Api --> ClamAV
  Api -.->|"startup secrets"| KMS

  Worker -->|"FOR UPDATE SKIP LOCKED"| PG
  Worker --> Redis
  Worker --> S3
  Worker --> ClamAV
  Worker --> Email
  Worker -.->|"outbound HTTPS"| Providers
  Monitor -->|"internal :8081/actuator/*"| Api
```

### Mandatory Public vs. Private Exposure Rules

| Component                    | Exposure                                                                           | Auth / Isolation Boundary                                                                                                |
| ---------------------------- | ---------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------ |
| **Caddy / Edge WAF**         | Public (`80` -> `443` redirect, `443` HTTPS)                                       | Strips untrusted `X-Forwarded-Host`, `X-Internal-*`; enforces HSTS, body limits, rate limits                             |
| **`storefront` (`:3000`)**   | Private (via Edge only)                                                            | Shopper cookie `__Host-cos_shopper` (`Path=/`, `Secure`, `HttpOnly`, `SameSite=Lax`); BFF signs `X-Internal-Tenant-Host` |
| **`merchant-dashboard`**     | Private static origin (`app.<domain>`)                                             | Separate origin, `__Host-cos_merchant`, `X-CSRF-Token`, explicit `X-Tenant-Id`, zero secrets in bundle                   |
| **`platform-admin`**         | Private origin (`admin.<domain>`) + VPN/IP allowlist (optional during early pilot) | Separate `__Host-cos_platform` audience; zero shared origin with merchant/shopper                                        |
| **API (`:8080`)**            | Private (Edge forwards `/api/*` only, **blocks `/internal/**`and`/actuator/**`**)  | Same-origin CORS/CSRF; webhook endpoints accept verified HMAC/`x-api-key` only                                           |
| **API Management (`:8081`)** | **Internal-only** (never mapped on public ingress/LB)                              | `/actuator/health`, `/actuator/metrics` (`show-details: never` default)                                                  |
| **Worker**                   | **Internal-only** (no HTTP listener)                                               | `web-application-type: none`, `COMMERCEOS_FLYWAY_ENABLED=false`, bounded DB pool                                         |
| **PostgreSQL (`:5432`)**     | **Private VPC / subnet only**                                                      | TLS required; `app_runtime` has zero DDL, zero `SUPERUSER`, zero `BYPASSRLS`, `80` `FORCE RLS` tables                    |
| **Redis (`:6379`)**          | **Private VPC / subnet only**                                                      | TLS + AUTH password; fail-closed rate limiters in `prod`                                                                 |
| **ClamAV (`:3310`)**         | **Private internal network only**                                                  | Zero public route; `freshclam` outbound only; `>= 2 GiB` RAM reservation                                                 |
| **S3 Buckets**               | Private IAM-scoped (`quarantine`, `documents`, `exports`, `media`)                 | Block Public Access ON for all 4 buckets; presigned URLs expire `<= 5 min` (`exports`)                                   |

---

## 2. Infrastructure Options Evaluation (India Region — No Purchase Made)

| Option                                                                                                                                                                                                                | Fit for Assisted Pilot (`1–5` tenants) | Pros                                                                                                                                | Trade-offs                                                                                                                     |
| --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------ |
| **Option A (Recommended Pilot Baseline): Single Indian-region VM (`ap-south-1` AWS Lightsail/EC2 `t3.large`/`c6i.large` or DigitalOcean `blr1` / Hetzner) + Managed PG (RDS/DO) + Managed Redis + S3 (`ap-south-1`)** | **Best fit**                           | Minimal ops complexity, no Kubernetes overhead, managed PG PITR & encrypted backups, low latency in India, clean Compose deployment | Single app host = brief restart downtime on host maintenance (acceptable for Assisted Pilot; scale via second host + LB later) |
| **Option B: AWS ECS Fargate (`ap-south-1`) + RDS PG 16 + ElastiCache Redis + S3 + AWS KMS + SES**                                                                                                                     | Strong growth target (`10+` tenants)   | Native KMS envelope integration, zero VM patching, native IAM task roles, easy horizontal scaling                                   | Higher base monthly spend and IaC setup effort than Option A for `1` pilot store                                               |
| **Option C: Self-managed PG/Redis/MinIO on a single VM**                                                                                                                                                              | **Not recommended for real money**     | Lowest invoice                                                                                                                      | Fails managed PITR, hardware-failure durability, and off-host durability expectations (`RPO<=1h`, `RTO<=4h`)                   |

---

## 3. Component-Level Monthly Cost Estimation Worksheet (Unverified — Quote Required)

> **Warning:** Zero cloud quotes have been fetched or approved. All INR/USD ranges below are rough directional planning placeholders (**QUOTE REQUIRED** before budget sign-off under `R-07`).

| Cost Category                                                                   | Pilot Sizing Basis                                                                                                    | Pricing Basis                          | Estimated Range / Month                                                                         | Notes                                                                    |
| ------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------- | -------------------------------------- | ----------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------ |
| **Compute (App VM: API + Worker + Storefront + Merchant SPA + Caddy + ClamAV)** | `4 vCPU / 8 GiB RAM` Linux VM (ClamAV uses ~`1.5–2 GiB` RSS; JVM API ~`1.5 GiB`; worker ~`1 GiB`; Next.js ~`512 MiB`) | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹3,500–₹7,500`)                                             | Size ClamAV separately if signature reloads spike RAM                    |
| **Managed PostgreSQL 16 (Single-AZ w/ PITR)**                                   | `2 vCPU / 2–4 GiB RAM`, `20–50 GiB` SSD, encrypted, PITR enabled (`7–14d` window)                                     | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹2,500–₹6,500`)                                             | Multi-AZ standby (~2x) deferred until Commercial v1                      |
| **Managed Redis 7**                                                             | `512 MiB–1 GiB`, TLS + auth, private subnet                                                                           | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹1,200–₹3,000`)                                             | Or justified private encrypted Redis w/ RPO awareness during early pilot |
| **Object Storage (4 distinct S3 buckets)**                                      | `10–50 GiB` media, invoices, evidence, exports + lifecycle rules                                                      | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹150–₹800`)                                                 | Private buckets + versioning on `documents` & `media`                    |
| **Backup Retention (Off-host PG + S3 snapshots)**                               | `7–30d` encrypted logical + PITR snapshots                                                                            | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹200–₹1,200`)                                               | Verify retention satisfies `R-05` statutory invoice rules                |
| **Internet Egress & CDN/WAF**                                                   | Low pilot traffic (`20–100 GiB/mo`); Cloudflare Free/Pro edge optional                                                | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹0–₹2,000`)                                                 | Set egress billing alert                                                 |
| **Domain & DNS**                                                                | Primary SaaS domain (`₹800–₹1,500/yr`) + optional pilot custom domain                                                 | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹100–₹300` amortized)                                       | Pending `R-01` trademark/domain purchase                                 |
| **Transactional Email (SES / Resend / Postmark)**                               | Low pilot volume (`1k–10k` emails/mo)                                                                                 | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹0–₹1,000`)                                                 | Requires custom verified domain (SPF/DKIM/DMARC)                         |
| **KMS / Secret Manager**                                                        | `2–5` KMS keys + runtime secrets                                                                                      | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹300–₹1,000`)                                               | AWS KMS `ap-south-1` or equivalent                                       |
| **Monitoring & Error Tracking (Grafana/Sentry/uptime)**                         | Pilot tier / free-to-starter tier w/ PII scrubbing                                                                    | Unverified estimate (`quote-required`) | `QUOTE_REQUIRED` (est. placeholder `₹0–₹2,500`)                                                 | Verify data residency / DPDP DPA before enabling                         |
| **Indicative Unverified Total**                                                 | Assisted Pilot (`1–5` tenants)                                                                                        | **ALL ITEMS QUOTE_REQUIRED**           | **Est. placeholder `₹8,000–₹25,800/mo`** (excluding Razorpay/Shiprocket transaction fees & GST) | Aditya must select vendor & approve budget                               |

---

## 4. Scaling Path (Without Premature Kubernetes)

1. **Pilot (`1–5` tenants):** Option A — single hardened Indian VM running Compose (`api`, `worker`, `storefront`, `merchant-dashboard`, `caddy`, `clamav`) + Managed PG (PITR) + Managed Redis + S3 + KMS.
2. **Early Growth (`5–25` tenants):** Add second stateless `api` + `storefront` replica behind managed HTTPS LB, separate `clamav` host/container, upgrade PG to Multi-AZ, enable CDN caching for public catalog/media (`private, max-age=60` headers already emitted). Note: `worker` uses `FOR UPDATE SKIP LOCKED` and lease fencing, so scaling workers horizontally is safe once DB connection pool budget is sized (`(apiReplicas * apiPoolMax) + (workerReplicas * workerPoolMax) + overhead < pgMaxConnections`).
3. **Commercial SaaS (`25+` tenants):** Evaluate managed container orchestrator (AWS ECS Fargate `ap-south-1`), PgBouncer transaction pooling (only after validating `set_config(..., true)` TX-local compatibility!), read replica for analytics rollups if needed, and Cloudflare for SaaS custom hostnames (`Phase 10C`).
