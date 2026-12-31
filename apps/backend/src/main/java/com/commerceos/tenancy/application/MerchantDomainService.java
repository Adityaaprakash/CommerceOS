package com.commerceos.tenancy.application;

import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantDomainDtos.RegisteredCustomDomainResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.TenantDomainListResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.TenantDomainResponse;
import com.commerceos.tenancy.application.TenantModels.DomainStatus;
import com.commerceos.tenancy.application.TenantModels.DomainType;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TlsStatus;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Merchant-facing custom domain management service enforcing {@code OWNER}-only permissions
 * ({@link WorkspacePermission#STORE_SETTINGS_MANAGE}), fresh MFA step-up on mutations,
 * {@link EntitlementChecker} fail-closed gating, {@code ADR-012} permanent subdomain preservation,
 * global hostname uniqueness without cross-tenant disclosure, and domain-separated DNS challenge
 * hashing.
 */
@Service
public class MerchantDomainService {

    private static final String CHALLENGE_TOKEN_PREFIX = "cos-verify-v1-";
    private static final String CHALLENGE_HASH_DOMAIN = "commerceos:domain-txt-proof:v1:";
    private static final int CHALLENGE_RANDOM_BYTES = 24;
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenancyJdbcRepository tenancyRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final EntitlementChecker entitlementChecker;
    private final AuditRecorder auditRecorder;
    private final TenancyProperties properties;
    private final Environment environment;
    private final Clock clock;

    public MerchantDomainService(
            MerchantAuthorizationGuard authorizationGuard,
            TenancyJdbcRepository tenancyRepository,
            TenantTransactionExecutor tenantTxExecutor,
            EntitlementChecker entitlementChecker,
            AuditRecorder auditRecorder,
            TenancyProperties properties,
            Environment environment,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenancyRepository = Objects.requireNonNull(tenancyRepository, "tenancyRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.entitlementChecker = Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public TenantDomainListResponse listDomains(AuthenticatedActor actor, UUID tenantId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);
        List<TenantDomainRecord> records = tenancyRepository.listDomainsByTenant(tenantId);
        List<TenantDomainResponse> responses =
                records.stream().map(MerchantDomainService::toResponse).toList();
        String permanentSubdomain = records.stream()
                .filter(d -> d.domainType() == DomainType.SUBDOMAIN)
                .map(TenantDomainRecord::normalizedHost)
                .findFirst()
                .orElse(null);
        String entitlementStatus = probeCustomDomainEntitlement(tenantId);
        return new TenantDomainListResponse(permanentSubdomain, entitlementStatus, responses);
    }

    public TenantDomainResponse getDomain(AuthenticatedActor actor, UUID tenantId, UUID domainId) {
        Objects.requireNonNull(domainId, "domainId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);
        TenantDomainRecord record = tenancyRepository
                .findDomainByIdForTenant(tenantId, domainId)
                .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
        return toResponse(record);
    }

    public RegisteredCustomDomainResponse registerCustomDomain(
            AuthenticatedActor actor, UUID tenantId, String rawHostname) {
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);

        String normalizedHost = CustomDomainPolicy.validateCustomDomainCandidate(
                rawHostname,
                properties.baseDomain(),
                properties.protectedCustomDomains(),
                collectControlPlaneOrigins());

        UUID domainId = UUID.randomUUID();
        int generation = 1;
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.domainChallengeTtl());
        String challengeToken = generateChallengeToken();
        String challengeHash = computeChallengeDigest(tenantId, domainId, normalizedHost, generation, challengeToken);

        TenantDomainRecord created = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.STORE_SETTINGS_MANAGE);
            if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.RESTRICTED) {
                throw CommerceOsException.conflict("Cannot register a custom domain for this workspace status.");
            }
            // Serialize custom-domain quota checks per tenant without leaking host ownership across tenants.
            tenancyRepository.lockTenantById(tenantId);

            entitlementChecker.requireFeatureEnabled(tenantId, MerchantDomainDtos.ENTITLEMENT_FEATURE_CUSTOM_DOMAIN);
            long existingCount = tenancyRepository.countNonDisconnectedCustomDomains(tenantId);
            entitlementChecker.requireWithinLimit(
                    tenantId, MerchantDomainDtos.ENTITLEMENT_FEATURE_CUSTOM_DOMAIN, existingCount + 1L);

            try {
                tenancyRepository.insertTenantDomain(
                        domainId,
                        tenantId,
                        normalizedHost,
                        DomainType.CUSTOM,
                        challengeHash,
                        generation,
                        expiresAt,
                        DomainStatus.PENDING,
                        null,
                        TlsStatus.PENDING,
                        false,
                        false,
                        workspace.merchantUserId(),
                        now);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("Domain hostname is unavailable or already registered.");
            }

            TenantDomainRecord persisted = tenancyRepository
                    .findDomainByIdForTenant(tenantId, domainId)
                    .orElseThrow(() -> CommerceOsException.conflict("Registered domain could not be reloaded."));

            Map<String, Object> auditMeta = new LinkedHashMap<>();
            auditMeta.put("domainId", domainId.toString());
            auditMeta.put("normalizedHost", normalizedHost);
            auditMeta.put("domainType", DomainType.CUSTOM.name());
            auditMeta.put("challengeGeneration", generation);
            auditMeta.put("challengeExpiresAt", expiresAt.toString());
            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    workspace.merchantUserId().toString(),
                    ActorType.MERCHANT_USER,
                    null,
                    "CUSTOM_DOMAIN_REGISTERED",
                    "domain:" + domainId,
                    AuditResult.SUCCESS,
                    auditMeta,
                    now,
                    MDC.get("traceId")));
            return persisted;
        });

        String dnsTxtRecordName = MerchantDomainDtos.DNS_TXT_PREFIX + normalizedHost;
        return new RegisteredCustomDomainResponse(
                toResponse(created), dnsTxtRecordName, challengeToken, generation, expiresAt);
    }

    public static String generateChallengeToken() {
        byte[] challengeBytes = new byte[CHALLENGE_RANDOM_BYTES];
        SECURE_RANDOM.nextBytes(challengeBytes);
        return CHALLENGE_TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes);
    }

    /**
     * Domain-separated challenge digest binding proof strictly to {@code tenantId},
     * {@code domainId}, {@code normalizedHost}, and {@code challengeGeneration} so stale DNS TXT
     * records from another tenant, domain, or rotated generation can never match.
     */
    public static String computeChallengeDigest(
            UUID tenantId, UUID domainId, String normalizedHost, int generation, String rawToken) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(domainId, "domainId must not be null");
        Objects.requireNonNull(normalizedHost, "normalizedHost must not be null");
        Objects.requireNonNull(rawToken, "rawToken must not be null");
        String material = CHALLENGE_HASH_DOMAIN
                + tenantId
                + ":"
                + domainId
                + ":"
                + normalizedHost
                + ":"
                + generation
                + ":"
                + rawToken.trim();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String probeCustomDomainEntitlement(UUID tenantId) {
        try {
            entitlementChecker.requireFeatureEnabled(tenantId, MerchantDomainDtos.ENTITLEMENT_FEATURE_CUSTOM_DOMAIN);
            return MerchantDomainDtos.ENTITLEMENT_STATUS_AVAILABLE;
        } catch (CommerceOsException ex) {
            return MerchantDomainDtos.ENTITLEMENT_STATUS_BLOCKED_10E;
        }
    }

    private List<String> collectControlPlaneOrigins() {
        List<String> origins = new ArrayList<>();
        if (properties.merchantPortalOrigin() != null) {
            origins.add(properties.merchantPortalOrigin());
        }
        Binder binder = Binder.get(environment);
        for (String propertyName :
                List.of("commerceos.auth.trusted-origins.merchant", "commerceos.auth.trusted-origins.platform")) {
            List<String> configured =
                    binder.bind(propertyName, Bindable.listOf(String.class)).orElse(List.of());
            origins.addAll(configured);
        }
        return origins;
    }

    static TenantDomainResponse toResponse(TenantDomainRecord record) {
        boolean permanent = record.domainType() == DomainType.SUBDOMAIN;
        boolean removable = record.domainType() == DomainType.CUSTOM && record.status() != DomainStatus.DISCONNECTED;
        String dnsTxtRecordName = record.domainType() == DomainType.CUSTOM
                ? MerchantDomainDtos.DNS_TXT_PREFIX + record.normalizedHost()
                : null;
        return new TenantDomainResponse(
                record.id(),
                record.normalizedHost(),
                record.domainType().name(),
                record.status().name(),
                record.tlsStatus().name(),
                record.primaryFlag(),
                permanent,
                removable,
                record.routingEnabled(),
                record.version(),
                record.challengeGeneration(),
                record.challengeExpiresAt(),
                dnsTxtRecordName,
                record.verifiedAt(),
                record.lastVerifiedCheckAt(),
                record.lastVerificationErrorCode(),
                record.verificationAttempts(),
                record.disconnectedAt(),
                record.disconnectReason(),
                record.createdAt(),
                record.updatedAt());
    }
}
