-- CommerceOS Phase 2A Security Review Remediation: Restrict Platform Recovery
-- Aligns deployed schema with DATABASE_DESIGN.md by removing the unused
-- platform_verification_tokens table: platform operator credential recovery is
-- restricted to break-glass administrative/ops procedures rather than unauthenticated email reset.

REVOKE ALL ON TABLE public.platform_verification_tokens FROM app_runtime;
DROP TABLE IF EXISTS public.platform_verification_tokens;
