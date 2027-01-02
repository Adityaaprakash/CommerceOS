package com.commerceos.tenancy.application;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Strict request and response DTOs for merchant custom domain management
 * ({@code /api/v1/merchant/domains}).
 *
 * <p>Never exposes {@code challenge_hash}, internal DB identifiers of other tenants, or raw
 * challenge tokens after initial issuance/rotation.
 */
public final class MerchantDomainDtos {

    public static final String DNS_TXT_PREFIX = "_commerceos-challenge.";
    public static final String ENTITLEMENT_FEATURE_CUSTOM_DOMAIN = "custom_domain_enabled";
    public static final String ENTITLEMENT_STATUS_AVAILABLE = "AVAILABLE";
    public static final String ENTITLEMENT_STATUS_BLOCKED_10E = "BLOCKED_BY_PENDING_PHASE_10E";
    public static final String ENTITLEMENT_STATUS_PLAN_UPGRADE_REQUIRED = "PLAN_UPGRADE_REQUIRED";
    public static final String ENTITLEMENT_STATUS_SUBSCRIPTION_INACTIVE = "SUBSCRIPTION_INACTIVE";

    private MerchantDomainDtos() {}

    public record RegisterCustomDomainRequest(
            @NotBlank(message = "Hostname is required.")
            @Size(max = 255, message = "Hostname must not exceed 255 characters.")
            String hostname) {}

    public record TenantDomainResponse(
            UUID id,
            String normalizedHost,
            String domainType,
            String status,
            String tlsStatus,
            boolean primary,
            boolean permanent,
            boolean removable,
            boolean routingEnabled,
            long version,
            int challengeGeneration,
            Instant challengeExpiresAt,
            String dnsTxtRecordName,
            Instant verifiedAt,
            Instant lastVerifiedCheckAt,
            String lastVerificationErrorCode,
            int verificationAttempts,
            Instant disconnectedAt,
            String disconnectReason,
            Instant createdAt,
            Instant updatedAt) {}

    public record TenantDomainListResponse(
            String permanentSubdomain, String customDomainEntitlementStatus, List<TenantDomainResponse> domains) {}

    public record RegisteredCustomDomainResponse(
            TenantDomainResponse domain,
            String dnsTxtRecordName,
            String challengeToken,
            int challengeGeneration,
            Instant challengeExpiresAt) {}

    public record DomainVerificationResponse(
            TenantDomainResponse domain,
            boolean verified,
            boolean alreadyVerified,
            boolean routingEnabled,
            String verificationErrorCode) {}

    public record DisconnectCustomDomainRequest(
            @Size(max = 160, message = "Disconnect reason must not exceed 160 characters.")
            String reason) {}

    public record DisconnectDomainResponse(
            TenantDomainResponse domain, boolean alreadyDisconnected, String restoredPrimarySubdomain) {}
}
