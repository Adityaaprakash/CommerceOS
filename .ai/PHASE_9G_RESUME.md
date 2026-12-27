# CommerceOS — Phase 9G Recovery Record

Last updated: 2026-12-27T13:29:00+05:30

## Current State

- **Active checkpoint:** `9G.4` (`LOCAL_VERIFICATION_COMPLETE` — running workspace gates before commit/push/CI)
- **Last verified commit / `origin/main`:** `fce8fba123f92f4e53c15d1d0b48c9569de4680a` (Phase `9G.3`, CI `52072194456` **`5/5` passed**)
- **Docker:** Linux Engine `29.9.3`; `commerceos-postgres` (`5432`), `commerceos-redis` (`6379`), `commerceos-minio` (`9000/9001`) healthy
- **Previous completed checkpoints:** `9G.1` (`874f6a9`/`52063994001` `5/5`), `9G.2` (`c5da211`/`52068145917` `5/5`), `9G.3` (`fce8fba`/`52072194456` `5/5`)
- **9G.4 verified:** `MerchantAuditIntegrationTests` (`1/1`), `StaffInvitationIntegrationTests` + `WorkspaceRbacAndLastOwnerIntegrationTests` + `ModularArchitectureTests` + `RbacPermissionMatrixUnitTests` (`112/112`), `OpenApiContractSyncTest` (`1/1`), Spotless & Checkstyle (`0` violations), `staff-audit-9g4.test.tsx` (`6/6`), `LIVE_9G4_STAFF_RBAC_AND_AUDIT_OK` (`5/5` 5-tag axe `0`, `8/8` widths `0` overflow, `0` leaked tokens/emails, persistent PG untouched), visual QA inspected (`9g4-staff-{desktop,mobile}.png`, `9g4-audit-{desktop,mobile}.png`)

## Next Action

Run `prettier --write`, full workspace gates (`format:check`, `peers check`, `typecheck`, `lint`, `test`, `build`, `audit --audit-level=high`, `openapi:check`, `git diff --check`), commit `feat(merchant): implement phase 9g4 staff management permissions and audit viewer`, push `origin/main`, verify **`5/5` remote CI**, then begin **`9G.5`**.

## External Open Gates (Preserved)

- `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, prod KMS/S3/email infra, field Core Web Vitals, Razorpay iframe a11y, guest lost-response recovery, Phase `10D`/`10E` entitlements, `1 low | 1 moderate` npm advisories.
