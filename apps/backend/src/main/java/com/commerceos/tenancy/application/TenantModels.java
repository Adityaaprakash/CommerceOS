package com.commerceos.tenancy.application;

import java.time.Instant;
import java.util.UUID;

/**
 * Domain value objects, state enums, and provisioning/resolution contracts for multi-tenancy.
 */
public final class TenantModels {

    private TenantModels() {}

    public enum TenantStatus {
        PROVISIONING,
        ACTIVE,
        RESTRICTED,
        SUSPENDED,
        ARCHIVED
    }

    public enum DomainType {
        SUBDOMAIN,
        CUSTOM
    }

    public enum DomainStatus {
        PENDING,
        VERIFIED,
        DISCONNECTED
    }

    public enum TlsStatus {
        PENDING,
        PROVISIONING,
        ACTIVE,
        FAILED,
        REVOKED
    }

    public enum GstRegistrationType {
        UNREGISTERED,
        REGULAR,
        COMPOSITION
    }

    public record TenantRecord(
            UUID id,
            String slug,
            String name,
            TenantStatus status,
            boolean storefrontPublished,
            String timezone,
            String currency,
            String provisionKey,
            Instant createdAt,
            Instant updatedAt) {}

    public record TenantDomainRecord(
            UUID id,
            UUID tenantId,
            String normalizedHost,
            DomainType domainType,
            String challengeHash,
            DomainStatus status,
            Instant verifiedAt,
            TlsStatus tlsStatus,
            boolean primaryFlag,
            Instant createdAt,
            Instant updatedAt,
            long version,
            int challengeGeneration,
            Instant challengeExpiresAt,
            Instant challengeRotatedAt,
            int verificationAttempts,
            String lastVerificationErrorCode,
            Instant lastVerifiedCheckAt,
            boolean routingEnabled,
            Instant disconnectedAt,
            String disconnectReason,
            UUID createdByUserId,
            UUID updatedByUserId,
            UUID disconnectedByUserId) {

        public TenantDomainRecord(
                UUID id,
                UUID tenantId,
                String normalizedHost,
                DomainType domainType,
                String challengeHash,
                DomainStatus status,
                Instant verifiedAt,
                TlsStatus tlsStatus,
                boolean primaryFlag,
                Instant createdAt,
                Instant updatedAt) {
            this(
                    id,
                    tenantId,
                    normalizedHost,
                    domainType,
                    challengeHash,
                    status,
                    verifiedAt,
                    tlsStatus,
                    primaryFlag,
                    createdAt,
                    updatedAt,
                    1L,
                    challengeHash != null ? 1 : 0,
                    null,
                    null,
                    0,
                    null,
                    null,
                    status == DomainStatus.VERIFIED
                            && (domainType == DomainType.SUBDOMAIN || tlsStatus == TlsStatus.ACTIVE),
                    null,
                    null,
                    null,
                    null,
                    null);
        }
    }

    public record VerifiedDomainLookup(
            UUID tenantId,
            String tenantSlug,
            TenantStatus tenantStatus,
            boolean storefrontPublished,
            String normalizedHost,
            DomainType domainType,
            DomainStatus domainStatus,
            TlsStatus tlsStatus,
            boolean routingEnabled) {

        public VerifiedDomainLookup(
                UUID tenantId,
                String tenantSlug,
                TenantStatus tenantStatus,
                boolean storefrontPublished,
                String normalizedHost,
                DomainType domainType,
                DomainStatus domainStatus,
                TlsStatus tlsStatus) {
            this(
                    tenantId,
                    tenantSlug,
                    tenantStatus,
                    storefrontPublished,
                    normalizedHost,
                    domainType,
                    domainStatus,
                    tlsStatus,
                    domainStatus == DomainStatus.VERIFIED
                            && (domainType == DomainType.SUBDOMAIN || tlsStatus == TlsStatus.ACTIVE));
        }
    }

    public record ProvisionTenantCommand(
            String provisionKey,
            String slug,
            String name,
            String timezone,
            String supportEmail,
            String legalName,
            String brandTagline) {

        public ProvisionTenantCommand(
                String provisionKey, String slug, String name, String timezone, String supportEmail, String legalName) {
            this(provisionKey, slug, name, timezone, supportEmail, legalName, null);
        }
    }

    public record ProvisionTenantResult(
            UUID tenantId,
            String slug,
            String primaryHost,
            TenantStatus status,
            boolean storefrontPublished,
            boolean idempotentReplay) {}

    public record CustomDomainChallenge(
            UUID domainId, UUID tenantId, String normalizedHost, String dnsTxtRecordName, String challengeToken) {}

    public record TlsEligibilityDecision(
            boolean eligible, String normalizedHost, UUID tenantId, TlsStatus tlsStatus, String reason) {}

    public record PublicTenantProfile(
            UUID tenantId,
            String slug,
            String displayName,
            String legalName,
            String supportEmail,
            String supportPhone,
            String grievanceOfficerName,
            String grievanceOfficerContact,
            TenantStatus status,
            boolean storefrontPublished) {}

    public record TenantTaxSettings(
            UUID tenantId,
            GstRegistrationType gstRegistrationType,
            String gstin,
            String registeredStateCode,
            boolean taxInclusivePricing,
            String fiscalSeries,
            long version,
            Instant updatedAt) {}

    public record TenantSettingsRecord(
            UUID id,
            UUID tenantId,
            String legalName,
            String supportEmail,
            String supportPhone,
            String grievanceOfficerName,
            String grievanceOfficerContact,
            GstRegistrationType gstRegistrationType,
            String gstin,
            String registeredStateCode,
            boolean taxInclusivePricing,
            String fiscalSeries,
            long shippingSettingsVersion,
            int reservationTtlMinutes,
            boolean codEnabled,
            long version,
            Instant createdAt,
            Instant updatedAt) {}
}
