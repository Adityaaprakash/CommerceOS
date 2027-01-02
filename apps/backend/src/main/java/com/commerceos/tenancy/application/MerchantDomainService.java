package com.commerceos.tenancy.application;

import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.DnsTxtResolverPort.DnsLookupStatus;
import com.commerceos.tenancy.application.DnsTxtResolverPort.DnsTxtLookupResult;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantDomainDtos.DisconnectDomainResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.DomainVerificationResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.RegisteredCustomDomainResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.TenantDomainListResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.TenantDomainResponse;
import com.commerceos.tenancy.application.TenantModels.DomainStatus;
import com.commerceos.tenancy.application.TenantModels.DomainType;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TlsStatus;
import com.commerceos.tenancy.internal.cache.DomainRoutingCacheService;
import com.commerceos.tenancy.internal.cache.DomainRoutingInvalidationOutboxHandler;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import jakarta.servlet.http.HttpServletRequest;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Merchant-facing custom domain management service enforcing {@code OWNER}-only permissions
 * ({@link WorkspacePermission#STORE_SETTINGS_MANAGE}), fresh MFA step-up on mutations,
 * {@link EntitlementChecker} fail-closed gating, {@code ADR-012} permanent subdomain preservation,
 * global hostname uniqueness without cross-tenant disclosure, domain-separated DNS challenge
 * hashing, bounded out-of-transaction DNS TXT verification, and challenge rotation.
 */
@Service
public class MerchantDomainService {

    private static final String CHALLENGE_TOKEN_PREFIX = "cos-verify-v1-";
    private static final String CHALLENGE_HASH_DOMAIN = "commerceos:domain-txt-proof:v1:";
    private static final String RATE_LIMIT_SCOPE_VERIFY = "domain_dns_verify";
    private static final String RATE_LIMIT_SCOPE_ROTATE = "domain_challenge_rotate";
    private static final int CHALLENGE_RANDOM_BYTES = 24;
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenancyJdbcRepository tenancyRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final EntitlementChecker entitlementChecker;
    private final DnsTxtResolverPort dnsTxtResolver;
    private final PublicRateLimiter publicRateLimiter;
    private final OutboxPublisher outboxPublisher;
    private final DomainRoutingCacheService routingCacheService;
    private final AuditRecorder auditRecorder;
    private final TenancyProperties properties;
    private final Environment environment;
    private final Clock clock;
    private final UsageQuotaPort usageQuotaPort;

    public MerchantDomainService(
            MerchantAuthorizationGuard authorizationGuard,
            TenancyJdbcRepository tenancyRepository,
            TenantTransactionExecutor tenantTxExecutor,
            EntitlementChecker entitlementChecker,
            DnsTxtResolverPort dnsTxtResolver,
            PublicRateLimiter publicRateLimiter,
            OutboxPublisher outboxPublisher,
            DomainRoutingCacheService routingCacheService,
            AuditRecorder auditRecorder,
            TenancyProperties properties,
            Environment environment,
            Clock clock) {
        this(
                authorizationGuard,
                tenancyRepository,
                tenantTxExecutor,
                entitlementChecker,
                dnsTxtResolver,
                publicRateLimiter,
                outboxPublisher,
                routingCacheService,
                auditRecorder,
                properties,
                environment,
                clock,
                null);
    }

    @Autowired
    public MerchantDomainService(
            MerchantAuthorizationGuard authorizationGuard,
            TenancyJdbcRepository tenancyRepository,
            TenantTransactionExecutor tenantTxExecutor,
            EntitlementChecker entitlementChecker,
            DnsTxtResolverPort dnsTxtResolver,
            PublicRateLimiter publicRateLimiter,
            OutboxPublisher outboxPublisher,
            DomainRoutingCacheService routingCacheService,
            AuditRecorder auditRecorder,
            TenancyProperties properties,
            Environment environment,
            Clock clock,
            UsageQuotaPort usageQuotaPort) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenancyRepository = Objects.requireNonNull(tenancyRepository, "tenancyRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.entitlementChecker = Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null");
        this.dnsTxtResolver = Objects.requireNonNull(dnsTxtResolver, "dnsTxtResolver must not be null");
        this.publicRateLimiter = Objects.requireNonNull(publicRateLimiter, "publicRateLimiter must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.routingCacheService = Objects.requireNonNull(routingCacheService, "routingCacheService must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.usageQuotaPort = usageQuotaPort;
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
            // Acquire FOR UPDATE on tenants before requireAuthorized... (FOR KEY SHARE) to avoid PostgreSQL
            // lock-upgrade deadlocks under concurrent custom domain registration.
            tenancyRepository.lockTenantById(tenantId);
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.STORE_SETTINGS_MANAGE);
            requireActiveOrRestricted(tenant);

            if (usageQuotaPort != null) {
                usageQuotaPort.syncAndReserveUnits(
                        tenantId,
                        QuotaResource.CUSTOM_DOMAINS,
                        () -> tenancyRepository.countNonDisconnectedCustomDomains(tenantId),
                        1L);
            } else {
                entitlementChecker.requireFeatureEnabled(
                        tenantId, MerchantDomainDtos.ENTITLEMENT_FEATURE_CUSTOM_DOMAIN);
                long existingCount = tenancyRepository.countNonDisconnectedCustomDomains(tenantId);
                entitlementChecker.requireWithinLimit(
                        tenantId, MerchantDomainDtos.ENTITLEMENT_FEATURE_CUSTOM_DOMAIN, existingCount + 1L);
            }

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

            TenantDomainRecord persisted = reloadTenantDomainOrConflict(tenantId, domainId);
            recordDomainAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "CUSTOM_DOMAIN_REGISTERED",
                    domainId,
                    AuditResult.SUCCESS,
                    domainAuditMeta(domainId, normalizedHost, generation, expiresAt, null),
                    now);
            return persisted;
        });

        String dnsTxtRecordName = MerchantDomainDtos.DNS_TXT_PREFIX + normalizedHost;
        return new RegisteredCustomDomainResponse(
                toResponse(created), dnsTxtRecordName, challengeToken, generation, expiresAt);
    }

    public RegisteredCustomDomainResponse rotateChallenge(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID domainId,
            long expectedVersion,
            HttpServletRequest httpRequest) {
        Objects.requireNonNull(domainId, "domainId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);
        checkRateLimit(RATE_LIMIT_SCOPE_ROTATE, tenantId, httpRequest);

        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.domainChallengeTtl());
        String newToken = generateChallengeToken();

        RotationResult rotation = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.STORE_SETTINGS_MANAGE);
            requireActiveOrRestricted(tenant);
            entitlementChecker.requireFeatureEnabled(tenantId, MerchantDomainDtos.ENTITLEMENT_FEATURE_CUSTOM_DOMAIN);

            TenantDomainRecord domain = tenancyRepository
                    .lockDomainByIdForTenant(tenantId, domainId)
                    .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
            assertMutablePendingCustomDomain(domain, expectedVersion);

            int nextGeneration = Math.addExact(domain.challengeGeneration(), 1);
            String newHash =
                    computeChallengeDigest(tenantId, domainId, domain.normalizedHost(), nextGeneration, newToken);
            int updated = tenancyRepository.rotateDomainChallenge(
                    tenantId,
                    domainId,
                    expectedVersion,
                    nextGeneration,
                    newHash,
                    expiresAt,
                    workspace.merchantUserId(),
                    now);
            if (updated != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Domain state changed concurrently; reload and retry.");
            }
            TenantDomainRecord persisted = reloadTenantDomainOrConflict(tenantId, domainId);
            recordDomainAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "CUSTOM_DOMAIN_CHALLENGE_ROTATED",
                    domainId,
                    AuditResult.SUCCESS,
                    domainAuditMeta(domainId, domain.normalizedHost(), nextGeneration, expiresAt, null),
                    now);
            return new RotationResult(persisted, nextGeneration);
        });

        String dnsTxtRecordName =
                MerchantDomainDtos.DNS_TXT_PREFIX + rotation.domain().normalizedHost();
        return new RegisteredCustomDomainResponse(
                toResponse(rotation.domain()), dnsTxtRecordName, newToken, rotation.generation(), expiresAt);
    }

    /**
     * Verifies custom-domain DNS TXT ownership with DNS I/O performed strictly outside database
     * transactions and row locks. DNS verification alone never enables public routing.
     */
    public DomainVerificationResponse verifyCustomDomainDns(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID domainId,
            long expectedVersion,
            HttpServletRequest httpRequest) {
        Objects.requireNonNull(domainId, "domainId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);
        checkRateLimit(RATE_LIMIT_SCOPE_VERIFY, tenantId, httpRequest);

        Instant now = clock.instant();
        // Phase 1: short read-only pre-check transaction (no DNS I/O).
        VerifySnapshot snapshot = prepareVerifySnapshot(tenantId, domainId, expectedVersion, workspace, now);
        if (snapshot.alreadyVerified()) {
            return new DomainVerificationResponse(
                    toResponse(snapshot.domain()), true, true, snapshot.domain().routingEnabled(), null);
        }
        if (snapshot.expired()) {
            commitFailureOutcomeAndThrow(
                    tenantId,
                    domainId,
                    snapshot.domain(),
                    workspace,
                    "CHALLENGE_EXPIRED",
                    CommerceOsException.conflict("DNS verification challenge has expired; rotate and retry."),
                    now);
        }

        // Phase 2: bounded DNS TXT lookup strictly outside any DB transaction/lock.
        String recordName =
                MerchantDomainDtos.DNS_TXT_PREFIX + snapshot.domain().normalizedHost();
        DnsTxtLookupResult dnsResult = dnsTxtResolver.lookupTxtRecords(recordName);
        DnsEvaluation evaluation = evaluateDnsResult(tenantId, snapshot.domain(), dnsResult);

        // Phase 3: short authoritative re-check write transaction with FOR UPDATE lock.
        return commitVerifyOutcome(tenantId, domainId, snapshot, evaluation, workspace, clock.instant());
    }

    /**
     * Atomically disconnects a custom domain while preserving orders, content, audit history, and
     * the permanent platform subdomain ({@code ADR-012}). Intentionally NOT blocked by
     * {@link EntitlementChecker} so merchants can always revoke custom host routing.
     */
    public DisconnectDomainResponse disconnectCustomDomain(
            AuthenticatedActor actor, UUID tenantId, UUID domainId, long expectedVersion, String rawReason) {
        Objects.requireNonNull(domainId, "domainId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);
        String reason = normalizeOptionalReason(rawReason);
        Instant now = clock.instant();

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            // Acquire FOR UPDATE on tenants before requireAuthorized... (FOR KEY SHARE) to avoid PostgreSQL
            // lock-upgrade deadlocks under concurrent custom domain operations.
            tenancyRepository.lockTenantById(tenantId);
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.STORE_SETTINGS_MANAGE);
            requireActiveOrRestricted(tenant);
            if (usageQuotaPort != null) {
                usageQuotaPort.releaseUnits(tenantId, QuotaResource.CUSTOM_DOMAINS, 0L);
            }

            TenantDomainRecord current = tenancyRepository
                    .lockDomainByIdForTenant(tenantId, domainId)
                    .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
            if (current.domainType() != DomainType.CUSTOM) {
                throw CommerceOsException.conflict("Permanent platform subdomains cannot be disconnected.");
            }
            if (current.status() == DomainStatus.DISCONNECTED) {
                return new DisconnectDomainResponse(toResponse(current), true, null);
            }
            assertExpectedVersion(current, expectedVersion);

            int updated = tenancyRepository.disconnectCustomDomainAtomically(
                    tenantId, domainId, expectedVersion, reason, workspace.merchantUserId(), now);
            if (updated != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Domain state changed concurrently; reload and retry.");
            }
            if (usageQuotaPort != null) {
                usageQuotaPort.syncUsageBaseline(
                        tenantId,
                        QuotaResource.CUSTOM_DOMAINS,
                        tenancyRepository.countNonDisconnectedCustomDomains(tenantId));
            }

            String restoredSubdomain = restorePrimarySubdomainIfNeeded(tenantId, current, workspace, now);
            TenantDomainRecord persisted = reloadTenantDomainOrConflict(tenantId, domainId);
            enqueueRoutingInvalidationAndHint(tenantId, domainId, persisted.normalizedHost(), persisted.version(), now);
            recordDisconnectAudit(tenantId, domainId, persisted, restoredSubdomain, reason, workspace, now);
            return new DisconnectDomainResponse(toResponse(persisted), false, restoredSubdomain);
        });
    }

    private String restorePrimarySubdomainIfNeeded(
            UUID tenantId, TenantDomainRecord disconnected, AuthorizedMerchantWorkspace workspace, Instant now) {
        if (!disconnected.primaryFlag()) {
            return null;
        }
        return tenancyRepository
                .findVerifiedSubdomainForTenant(tenantId)
                .map(sub -> {
                    tenancyRepository.promoteSubdomainPrimaryById(tenantId, sub.id(), workspace.merchantUserId(), now);
                    return sub.normalizedHost();
                })
                .orElse(null);
    }

    private void enqueueRoutingInvalidationAndHint(
            UUID tenantId, UUID domainId, String normalizedHost, long newVersion, Instant now) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("host", normalizedHost);
        payload.put("reason", "DISCONNECTED");
        payload.put("version", newVersion);
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "TENANT_DOMAIN",
                domainId.toString(),
                newVersion,
                DomainRoutingInvalidationOutboxHandler.EVENT_TYPE,
                1,
                payload,
                now,
                null));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    routingCacheService.invalidateHostFencedBestEffort(normalizedHost, newVersion);
                }
            });
        }
    }

    private void recordDisconnectAudit(
            UUID tenantId,
            UUID domainId,
            TenantDomainRecord persisted,
            String restoredSubdomain,
            String reason,
            AuthorizedMerchantWorkspace workspace,
            Instant now) {
        Map<String, Object> meta =
                domainAuditMeta(domainId, persisted.normalizedHost(), persisted.challengeGeneration(), null, null);
        meta.put("version", persisted.version());
        if (restoredSubdomain != null) {
            meta.put("restoredPrimarySubdomain", restoredSubdomain);
        }
        if (reason != null) {
            meta.put("reason", reason);
        }
        recordDomainAudit(
                tenantId,
                workspace.merchantUserId(),
                "CUSTOM_DOMAIN_DISCONNECTED",
                domainId,
                AuditResult.SUCCESS,
                meta,
                now);
    }

    private static String normalizeOptionalReason(String rawReason) {
        if (rawReason == null) {
            return null;
        }
        String trimmed = rawReason.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= 160 ? trimmed : trimmed.substring(0, 160);
    }

    private VerifySnapshot prepareVerifySnapshot(
            UUID tenantId, UUID domainId, long expectedVersion, AuthorizedMerchantWorkspace workspace, Instant now) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.STORE_SETTINGS_MANAGE);
            requireActiveOrRestricted(tenant);
            entitlementChecker.requireFeatureEnabled(tenantId, MerchantDomainDtos.ENTITLEMENT_FEATURE_CUSTOM_DOMAIN);

            TenantDomainRecord domain = tenancyRepository
                    .findDomainByIdForTenant(tenantId, domainId)
                    .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
            if (domain.domainType() != DomainType.CUSTOM) {
                throw CommerceOsException.conflict("Managed platform subdomains do not require DNS TXT verification.");
            }
            if (domain.status() == DomainStatus.DISCONNECTED) {
                throw CommerceOsException.conflict("Disconnected domains cannot be verified in place.");
            }
            if (domain.status() == DomainStatus.VERIFIED) {
                return new VerifySnapshot(domain, true, false);
            }
            assertExpectedVersion(domain, expectedVersion);
            if (domain.challengeHash() == null || domain.challengeGeneration() < 1) {
                throw CommerceOsException.conflict("No active DNS verification challenge exists for this domain.");
            }
            boolean expired = domain.challengeExpiresAt() != null
                    && !domain.challengeExpiresAt().isAfter(now);
            return new VerifySnapshot(domain, false, expired);
        });
    }

    private DnsEvaluation evaluateDnsResult(UUID tenantId, TenantDomainRecord snapshot, DnsTxtLookupResult dnsResult) {
        if (dnsResult.status() == DnsLookupStatus.TIMEOUT) {
            return DnsEvaluation.unavailable("DNS_LOOKUP_TIMEOUT");
        }
        if (dnsResult.status() == DnsLookupStatus.SERVFAIL || dnsResult.status() == DnsLookupStatus.UNAVAILABLE) {
            return DnsEvaluation.unavailable("DNS_LOOKUP_UNAVAILABLE");
        }
        if (dnsResult.status() == DnsLookupStatus.NOT_FOUND
                || dnsResult.txtValues().isEmpty()) {
            return DnsEvaluation.mismatch("DNS_TXT_NOT_FOUND");
        }
        byte[] expectedBytes = snapshot.challengeHash().getBytes(StandardCharsets.UTF_8);
        for (String candidate : dnsResult.txtValues()) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            String candidateDigest = computeChallengeDigest(
                    tenantId, snapshot.id(), snapshot.normalizedHost(), snapshot.challengeGeneration(), candidate);
            if (MessageDigest.isEqual(expectedBytes, candidateDigest.getBytes(StandardCharsets.UTF_8))) {
                return DnsEvaluation.ok();
            }
        }
        return DnsEvaluation.mismatch("DNS_TXT_MISMATCH");
    }

    private DomainVerificationResponse commitVerifyOutcome(
            UUID tenantId,
            UUID domainId,
            VerifySnapshot snapshot,
            DnsEvaluation evaluation,
            AuthorizedMerchantWorkspace workspace,
            Instant now) {
        CommitDecision decision = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.STORE_SETTINGS_MANAGE);
            requireActiveOrRestricted(tenant);
            entitlementChecker.requireFeatureEnabled(tenantId, MerchantDomainDtos.ENTITLEMENT_FEATURE_CUSTOM_DOMAIN);

            TenantDomainRecord current = tenancyRepository
                    .lockDomainByIdForTenant(tenantId, domainId)
                    .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
            if (current.status() == DomainStatus.DISCONNECTED) {
                return CommitDecision.fail(
                        CommerceOsException.conflict("Domain was disconnected while DNS verification was in flight."));
            }
            if (current.status() == DomainStatus.VERIFIED) {
                return CommitDecision.verified(current, true);
            }
            if (current.version() != snapshot.domain().version()
                    || current.challengeGeneration() != snapshot.domain().challengeGeneration()
                    || !Objects.equals(
                            current.challengeHash(), snapshot.domain().challengeHash())) {
                return CommitDecision.fail(CommerceOsException.conflict(
                        "DNS verification challenge changed while lookup was in flight; retry with the latest token."));
            }
            if (current.challengeExpiresAt() != null
                    && !current.challengeExpiresAt().isAfter(now)) {
                recordFailureInTx(tenantId, domainId, current, workspace, "CHALLENGE_EXPIRED", now);
                return CommitDecision.fail(
                        CommerceOsException.conflict("DNS verification challenge expired during verification."));
            }
            if (evaluation.matched()) {
                return applyVerifiedTransition(tenantId, domainId, current, workspace, now);
            }
            recordFailureInTx(tenantId, domainId, current, workspace, evaluation.errorCode(), now);
            return CommitDecision.fail(buildVerificationFailureException(evaluation));
        });

        if (decision.exception() != null) {
            throw decision.exception();
        }
        return new DomainVerificationResponse(
                toResponse(decision.domain()),
                true,
                decision.alreadyVerified(),
                decision.domain().routingEnabled(),
                null);
    }

    private CommitDecision applyVerifiedTransition(
            UUID tenantId,
            UUID domainId,
            TenantDomainRecord current,
            AuthorizedMerchantWorkspace workspace,
            Instant now) {
        int updated = tenancyRepository.markCustomDomainVerified(
                tenantId, domainId, current.version(), current.challengeGeneration(), workspace.merchantUserId(), now);
        if (updated != 1) {
            return CommitDecision.fail(
                    CommerceOsException.conflict("Domain state changed concurrently during verification."));
        }
        TenantDomainRecord verified = reloadTenantDomainOrConflict(tenantId, domainId);
        recordDomainAudit(
                tenantId,
                workspace.merchantUserId(),
                "CUSTOM_DOMAIN_VERIFIED",
                domainId,
                AuditResult.SUCCESS,
                domainAuditMeta(domainId, verified.normalizedHost(), verified.challengeGeneration(), null, null),
                now);
        return CommitDecision.verified(verified, false);
    }

    private void commitFailureOutcomeAndThrow(
            UUID tenantId,
            UUID domainId,
            TenantDomainRecord expected,
            AuthorizedMerchantWorkspace workspace,
            String errorCode,
            CommerceOsException exception,
            Instant now) {
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            TenantDomainRecord current = tenancyRepository
                    .lockDomainByIdForTenant(tenantId, domainId)
                    .orElse(null);
            if (current != null
                    && current.status() == DomainStatus.PENDING
                    && current.version() == expected.version()
                    && current.challengeGeneration() == expected.challengeGeneration()) {
                recordFailureInTx(tenantId, domainId, current, workspace, errorCode, now);
            }
        });
        throw exception;
    }

    private void recordFailureInTx(
            UUID tenantId,
            UUID domainId,
            TenantDomainRecord current,
            AuthorizedMerchantWorkspace workspace,
            String errorCode,
            Instant now) {
        tenancyRepository.recordDomainVerificationFailure(
                tenantId,
                domainId,
                current.version(),
                current.challengeGeneration(),
                errorCode,
                workspace.merchantUserId(),
                now);
        recordDomainAudit(
                tenantId,
                workspace.merchantUserId(),
                "CUSTOM_DOMAIN_VERIFICATION_FAILED",
                domainId,
                AuditResult.FAILURE,
                domainAuditMeta(domainId, current.normalizedHost(), current.challengeGeneration(), null, errorCode),
                now);
    }

    private static CommerceOsException buildVerificationFailureException(DnsEvaluation evaluation) {
        if (evaluation.unavailable()) {
            return CommerceOsException.of(
                    ApiErrorCode.PROVIDER_UNAVAILABLE, "DNS lookup temporarily unavailable; please retry.");
        }
        String message = "DNS_TXT_NOT_FOUND".equals(evaluation.errorCode())
                ? "Verification DNS TXT record was not found."
                : "Verification DNS TXT record did not match the current challenge.";
        return CommerceOsException.validationFailed(
                message, List.of(new FieldViolation("/domainId", message, evaluation.errorCode())));
    }

    private void checkRateLimit(String scope, UUID tenantId, HttpServletRequest request) {
        publicRateLimiter.checkTenantIpLimit(
                scope,
                tenantId,
                request,
                properties.maxDomainVerifyAttemptsPerWindow(),
                properties.domainVerifyRateLimitWindow(),
                PublicRateLimiter.OutagePolicy.FAIL_CLOSED);
    }

    private TenantDomainRecord reloadTenantDomainOrConflict(UUID tenantId, UUID domainId) {
        return tenancyRepository
                .findDomainByIdForTenant(tenantId, domainId)
                .orElseThrow(() -> CommerceOsException.conflict("Domain record could not be reloaded."));
    }

    private static void requireActiveOrRestricted(TenantRecord tenant) {
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.conflict("Cannot modify custom domains for this workspace status.");
        }
    }

    private static void assertMutablePendingCustomDomain(TenantDomainRecord domain, long expectedVersion) {
        if (domain.domainType() != DomainType.CUSTOM) {
            throw CommerceOsException.conflict("Managed platform subdomains cannot rotate DNS challenges.");
        }
        if (domain.status() != DomainStatus.PENDING) {
            throw CommerceOsException.conflict("Only PENDING custom domains can rotate DNS challenges.");
        }
        assertExpectedVersion(domain, expectedVersion);
    }

    private static void assertExpectedVersion(TenantDomainRecord domain, long expectedVersion) {
        if (domain.version() != expectedVersion) {
            throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Domain ETag mismatch; reload and retry.");
        }
    }

    private void recordDomainAudit(
            UUID tenantId,
            UUID merchantUserId,
            String action,
            UUID domainId,
            AuditResult result,
            Map<String, Object> metadata,
            Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                merchantUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "domain:" + domainId,
                result,
                metadata,
                now,
                MDC.get("traceId")));
    }

    private static Map<String, Object> domainAuditMeta(
            UUID domainId, String normalizedHost, int generation, Instant expiresAt, String errorCode) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("domainId", domainId.toString());
        meta.put("normalizedHost", normalizedHost);
        meta.put("domainType", DomainType.CUSTOM.name());
        meta.put("challengeGeneration", generation);
        if (expiresAt != null) {
            meta.put("challengeExpiresAt", expiresAt.toString());
        }
        if (errorCode != null) {
            meta.put("errorCode", errorCode);
        }
        return meta;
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
            String gate = entitlementChecker.resolveEnforcementGateStatus(tenantId);
            if ("ENFORCED".equals(gate)) {
                return MerchantDomainDtos.ENTITLEMENT_STATUS_PLAN_UPGRADE_REQUIRED;
            }
            return MerchantDomainDtos.ENTITLEMENT_STATUS_SUBSCRIPTION_INACTIVE;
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

    private record RotationResult(TenantDomainRecord domain, int generation) {}

    private record VerifySnapshot(TenantDomainRecord domain, boolean alreadyVerified, boolean expired) {}

    private record DnsEvaluation(boolean matched, boolean unavailable, String errorCode) {
        static DnsEvaluation ok() {
            return new DnsEvaluation(true, false, null);
        }

        static DnsEvaluation mismatch(String errorCode) {
            return new DnsEvaluation(false, false, errorCode);
        }

        static DnsEvaluation unavailable(String errorCode) {
            return new DnsEvaluation(false, true, errorCode);
        }
    }

    private record CommitDecision(TenantDomainRecord domain, boolean alreadyVerified, CommerceOsException exception) {
        static CommitDecision verified(TenantDomainRecord domain, boolean alreadyVerified) {
            return new CommitDecision(domain, alreadyVerified, null);
        }

        static CommitDecision fail(CommerceOsException exception) {
            return new CommitDecision(null, false, exception);
        }
    }
}
