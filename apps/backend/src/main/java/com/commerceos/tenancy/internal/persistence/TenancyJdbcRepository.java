package com.commerceos.tenancy.internal.persistence;

import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.DomainStatus;
import com.commerceos.tenancy.application.TenantModels.DomainType;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantSettingsRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TlsStatus;
import com.commerceos.tenancy.application.TenantModels.VerifiedDomainLookup;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC repository for multi-tenant registry, reserved subdomains, domain verification/TLS state,
 * RLS-protected tenant settings and onboarding state, platform idempotency records, and
 * {@code rls_lookup_owner SECURITY DEFINER} verified-domain resolution.
 */
@Repository
public class TenancyJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public TenancyJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record IdempotencyRecord(
            UUID id, String requestHash, UUID resourceId, String responseState, Instant expiresAt, UUID actorUserId) {
        public IdempotencyRecord(
                UUID id, String requestHash, UUID resourceId, String responseState, Instant expiresAt) {
            this(id, requestHash, resourceId, responseState, expiresAt, null);
        }
    }

    public boolean tryReservePlatformIdempotency(
            UUID id,
            String actorScope,
            String operation,
            String keyHash,
            String requestHash,
            Instant expiresAt,
            Instant now) {
        return tryReservePlatformIdempotency(id, actorScope, operation, keyHash, requestHash, expiresAt, now, null);
    }

    public boolean tryReservePlatformIdempotency(
            UUID id,
            String actorScope,
            String operation,
            String keyHash,
            String requestHash,
            Instant expiresAt,
            Instant now,
            UUID actorUserId) {
        int rows = jdbcClient
                .sql("""
                        INSERT INTO public.platform_idempotency_records (
                            id, actor_scope, operation, key_hash, request_hash, resource_id,
                            response_state, expires_at, created_at, actor_user_id
                        ) VALUES (
                            :id, :actorScope, :operation, :keyHash, :requestHash, NULL,
                            'IN_PROGRESS', :expiresAt, :now, :actorUserId
                        )
                        ON CONFLICT (actor_scope, operation, key_hash) DO NOTHING
                        """)
                .param("id", id)
                .param("actorScope", actorScope)
                .param("operation", operation)
                .param("keyHash", keyHash)
                .param("requestHash", requestHash)
                .param("expiresAt", toUtcOffset(expiresAt))
                .param("now", toUtcOffset(now))
                .param("actorUserId", actorUserId)
                .update();
        return rows == 1;
    }

    public Optional<IdempotencyRecord> lockPlatformIdempotency(String actorScope, String operation, String keyHash) {
        return jdbcClient
                .sql("""
                        SELECT id, request_hash, resource_id, response_state, expires_at, actor_user_id
                        FROM public.platform_idempotency_records
                        WHERE actor_scope = :actorScope
                          AND operation = :operation
                          AND key_hash = :keyHash
                        FOR UPDATE
                        """)
                .param("actorScope", actorScope)
                .param("operation", operation)
                .param("keyHash", keyHash)
                .query((rs, rowNum) -> new IdempotencyRecord(
                        rs.getObject("id", UUID.class),
                        rs.getString("request_hash"),
                        rs.getObject("resource_id", UUID.class),
                        rs.getString("response_state"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("actor_user_id", UUID.class)))
                .optional();
    }

    public record SignupIntentRecord(
            UUID id,
            UUID merchantUserId,
            String normalizedSubdomain,
            String storeDisplayName,
            Instant termsAcceptedAt,
            String status,
            UUID provisionedTenantId,
            Instant expiresAt) {}

    public Optional<IdempotencyRecord> findPlatformIdempotency(String actorScope, String operation, String keyHash) {
        return jdbcClient
                .sql("""
                        SELECT id, request_hash, resource_id, response_state, expires_at, actor_user_id
                        FROM public.platform_idempotency_records
                        WHERE actor_scope = :actorScope
                          AND operation = :operation
                          AND key_hash = :keyHash
                        """)
                .param("actorScope", actorScope)
                .param("operation", operation)
                .param("keyHash", keyHash)
                .query((rs, rowNum) -> new IdempotencyRecord(
                        rs.getObject("id", UUID.class),
                        rs.getString("request_hash"),
                        rs.getObject("resource_id", UUID.class),
                        rs.getString("response_state"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("actor_user_id", UUID.class)))
                .optional();
    }

    public Optional<SignupIntentRecord> findLatestPendingSignupIntent(UUID merchantUserId, Instant now) {
        return jdbcClient
                .sql("""
                        SELECT id, merchant_user_id, normalized_subdomain, store_display_name,
                               terms_accepted_at, status, provisioned_tenant_id, expires_at
                        FROM public.merchant_signup_intents
                        WHERE merchant_user_id = :merchantUserId
                          AND status = 'PENDING_VERIFICATION'
                          AND expires_at > :now
                        ORDER BY created_at DESC, id DESC
                        LIMIT 1
                        """)
                .param("merchantUserId", merchantUserId)
                .param("now", toUtcOffset(now))
                .query(TenancyJdbcRepository::mapSignupIntent)
                .optional();
    }

    public Optional<SignupIntentRecord> findPendingSignupIntentForSubdomain(
            UUID merchantUserId, String normalizedSubdomain, Instant now) {
        return jdbcClient
                .sql("""
                        SELECT id, merchant_user_id, normalized_subdomain, store_display_name,
                               terms_accepted_at, status, provisioned_tenant_id, expires_at
                        FROM public.merchant_signup_intents
                        WHERE merchant_user_id = :merchantUserId
                          AND normalized_subdomain = :normalizedSubdomain
                          AND status = 'PENDING_VERIFICATION'
                          AND expires_at > :now
                        ORDER BY created_at DESC, id DESC
                        LIMIT 1
                        """)
                .param("merchantUserId", merchantUserId)
                .param("normalizedSubdomain", normalizedSubdomain)
                .param("now", toUtcOffset(now))
                .query(TenancyJdbcRepository::mapSignupIntent)
                .optional();
    }

    public void markSignupIntentsCompleted(
            UUID merchantUserId, String normalizedSubdomain, UUID primaryIntentId, UUID tenantId, Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        if (primaryIntentId != null) {
            jdbcClient
                    .sql("""
                            UPDATE public.merchant_signup_intents
                            SET status = 'COMPLETED',
                                provisioned_tenant_id = :tenantId,
                                updated_at = :now
                            WHERE id = :intentId
                              AND merchant_user_id = :merchantUserId
                              AND status = 'PENDING_VERIFICATION'
                            """)
                    .param("intentId", primaryIntentId)
                    .param("merchantUserId", merchantUserId)
                    .param("tenantId", tenantId)
                    .param("now", utcNow)
                    .update();
        }
        jdbcClient
                .sql("""
                        UPDATE public.merchant_signup_intents
                        SET status = 'SUPERSEDED',
                            updated_at = :now
                        WHERE merchant_user_id = :merchantUserId
                          AND normalized_subdomain = :normalizedSubdomain
                          AND status = 'PENDING_VERIFICATION'
                        """)
                .param("merchantUserId", merchantUserId)
                .param("normalizedSubdomain", normalizedSubdomain)
                .param("now", utcNow)
                .update();
    }

    private static SignupIntentRecord mapSignupIntent(ResultSet rs, int rowNum) throws SQLException {
        return new SignupIntentRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_user_id", UUID.class),
                rs.getString("normalized_subdomain"),
                rs.getString("store_display_name"),
                rs.getObject("terms_accepted_at", OffsetDateTime.class).toInstant(),
                rs.getString("status"),
                rs.getObject("provisioned_tenant_id", UUID.class),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant());
    }

    public void insertSignupIntent(
            UUID id,
            UUID merchantUserId,
            String normalizedSubdomain,
            String storeDisplayName,
            Instant termsAcceptedAt,
            String signupKeyHash,
            Instant expiresAt,
            Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.merchant_signup_intents (
                            id, merchant_user_id, normalized_subdomain, store_display_name,
                            terms_accepted_at, signup_key_hash, status, provisioned_tenant_id,
                            expires_at, created_at, updated_at
                        ) VALUES (
                            :id, :merchantUserId, :normalizedSubdomain, :storeDisplayName,
                            :termsAcceptedAt, :signupKeyHash, 'PENDING_VERIFICATION', NULL,
                            :expiresAt, :now, :now
                        )
                        """)
                .param("id", id)
                .param("merchantUserId", merchantUserId)
                .param("normalizedSubdomain", normalizedSubdomain)
                .param("storeDisplayName", storeDisplayName)
                .param("termsAcceptedAt", toUtcOffset(termsAcceptedAt))
                .param("signupKeyHash", signupKeyHash)
                .param("expiresAt", toUtcOffset(expiresAt))
                .param("now", utcNow)
                .update();
    }

    public void completePlatformIdempotency(UUID id, UUID resourceId, String responseState) {
        jdbcClient
                .sql("""
                        UPDATE public.platform_idempotency_records
                        SET resource_id = :resourceId,
                            response_state = :responseState
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("resourceId", resourceId)
                .param("responseState", responseState)
                .update();
    }

    public int purgeExpiredPlatformIdempotency(Instant now, Instant cutoff, int batchSize) {
        Integer count = jdbcClient
                .sql(
                        "SELECT public.purge_expired_platform_idempotency_records(CAST(:now AS timestamptz), CAST(:cutoff AS timestamptz), :batchSize)")
                .param("now", toUtcOffset(now))
                .param("cutoff", toUtcOffset(cutoff))
                .param("batchSize", batchSize)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    public boolean isSubdomainReserved(String slug) {
        Boolean exists = jdbcClient
                .sql("SELECT EXISTS (SELECT 1 FROM public.reserved_subdomains WHERE slug = :slug)")
                .param("slug", slug)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public void insertTenant(
            UUID tenantId,
            String slug,
            String name,
            TenantStatus status,
            boolean storefrontPublished,
            String timezone,
            String provisionKey,
            Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.tenants (
                            id, slug, name, status, storefront_published, timezone, currency,
                            provision_key, created_at, updated_at
                        ) VALUES (
                            :id, :slug, :name, :status, :published, :timezone, 'INR',
                            :provisionKey, :now, :now
                        )
                        """)
                .param("id", tenantId)
                .param("slug", slug)
                .param("name", name)
                .param("status", status.name())
                .param("published", storefrontPublished)
                .param("timezone", timezone)
                .param("provisionKey", provisionKey)
                .param("now", utcNow)
                .update();
    }

    public void insertReservedSubdomain(UUID tenantId, String slug, String reason, Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.reserved_subdomains (
                            slug, original_tenant_id, reserved_reason, recoverable_via_kyc,
                            created_at, updated_at
                        ) VALUES (
                            :slug, :tenantId, :reason, false, :now, :now
                        )
                        """)
                .param("slug", slug)
                .param("tenantId", tenantId)
                .param("reason", reason)
                .param("now", utcNow)
                .update();
    }

    public void updateReservedSubdomainReason(UUID tenantId, String reason, Instant now) {
        jdbcClient
                .sql("""
                        UPDATE public.reserved_subdomains
                        SET reserved_reason = :reason,
                            updated_at = :now
                        WHERE original_tenant_id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .param("reason", reason)
                .param("now", toUtcOffset(now))
                .update();
    }

    public void insertTenantDomain(
            UUID domainId,
            UUID tenantId,
            String normalizedHost,
            DomainType domainType,
            String challengeHash,
            DomainStatus status,
            Instant verifiedAt,
            TlsStatus tlsStatus,
            boolean primaryFlag,
            Instant now) {
        boolean routingEnabled = status == DomainStatus.VERIFIED
                && (domainType == DomainType.SUBDOMAIN || tlsStatus == TlsStatus.ACTIVE);
        int challengeGeneration = (domainType == DomainType.CUSTOM && challengeHash != null) ? 1 : 0;
        insertTenantDomain(
                domainId,
                tenantId,
                normalizedHost,
                domainType,
                challengeHash,
                challengeGeneration,
                null,
                status,
                verifiedAt,
                tlsStatus,
                primaryFlag,
                routingEnabled,
                null,
                now);
    }

    public void insertTenantDomain(
            UUID domainId,
            UUID tenantId,
            String normalizedHost,
            DomainType domainType,
            String challengeHash,
            int challengeGeneration,
            Instant challengeExpiresAt,
            DomainStatus status,
            Instant verifiedAt,
            TlsStatus tlsStatus,
            boolean primaryFlag,
            boolean routingEnabled,
            UUID createdByUserId,
            Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.tenant_domains (
                            id, tenant_id, normalized_host, domain_type, challenge_hash,
                            challenge_generation, challenge_expires_at, status,
                            verified_at, tls_status, primary_flag, routing_enabled,
                            version, verification_attempts, created_by_user_id, updated_by_user_id,
                            created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :host, :domainType, :challengeHash,
                            :challengeGeneration, :challengeExpiresAt, :status,
                            :verifiedAt, :tlsStatus, :primaryFlag, :routingEnabled,
                            1, 0, :createdByUserId, :createdByUserId,
                            :now, :now
                        )
                        """)
                .param("id", domainId)
                .param("tenantId", tenantId)
                .param("host", normalizedHost)
                .param("domainType", domainType.name())
                .param("challengeHash", challengeHash)
                .param("challengeGeneration", challengeGeneration)
                .param("challengeExpiresAt", toUtcOffset(challengeExpiresAt))
                .param("status", status.name())
                .param("verifiedAt", toUtcOffset(verifiedAt))
                .param("tlsStatus", tlsStatus.name())
                .param("primaryFlag", primaryFlag)
                .param("routingEnabled", routingEnabled)
                .param("createdByUserId", createdByUserId)
                .param("now", utcNow)
                .update();
    }

    public void insertTenantSettings(
            UUID settingsId,
            UUID tenantId,
            String legalName,
            String supportEmail,
            GstRegistrationType gstType,
            String brandDefaultsJson,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.tenant_settings (
                            id, tenant_id, legal_name, support_email, gst_registration_type,
                            tax_inclusive_pricing, fiscal_series, shipping_settings_version,
                            brand_defaults, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :legalName, :supportEmail, :gstType,
                            true, 'MAIN', 1, CAST(:brandDefaults AS jsonb), :now, :now
                        )
                        """)
                .param("id", settingsId)
                .param("tenantId", tenantId)
                .param("legalName", legalName)
                .param("supportEmail", supportEmail)
                .param("gstType", gstType.name())
                .param("brandDefaults", brandDefaultsJson)
                .param("now", utcNow)
                .update();
    }

    public void insertOnboardingState(UUID onboardingId, UUID tenantId, String checklistJson, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.onboarding_states (
                            id, tenant_id, checklist, test_checkout_verified_at,
                            live_payment_verified_at, published_at, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, CAST(:checklist AS jsonb), NULL, NULL, NULL, :now, :now
                        )
                        """)
                .param("id", onboardingId)
                .param("tenantId", tenantId)
                .param("checklist", checklistJson)
                .param("now", utcNow)
                .update();
    }

    public Optional<TenantRecord> findTenantById(UUID tenantId) {
        return jdbcClient
                .sql("SELECT * FROM public.tenants WHERE id = :tenantId")
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapTenant(rs))
                .optional();
    }

    public Optional<TenantRecord> findTenantBySlug(String slug) {
        return jdbcClient
                .sql("SELECT * FROM public.tenants WHERE slug = :slug")
                .param("slug", slug)
                .query((rs, rowNum) -> mapTenant(rs))
                .optional();
    }

    public Optional<TenantRecord> lockTenantById(UUID tenantId) {
        return jdbcClient
                .sql("SELECT * FROM public.tenants WHERE id = :tenantId FOR UPDATE")
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapTenant(rs))
                .optional();
    }

    /**
     * Acquires a PostgreSQL {@code FOR SHARE} row lock on {@code tenants} so concurrent tenant
     * suspension/archival updates ({@code FOR NO KEY UPDATE}/{@code FOR UPDATE}) serialize with
     * authorization checks while remaining compatible with concurrent SKU operations and child FK
     * {@code FOR KEY SHARE} inserts ({@code outbox_events}, {@code audit_logs}, reservations).
     */
    public Optional<TenantRecord> lockTenantForAuthorization(UUID tenantId) {
        return jdbcClient
                .sql("SELECT * FROM public.tenants WHERE id = :tenantId FOR SHARE")
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapTenant(rs))
                .optional();
    }

    public Optional<GstRegistrationType> findGstRegistrationType(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT gst_registration_type FROM public.tenant_settings WHERE tenant_id = :tenantId")
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> GstRegistrationType.valueOf(rs.getString("gst_registration_type")))
                .optional();
    }

    public Optional<TenantSettingsRecord> findTenantSettingsReadOnly(UUID tenantId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> findTenantSettings(tenantId));
    }

    public Optional<TenantSettingsRecord> findTenantSettings(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, legal_name, support_email, support_phone,
                               grievance_officer_name, grievance_officer_contact,
                               gst_registration_type, gstin, registered_state_code,
                               tax_inclusive_pricing, fiscal_series, shipping_settings_version,
                               reservation_ttl_minutes, cod_enabled, version, created_at, updated_at
                        FROM public.tenant_settings
                        WHERE tenant_id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .query(TenancyJdbcRepository::mapTenantSettings)
                .optional();
    }

    public Optional<TenantSettingsRecord> lockTenantSettings(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, legal_name, support_email, support_phone,
                               grievance_officer_name, grievance_officer_contact,
                               gst_registration_type, gstin, registered_state_code,
                               tax_inclusive_pricing, fiscal_series, shipping_settings_version,
                               reservation_ttl_minutes, cod_enabled, version, created_at, updated_at
                        FROM public.tenant_settings
                        WHERE tenant_id = :tenantId
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .query(TenancyJdbcRepository::mapTenantSettings)
                .optional();
    }

    public int updateTenantSettingsWithVersion(TenantSettingsRecord updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.tenant_settings
                        SET legal_name = :legalName,
                            support_email = :supportEmail,
                            support_phone = :supportPhone,
                            grievance_officer_name = :grievanceOfficerName,
                            grievance_officer_contact = :grievanceOfficerContact,
                            gst_registration_type = :gstRegistrationType,
                            gstin = :gstin,
                            registered_state_code = :registeredStateCode,
                            tax_inclusive_pricing = :taxInclusivePricing,
                            fiscal_series = :fiscalSeries,
                            reservation_ttl_minutes = :reservationTtlMinutes,
                            cod_enabled = :codEnabled,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND version = :expectedVersion
                        """)
                .param("tenantId", updated.tenantId())
                .param("legalName", updated.legalName())
                .param("supportEmail", updated.supportEmail())
                .param("supportPhone", updated.supportPhone())
                .param("grievanceOfficerName", updated.grievanceOfficerName())
                .param("grievanceOfficerContact", updated.grievanceOfficerContact())
                .param("gstRegistrationType", updated.gstRegistrationType().name())
                .param("gstin", updated.gstin())
                .param("registeredStateCode", updated.registeredStateCode())
                .param("taxInclusivePricing", updated.taxInclusivePricing())
                .param("fiscalSeries", updated.fiscalSeries())
                .param("reservationTtlMinutes", updated.reservationTtlMinutes())
                .param("codEnabled", updated.codEnabled())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public void fillMissingDemoDisclosuresIfBlank(
            UUID tenantId,
            String supportPhone,
            String grievanceOfficerName,
            String grievanceOfficerContact,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("""
                        UPDATE public.tenant_settings
                        SET support_phone = COALESCE(NULLIF(btrim(support_phone), ''), :supportPhone),
                            grievance_officer_name = COALESCE(
                                NULLIF(btrim(grievance_officer_name), ''), :grievanceOfficerName),
                            grievance_officer_contact = COALESCE(
                                NULLIF(btrim(grievance_officer_contact), ''), :grievanceOfficerContact),
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND (
                              NULLIF(btrim(support_phone), '') IS NULL
                              OR NULLIF(btrim(grievance_officer_name), '') IS NULL
                              OR NULLIF(btrim(grievance_officer_contact), '') IS NULL
                          )
                        """)
                .param("tenantId", tenantId)
                .param("supportPhone", supportPhone)
                .param("grievanceOfficerName", grievanceOfficerName)
                .param("grievanceOfficerContact", grievanceOfficerContact)
                .param("updatedAt", toUtcOffset(now))
                .update();
    }

    public Optional<Integer> findReservationTtlMinutes(UUID tenantId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT reservation_ttl_minutes FROM public.tenant_settings WHERE tenant_id = :tenantId")
                        .param("tenantId", tenantId)
                        .query(Integer.class)
                        .optional());
    }

    public void updateReservationTtlMinutes(UUID tenantId, int ttlMinutes) {
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                tenantId,
                () -> jdbcClient
                        .sql("""
                                UPDATE public.tenant_settings
                                SET reservation_ttl_minutes = :ttlMinutes
                                WHERE tenant_id = :tenantId
                                """)
                        .param("tenantId", tenantId)
                        .param("ttlMinutes", ttlMinutes)
                        .update());
    }

    public Optional<PublicTenantProfile> findPublicTenantProfile(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT t.id AS tenant_id,
                               t.slug,
                               t.name AS display_name,
                               t.status,
                               t.storefront_published,
                               ts.legal_name,
                               ts.support_email,
                               ts.support_phone,
                               ts.grievance_officer_name,
                               ts.grievance_officer_contact
                        FROM public.tenants t
                        LEFT JOIN public.tenant_settings ts ON ts.tenant_id = t.id
                        WHERE t.id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> new PublicTenantProfile(
                        rs.getObject("tenant_id", UUID.class),
                        rs.getString("slug"),
                        rs.getString("display_name"),
                        rs.getString("legal_name"),
                        rs.getString("support_email"),
                        rs.getString("support_phone"),
                        rs.getString("grievance_officer_name"),
                        rs.getString("grievance_officer_contact"),
                        TenantStatus.valueOf(rs.getString("status")),
                        rs.getBoolean("storefront_published")))
                .optional();
    }

    public Optional<TenantDomainRecord> findDomainById(UUID domainId) {
        return jdbcClient
                .sql("SELECT * FROM public.tenant_domains WHERE id = :domainId")
                .param("domainId", domainId)
                .query((rs, rowNum) -> mapDomain(rs))
                .optional();
    }

    public Optional<TenantDomainRecord> findDomainByIdForTenant(UUID tenantId, UUID domainId) {
        return jdbcClient
                .sql("SELECT * FROM public.tenant_domains WHERE id = :domainId AND tenant_id = :tenantId")
                .param("domainId", domainId)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapDomain(rs))
                .optional();
    }

    public List<TenantDomainRecord> listDomainsByTenant(UUID tenantId) {
        return jdbcClient
                .sql("""
                        SELECT * FROM public.tenant_domains
                        WHERE tenant_id = :tenantId
                        ORDER BY primary_flag DESC,
                                 CASE WHEN domain_type = 'SUBDOMAIN' THEN 0 ELSE 1 END,
                                 created_at DESC,
                                 id DESC
                        """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapDomain(rs))
                .list();
    }

    public long countNonDisconnectedCustomDomains(UUID tenantId) {
        Long count = jdbcClient
                .sql("""
                        SELECT count(*) FROM public.tenant_domains
                        WHERE tenant_id = :tenantId
                          AND domain_type = 'CUSTOM'
                          AND status <> 'DISCONNECTED'
                        """)
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();
        return count == null ? 0L : count;
    }

    public Optional<TenantDomainRecord> lockDomainById(UUID domainId) {
        return jdbcClient
                .sql("SELECT * FROM public.tenant_domains WHERE id = :domainId FOR UPDATE")
                .param("domainId", domainId)
                .query((rs, rowNum) -> mapDomain(rs))
                .optional();
    }

    public Optional<TenantDomainRecord> lockDomainByIdForTenant(UUID tenantId, UUID domainId) {
        return jdbcClient
                .sql("SELECT * FROM public.tenant_domains WHERE id = :domainId AND tenant_id = :tenantId FOR UPDATE")
                .param("domainId", domainId)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapDomain(rs))
                .optional();
    }

    public Optional<TenantDomainRecord> findPrimaryVerifiedDomain(UUID tenantId) {
        return jdbcClient
                .sql("""
                        SELECT * FROM public.tenant_domains
                        WHERE tenant_id = :tenantId
                          AND primary_flag = true
                          AND status = 'VERIFIED'
                        """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapDomain(rs))
                .optional();
    }

    public Optional<VerifiedDomainLookup> resolveVerifiedDomainViaLookupFn(String normalizedHost) {
        return jdbcClient
                .sql("SELECT * FROM public.resolve_verified_domain(:host)")
                .param("host", normalizedHost)
                .query((rs, rowNum) -> new VerifiedDomainLookup(
                        rs.getObject("tenant_id", UUID.class),
                        rs.getString("tenant_slug"),
                        TenantStatus.valueOf(rs.getString("tenant_status")),
                        rs.getBoolean("storefront_published"),
                        rs.getString("normalized_host"),
                        DomainType.valueOf(rs.getString("domain_type")),
                        DomainStatus.valueOf(rs.getString("domain_status")),
                        TlsStatus.valueOf(rs.getString("tls_status")),
                        rs.getBoolean("routing_enabled")))
                .optional();
    }

    public void updateStorefrontPublished(UUID tenantId, boolean published, Instant now) {
        jdbcClient
                .sql("""
                        UPDATE public.tenants
                        SET storefront_published = :published,
                            updated_at = :now
                        WHERE id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .param("published", published)
                .param("now", toUtcOffset(now))
                .update();
    }

    public void updateOnboardingPublishedAt(UUID tenantId, Instant publishedAt, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("""
                        UPDATE public.onboarding_states
                        SET published_at = :publishedAt,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .param("publishedAt", toUtcOffset(publishedAt))
                .param("now", toUtcOffset(now))
                .update();
    }

    public void updateTenantStatus(UUID tenantId, TenantStatus status, boolean storefrontPublished, Instant now) {
        jdbcClient
                .sql("""
                        UPDATE public.tenants
                        SET status = :status,
                            storefront_published = :published,
                            updated_at = :now
                        WHERE id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .param("status", status.name())
                .param("published", storefrontPublished)
                .param("now", toUtcOffset(now))
                .update();
    }

    /**
     * Atomically transitions an {@code ACTIVE} tenant to {@code RESTRICTED} when billing grace or
     * subscription coverage expires, strictly preserving {@code storefront_published} and existing data.
     */
    public boolean transitionTenantToRestrictedIfActive(UUID tenantId, Instant now) {
        int updated = jdbcClient
                .sql("""
                        UPDATE public.tenants
                        SET status = 'RESTRICTED',
                            updated_at = :now
                        WHERE id = :tenantId
                          AND status = 'ACTIVE'
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .update();
        return updated == 1;
    }

    /**
     * Atomically restores a {@code RESTRICTED} tenant to {@code ACTIVE} upon verified payment
     * recovery, never mutating {@code SUSPENDED} or {@code ARCHIVED} tenants and preserving
     * {@code storefront_published}.
     */
    public boolean restoreTenantActiveFromRestrictedIfEligible(UUID tenantId, Instant now) {
        int updated = jdbcClient
                .sql("""
                        UPDATE public.tenants
                        SET status = 'ACTIVE',
                            updated_at = :now
                        WHERE id = :tenantId
                          AND status = 'RESTRICTED'
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .update();
        return updated == 1;
    }

    public void markDomainVerified(UUID domainId, Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient.sql("""
                        UPDATE public.tenant_domains
                        SET status = 'VERIFIED',
                            verified_at = :now,
                            last_verified_check_at = :now,
                            last_verification_error_code = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :domainId
                        """).param("domainId", domainId).param("now", utcNow).update();
    }

    public int rotateDomainChallenge(
            UUID tenantId,
            UUID domainId,
            long expectedVersion,
            int nextGeneration,
            String challengeHash,
            Instant expiresAt,
            UUID actorUserId,
            Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        return jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET challenge_hash = :challengeHash,
                            challenge_generation = :nextGeneration,
                            challenge_expires_at = :expiresAt,
                            challenge_rotated_at = :now,
                            last_verification_error_code = NULL,
                            version = version + 1,
                            updated_by_user_id = :actorUserId,
                            updated_at = :now
                        WHERE id = :domainId
                          AND tenant_id = :tenantId
                          AND domain_type = 'CUSTOM'
                          AND status = 'PENDING'
                          AND version = :expectedVersion
                        """)
                .param("challengeHash", challengeHash)
                .param("nextGeneration", nextGeneration)
                .param("expiresAt", toUtcOffset(expiresAt))
                .param("actorUserId", actorUserId)
                .param("domainId", domainId)
                .param("tenantId", tenantId)
                .param("expectedVersion", expectedVersion)
                .param("now", utcNow)
                .update();
    }

    public int markCustomDomainVerified(
            UUID tenantId, UUID domainId, long expectedVersion, int expectedGeneration, UUID actorUserId, Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        return jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET status = 'VERIFIED',
                            verified_at = :now,
                            last_verified_check_at = :now,
                            last_verification_error_code = NULL,
                            challenge_hash = NULL,
                            routing_enabled = false,
                            verification_attempts = verification_attempts + 1,
                            version = version + 1,
                            updated_by_user_id = :actorUserId,
                            updated_at = :now
                        WHERE id = :domainId
                          AND tenant_id = :tenantId
                          AND domain_type = 'CUSTOM'
                          AND status = 'PENDING'
                          AND version = :expectedVersion
                          AND challenge_generation = :expectedGeneration
                        """)
                .param("actorUserId", actorUserId)
                .param("domainId", domainId)
                .param("tenantId", tenantId)
                .param("expectedVersion", expectedVersion)
                .param("expectedGeneration", expectedGeneration)
                .param("now", utcNow)
                .update();
    }

    public int recordDomainVerificationFailure(
            UUID tenantId,
            UUID domainId,
            long expectedVersion,
            int expectedGeneration,
            String errorCode,
            UUID actorUserId,
            Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        return jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET verification_attempts = verification_attempts + 1,
                            last_verification_error_code = :errorCode,
                            last_verified_check_at = :now,
                            version = version + 1,
                            updated_by_user_id = :actorUserId,
                            updated_at = :now
                        WHERE id = :domainId
                          AND tenant_id = :tenantId
                          AND domain_type = 'CUSTOM'
                          AND status = 'PENDING'
                          AND version = :expectedVersion
                          AND challenge_generation = :expectedGeneration
                        """)
                .param("errorCode", errorCode)
                .param("actorUserId", actorUserId)
                .param("domainId", domainId)
                .param("tenantId", tenantId)
                .param("expectedVersion", expectedVersion)
                .param("expectedGeneration", expectedGeneration)
                .param("now", utcNow)
                .update();
    }

    public void clearPrimaryFlags(UUID tenantId, Instant now) {
        jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET primary_flag = false,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND primary_flag = true
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .update();
    }

    public void setDomainPrimaryFlag(UUID domainId, boolean primaryFlag, Instant now) {
        jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET primary_flag = :primaryFlag,
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :domainId
                        """)
                .param("domainId", domainId)
                .param("primaryFlag", primaryFlag)
                .param("now", toUtcOffset(now))
                .update();
    }

    public void updateDomainTlsStatus(UUID domainId, TlsStatus tlsStatus, boolean routingEnabled, Instant now) {
        jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET tls_status = :tlsStatus,
                            routing_enabled = :routingEnabled,
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :domainId
                        """)
                .param("domainId", domainId)
                .param("tlsStatus", tlsStatus.name())
                .param("routingEnabled", routingEnabled)
                .param("now", toUtcOffset(now))
                .update();
    }

    public void updateDomainTlsStatus(UUID domainId, TlsStatus tlsStatus, Instant now) {
        updateDomainTlsStatus(domainId, tlsStatus, tlsStatus == TlsStatus.ACTIVE, now);
    }

    public int updateVerifiedDomainTlsStatusAtomically(
            UUID tenantId,
            UUID domainId,
            String normalizedHost,
            long expectedVersion,
            TlsStatus tlsStatus,
            boolean routingEnabled,
            Instant now) {
        return jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET tls_status = :tlsStatus,
                            routing_enabled = :routingEnabled,
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :domainId
                          AND tenant_id = :tenantId
                          AND normalized_host = :normalizedHost
                          AND status = 'VERIFIED'
                          AND version = :expectedVersion
                        """)
                .param("tlsStatus", tlsStatus.name())
                .param("routingEnabled", routingEnabled)
                .param("now", toUtcOffset(now))
                .param("domainId", domainId)
                .param("tenantId", tenantId)
                .param("normalizedHost", normalizedHost)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public void disconnectDomain(UUID domainId, Instant now) {
        jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET status = 'DISCONNECTED',
                            tls_status = 'REVOKED',
                            primary_flag = false,
                            routing_enabled = false,
                            challenge_hash = NULL,
                            disconnected_at = :now,
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :domainId
                        """)
                .param("domainId", domainId)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int disconnectCustomDomainAtomically(
            UUID tenantId, UUID domainId, long expectedVersion, String reason, UUID actorUserId, Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        return jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET status = 'DISCONNECTED',
                            tls_status = 'REVOKED',
                            primary_flag = false,
                            routing_enabled = false,
                            challenge_hash = NULL,
                            challenge_expires_at = NULL,
                            disconnected_at = :now,
                            disconnect_reason = :reason,
                            disconnected_by_user_id = :actorUserId,
                            updated_by_user_id = :actorUserId,
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :domainId
                          AND tenant_id = :tenantId
                          AND domain_type = 'CUSTOM'
                          AND status <> 'DISCONNECTED'
                          AND version = :expectedVersion
                        """)
                .param("domainId", domainId)
                .param("tenantId", tenantId)
                .param("expectedVersion", expectedVersion)
                .param("reason", reason)
                .param("actorUserId", actorUserId)
                .param("now", utcNow)
                .update();
    }

    public Optional<TenantDomainRecord> findVerifiedSubdomainForTenant(UUID tenantId) {
        return jdbcClient
                .sql("""
                        SELECT * FROM public.tenant_domains
                        WHERE tenant_id = :tenantId
                          AND domain_type = 'SUBDOMAIN'
                          AND status = 'VERIFIED'
                        LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapDomain(rs))
                .optional();
    }

    public void promoteSubdomainPrimaryById(UUID tenantId, UUID domainId, UUID actorUserId, Instant now) {
        jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET primary_flag = true,
                            updated_by_user_id = :actorUserId,
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :domainId
                          AND tenant_id = :tenantId
                          AND domain_type = 'SUBDOMAIN'
                          AND status = 'VERIFIED'
                        """)
                .param("domainId", domainId)
                .param("tenantId", tenantId)
                .param("actorUserId", actorUserId)
                .param("now", toUtcOffset(now))
                .update();
    }

    public void disconnectTenantDomains(UUID tenantId, Instant now) {
        jdbcClient
                .sql("""
                        UPDATE public.tenant_domains
                        SET status = 'DISCONNECTED',
                            tls_status = 'REVOKED',
                            primary_flag = false,
                            routing_enabled = false,
                            challenge_hash = NULL,
                            disconnected_at = :now,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND status <> 'DISCONNECTED'
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .update();
    }

    public List<UUID> findPollableTenantIds(int limit, UUID afterTenantId) {
        if (afterTenantId == null) {
            return jdbcClient.sql("""
                            SELECT id
                            FROM public.tenants
                            WHERE status IN ('ACTIVE', 'RESTRICTED')
                            ORDER BY id ASC
                            LIMIT :limit
                            """).param("limit", limit).query(UUID.class).list();
        }
        return jdbcClient
                .sql("""
                        SELECT id
                        FROM public.tenants
                        WHERE status IN ('ACTIVE', 'RESTRICTED')
                          AND id > :afterTenantId
                        ORDER BY id ASC
                        LIMIT :limit
                        """)
                .param("afterTenantId", afterTenantId)
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    public List<UUID> findContinuityTenantIds(int limit, UUID afterTenantId) {
        if (afterTenantId == null) {
            return jdbcClient.sql("""
                            SELECT id
                            FROM public.tenants
                            WHERE status IN ('ACTIVE', 'RESTRICTED', 'SUSPENDED', 'ARCHIVED')
                            ORDER BY id ASC
                            LIMIT :limit
                            """).param("limit", limit).query(UUID.class).list();
        }
        return jdbcClient
                .sql("""
                        SELECT id
                        FROM public.tenants
                        WHERE status IN ('ACTIVE', 'RESTRICTED', 'SUSPENDED', 'ARCHIVED')
                          AND id > :afterTenantId
                        ORDER BY id ASC
                        LIMIT :limit
                        """)
                .param("afterTenantId", afterTenantId)
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    private static TenantRecord mapTenant(ResultSet rs) throws SQLException {
        return new TenantRecord(
                rs.getObject("id", UUID.class),
                rs.getString("slug"),
                rs.getString("name"),
                TenantStatus.valueOf(rs.getString("status")),
                rs.getBoolean("storefront_published"),
                rs.getString("timezone"),
                rs.getString("currency"),
                rs.getString("provision_key"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static TenantDomainRecord mapDomain(ResultSet rs) throws SQLException {
        return new TenantDomainRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("normalized_host"),
                DomainType.valueOf(rs.getString("domain_type")),
                rs.getString("challenge_hash"),
                DomainStatus.valueOf(rs.getString("status")),
                toInstantOrNull(rs.getObject("verified_at", OffsetDateTime.class)),
                TlsStatus.valueOf(rs.getString("tls_status")),
                rs.getBoolean("primary_flag"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant(),
                rs.getLong("version"),
                rs.getInt("challenge_generation"),
                toInstantOrNull(rs.getObject("challenge_expires_at", OffsetDateTime.class)),
                toInstantOrNull(rs.getObject("challenge_rotated_at", OffsetDateTime.class)),
                rs.getInt("verification_attempts"),
                rs.getString("last_verification_error_code"),
                toInstantOrNull(rs.getObject("last_verified_check_at", OffsetDateTime.class)),
                rs.getBoolean("routing_enabled"),
                toInstantOrNull(rs.getObject("disconnected_at", OffsetDateTime.class)),
                rs.getString("disconnect_reason"),
                rs.getObject("created_by_user_id", UUID.class),
                rs.getObject("updated_by_user_id", UUID.class),
                rs.getObject("disconnected_by_user_id", UUID.class));
    }

    private static Instant toInstantOrNull(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private static TenantSettingsRecord mapTenantSettings(ResultSet rs, int rowNum) throws SQLException {
        return new TenantSettingsRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("legal_name"),
                rs.getString("support_email"),
                rs.getString("support_phone"),
                rs.getString("grievance_officer_name"),
                rs.getString("grievance_officer_contact"),
                GstRegistrationType.valueOf(rs.getString("gst_registration_type")),
                rs.getString("gstin"),
                rs.getString("registered_state_code"),
                rs.getBoolean("tax_inclusive_pricing"),
                rs.getString("fiscal_series"),
                rs.getLong("shipping_settings_version"),
                rs.getInt("reservation_ttl_minutes"),
                rs.getBoolean("cod_enabled"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
