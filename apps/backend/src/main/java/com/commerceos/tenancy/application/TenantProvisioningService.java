package com.commerceos.tenancy.application;

import com.commerceos.identity.application.MerchantIdentityLookupService;
import com.commerceos.identity.application.MerchantIdentityLookupService.MerchantIdentitySummary;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantProvisionedEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.MembershipRecord;
import com.commerceos.tenancy.application.MembershipModels.MembershipStatus;
import com.commerceos.tenancy.application.TenantModels.CustomDomainChallenge;
import com.commerceos.tenancy.application.TenantModels.DomainStatus;
import com.commerceos.tenancy.application.TenantModels.DomainType;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TlsEligibilityDecision;
import com.commerceos.tenancy.application.TenantModels.TlsStatus;
import com.commerceos.tenancy.application.TenantModels.VerifiedDomainLookup;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.RbacJdbcRepository;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository.IdempotencyRecord;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.slf4j.MDC;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Orchestrates atomic idempotent tenant provisioning, domain verification & TLS lifecycle,
 * storefront publication gating, and internal TLS eligibility decisions.
 */
@Service
public class TenantProvisioningService {

    private static final String IDEMPOTENCY_SCOPE = "PLATFORM";
    private static final String SELF_SERVICE_IDEMPOTENCY_SCOPE = "SELF_SERVICE_PROVISION";
    private static final String PROVISION_OPERATION = "TENANT_PROVISION";
    private static final Duration IDEMPOTENCY_TTL = Duration.ofDays(7);
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final TenancyJdbcRepository repository;
    private final RbacJdbcRepository rbacRepository;
    private final MerchantIdentityLookupService merchantIdentityLookup;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final TenancyProperties properties;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate txTemplate;

    public TenantProvisioningService(
            TenancyJdbcRepository repository,
            RbacJdbcRepository rbacRepository,
            MerchantIdentityLookupService merchantIdentityLookup,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            TenancyProperties properties,
            JsonMapper jsonMapper,
            Clock clock,
            ApplicationEventPublisher eventPublisher,
            PlatformTransactionManager transactionManager) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.rbacRepository = Objects.requireNonNull(rbacRepository, "rbacRepository must not be null");
        this.merchantIdentityLookup =
                Objects.requireNonNull(merchantIdentityLookup, "merchantIdentityLookup must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public ProvisionTenantResult provisionTenant(ProvisionTenantCommand command) {
        return executeProvisionTenant(command, null, IDEMPOTENCY_SCOPE, null, null, null);
    }

    public ProvisionTenantResult provisionTenantWithOwner(ProvisionTenantCommand command, UUID ownerMerchantUserId) {
        Objects.requireNonNull(ownerMerchantUserId, "ownerMerchantUserId must not be null");
        return executeProvisionTenant(command, ownerMerchantUserId, IDEMPOTENCY_SCOPE, null, null, null);
    }

    /**
     * Self-service provisioning entrypoint reusing the authoritative single-transaction provisioning
     * engine. Binds {@code ownerMerchantUserId} onto the idempotency record so cross-account key
     * replays fail closed with {@code 403 FORBIDDEN} before disclosing any payload or tenant state,
     * and invokes {@code onProvisionedInTx} inside the same database transaction.
     */
    public ProvisionTenantResult provisionSelfServiceTenant(
            ProvisionTenantCommand command,
            UUID ownerMerchantUserId,
            String idempotencyKeyHash,
            String requestHash,
            Consumer<UUID> onProvisionedInTx) {
        Objects.requireNonNull(ownerMerchantUserId, "ownerMerchantUserId must not be null");
        Objects.requireNonNull(idempotencyKeyHash, "idempotencyKeyHash must not be null");
        Objects.requireNonNull(requestHash, "requestHash must not be null");
        return executeProvisionTenant(
                command,
                ownerMerchantUserId,
                SELF_SERVICE_IDEMPOTENCY_SCOPE,
                idempotencyKeyHash,
                requestHash,
                onProvisionedInTx);
    }

    public UUID assignInitialOwner(UUID tenantId, UUID ownerMerchantUserId, ActorType actorType, String actorId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(ownerMerchantUserId, "ownerMerchantUserId must not be null");
        Objects.requireNonNull(actorType, "actorType must not be null");
        MerchantIdentitySummary owner = requireVerifiedActiveMerchant(ownerMerchantUserId);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            TenantRecord tenant = repository
                    .lockTenantById(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));
            if (tenant.status() == TenantStatus.ARCHIVED) {
                throw CommerceOsException.conflict("Archived tenants cannot receive an initial owner.");
            }
            if (rbacRepository.countActiveOwners(tenantId) > 0) {
                throw CommerceOsException.conflict("Tenant already has an active OWNER membership.");
            }
            UUID membershipId = insertOrReactivateInitialOwner(tenantId, owner.userId(), now);
            recordInitialOwnerAudit(tenantId, membershipId, owner.userId(), actorType, actorId, now);
            return membershipId;
        });
    }

    private ProvisionTenantResult executeProvisionTenant(
            ProvisionTenantCommand command,
            UUID ownerMerchantUserId,
            String idempotencyScope,
            String explicitKeyHash,
            String explicitRequestHash,
            Consumer<UUID> onProvisionedInTx) {
        Objects.requireNonNull(command, "command must not be null");
        if (ownerMerchantUserId != null) {
            requireVerifiedActiveMerchant(ownerMerchantUserId);
        }
        String provisionKey = normalizeProvisionKey(command.provisionKey());
        String slug = SubdomainPolicy.normalizeAndValidateSlug(command.slug(), extraReservedSlugs());
        String cleanName = normalizeDisplayName(command.name());
        String timezone = validateTimezone(command.timezone());
        String legalName = normalizeOptionalText(command.legalName(), 160);
        String supportEmail = normalizeOptionalEmail(command.supportEmail());
        String brandTagline = normalizeOptionalText(command.brandTagline(), 160);
        String primaryHost = SubdomainPolicy.managedSubdomainHost(slug, properties.baseDomain());

        boolean selfService = SELF_SERVICE_IDEMPOTENCY_SCOPE.equals(idempotencyScope);
        String keyHash = explicitKeyHash != null ? explicitKeyHash : sha256Hex(provisionKey);
        String ownerSuffix = ownerMerchantUserId != null ? "|owner:" + ownerMerchantUserId : "";
        String requestHash = explicitRequestHash != null
                ? explicitRequestHash
                : sha256Hex(slug + "|" + cleanName + "|" + timezone + "|" + safeNull(legalName) + "|"
                        + safeNull(supportEmail) + ownerSuffix);
        UUID idempotencyActorUserId = selfService ? ownerMerchantUserId : null;
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            UUID idemId = UUID.randomUUID();
            boolean reservedNew = repository.tryReservePlatformIdempotency(
                    idemId,
                    idempotencyScope,
                    PROVISION_OPERATION,
                    keyHash,
                    requestHash,
                    now.plus(IDEMPOTENCY_TTL),
                    now,
                    idempotencyActorUserId);
            if (!reservedNew) {
                return handleProvisionIdempotencyReplay(
                        idempotencyScope, keyHash, requestHash, idempotencyActorUserId, selfService);
            }

            if (repository.isSubdomainReserved(slug)
                    || repository.findTenantBySlug(slug).isPresent()) {
                throw CommerceOsException.conflict("Subdomain slug is already claimed or reserved.");
            }

            UUID tenantId = UUID.randomUUID();
            try {
                repository.insertTenant(
                        tenantId, slug, cleanName, TenantStatus.ACTIVE, false, timezone, provisionKey, now);
                repository.insertReservedSubdomain(tenantId, slug, "TENANT_ACTIVE", now);
                repository.insertTenantDomain(
                        UUID.randomUUID(),
                        tenantId,
                        primaryHost,
                        DomainType.SUBDOMAIN,
                        null,
                        DomainStatus.VERIFIED,
                        now,
                        TlsStatus.PENDING,
                        true,
                        now);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("Tenant slug, provisionKey, or host already exists.");
            }

            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            String brandJson = jsonMapper.writeValueAsString(buildBrandDefaults(cleanName, brandTagline));
            repository.insertTenantSettings(
                    UUID.randomUUID(),
                    tenantId,
                    legalName,
                    supportEmail,
                    GstRegistrationType.UNREGISTERED,
                    brandJson,
                    now);
            String checklistJson = jsonMapper.writeValueAsString(initialOnboardingChecklist());
            repository.insertOnboardingState(UUID.randomUUID(), tenantId, checklistJson, now);

            if (ownerMerchantUserId != null) {
                UUID ownerMembershipId = insertOrReactivateInitialOwner(tenantId, ownerMerchantUserId, now);
                recordInitialOwnerAudit(
                        tenantId, ownerMembershipId, ownerMerchantUserId, ActorType.SYSTEM, "system:provisioner", now);
            }

            repository.completePlatformIdempotency(idemId, tenantId, "PROVISIONED");
            eventPublisher.publishEvent(
                    new TenantProvisionedEvent(tenantId, slug, cleanName, supportEmail, legalName, brandTagline, now));
            recordDualProvisionAudit(tenantId, slug, primaryHost, now);
            if (onProvisionedInTx != null) {
                onProvisionedInTx.accept(tenantId);
            }

            return new ProvisionTenantResult(tenantId, slug, primaryHost, TenantStatus.ACTIVE, false, false);
        });
    }

    private MerchantIdentitySummary requireVerifiedActiveMerchant(UUID merchantUserId) {
        MerchantIdentitySummary merchant = merchantIdentityLookup
                .findByUserId(merchantUserId)
                .orElseThrow(() -> CommerceOsException.validationFailed(
                        "Owner merchant user was not found.",
                        java.util.List.of(new com.commerceos.shared.error.FieldViolation(
                                "/ownerMerchantUserId", "Owner merchant user not found", "OWNER_NOT_FOUND"))));
        if (!merchant.active()) {
            throw CommerceOsException.conflict("Owner merchant account must be active.");
        }
        if (!merchant.emailVerified()) {
            throw CommerceOsException.forbidden("Owner merchant account must have a verified email address.");
        }
        return merchant;
    }

    private UUID insertOrReactivateInitialOwner(UUID tenantId, UUID ownerMerchantUserId, Instant now) {
        Optional<MembershipRecord> existing =
                rbacRepository.lockMembershipByUserAndTenant(tenantId, ownerMerchantUserId);
        if (existing.isPresent()) {
            rbacRepository.reactivateMembership(
                    tenantId, existing.get().id(), SystemRole.OWNER, Set.of(), ownerMerchantUserId, now);
            return existing.get().id();
        }
        UUID membershipId = UUID.randomUUID();
        rbacRepository.insertMembership(
                membershipId,
                tenantId,
                ownerMerchantUserId,
                SystemRole.OWNER,
                Set.of(),
                MembershipStatus.ACTIVE,
                ownerMerchantUserId,
                now);
        return membershipId;
    }

    private void recordInitialOwnerAudit(
            UUID tenantId,
            UUID membershipId,
            UUID ownerMerchantUserId,
            ActorType actorType,
            String actorId,
            Instant now) {
        String resolvedActorId = (actorId == null || actorId.isBlank()) ? "system:provisioner" : actorId;
        String traceId = MDC.get("traceId");
        Map<String, Object> meta = Map.of(
                "ownerMerchantUserId", ownerMerchantUserId.toString(),
                "role", SystemRole.OWNER.name());
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                resolvedActorId,
                actorType,
                null,
                "STAFF_INITIAL_OWNER_ASSIGNED",
                "membership:" + membershipId,
                AuditResult.SUCCESS,
                meta,
                now,
                traceId));
        auditRecorder.recordPlatform(new PlatformAuditEntry(
                resolvedActorId,
                actorType,
                "STAFF_INITIAL_OWNER_ASSIGNED",
                "membership:" + membershipId,
                tenantId,
                AuditResult.SUCCESS,
                meta,
                now,
                traceId));
    }

    public void publishStorefront(UUID tenantId, String actorId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Instant now = clock.instant();
        txTemplate.executeWithoutResult(status -> {
            TenantRecord tenant = repository
                    .lockTenantById(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));
            if (tenant.status() != TenantStatus.ACTIVE) {
                throw CommerceOsException.conflict("Only ACTIVE tenants may publish storefronts.");
            }
            TenantDomainRecord primary = repository
                    .findPrimaryVerifiedDomain(tenantId)
                    .orElseThrow(() -> CommerceOsException.conflict("Primary verified domain is required."));
            if (primary.status() != DomainStatus.VERIFIED) {
                throw CommerceOsException.conflict("Primary domain must be verified before publishing.");
            }
            if (properties.requireTlsActive() && primary.tlsStatus() != TlsStatus.ACTIVE) {
                throw CommerceOsException.conflict("TLS must be ACTIVE before publishing storefront in production.");
            }

            repository.updateStorefrontPublished(tenantId, true, now);
            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            repository.updateOnboardingPublishedAt(tenantId, now, now);

            auditRecorder.recordPlatform(new PlatformAuditEntry(
                    actorId,
                    ActorType.PLATFORM_USER,
                    "TENANT_STOREFRONT_PUBLISHED",
                    "tenant:" + tenantId,
                    tenantId,
                    AuditResult.SUCCESS,
                    Map.of("slug", tenant.slug(), "primaryHost", primary.normalizedHost()),
                    now,
                    MDC.get("traceId")));
            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    actorId,
                    ActorType.SYSTEM,
                    null,
                    "STOREFRONT_PUBLISHED",
                    "tenant:onboarding",
                    AuditResult.SUCCESS,
                    Map.of("primaryHost", primary.normalizedHost()),
                    now,
                    MDC.get("traceId")));
        });
    }

    public void updateTenantStatus(UUID tenantId, TenantStatus newStatus, String actorId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(newStatus, "newStatus must not be null");
        Instant now = clock.instant();
        txTemplate.executeWithoutResult(status -> {
            TenantRecord existing = repository
                    .lockTenantById(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));
            boolean keepPublished = existing.storefrontPublished()
                    && (newStatus == TenantStatus.ACTIVE || newStatus == TenantStatus.RESTRICTED);
            repository.updateTenantStatus(tenantId, newStatus, keepPublished, now);
            if (newStatus == TenantStatus.ARCHIVED) {
                repository.updateReservedSubdomainReason(tenantId, "TENANT_ARCHIVED", now);
                repository.disconnectTenantDomains(tenantId, now);
            }
            auditRecorder.recordPlatform(new PlatformAuditEntry(
                    actorId,
                    ActorType.PLATFORM_USER,
                    "TENANT_STATUS_CHANGED",
                    "tenant:" + tenantId,
                    tenantId,
                    AuditResult.SUCCESS,
                    Map.of("fromStatus", existing.status().name(), "toStatus", newStatus.name()),
                    now,
                    MDC.get("traceId")));
        });
    }

    public CustomDomainChallenge registerCustomDomain(UUID tenantId, String rawHost) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        String normalizedHost = CustomDomainPolicy.validateCustomDomainCandidate(
                rawHost,
                properties.baseDomain(),
                properties.protectedCustomDomains(),
                properties.merchantPortalOrigin() != null
                        ? java.util.List.of(properties.merchantPortalOrigin())
                        : java.util.List.of());

        byte[] challengeBytes = new byte[24];
        SECURE_RANDOM.nextBytes(challengeBytes);
        String challengeToken =
                "cos-verify-" + Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes);
        String challengeHash = sha256Hex(challengeToken);
        UUID domainId = UUID.randomUUID();
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.domainChallengeTtl());

        txTemplate.executeWithoutResult(status -> {
            TenantRecord tenant = repository
                    .lockTenantById(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));
            if (tenant.status() == TenantStatus.SUSPENDED || tenant.status() == TenantStatus.ARCHIVED) {
                throw CommerceOsException.conflict("Cannot attach custom domain to suspended or archived tenant.");
            }
            try {
                repository.insertTenantDomain(
                        domainId,
                        tenantId,
                        normalizedHost,
                        DomainType.CUSTOM,
                        challengeHash,
                        1,
                        expiresAt,
                        DomainStatus.PENDING,
                        null,
                        TlsStatus.PENDING,
                        false,
                        false,
                        null,
                        now);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("Domain hostname is already claimed.");
            }
        });
        return new CustomDomainChallenge(
                domainId, tenantId, normalizedHost, "_commerceos-challenge." + normalizedHost, challengeToken);
    }

    public void verifyCustomDomain(UUID domainId, String challengeProof) {
        Objects.requireNonNull(domainId, "domainId must not be null");
        if (challengeProof == null || challengeProof.isBlank()) {
            throw CommerceOsException.badRequest("Domain challenge proof token is required.");
        }
        String providedHash = sha256Hex(challengeProof.trim());
        Instant now = clock.instant();
        txTemplate.executeWithoutResult(status -> {
            TenantDomainRecord domain = repository
                    .lockDomainById(domainId)
                    .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
            if (domain.status() == DomainStatus.DISCONNECTED) {
                throw CommerceOsException.conflict("Disconnected domains cannot be re-verified in place.");
            }
            if (domain.challengeHash() == null
                    || !MessageDigest.isEqual(
                            domain.challengeHash().getBytes(StandardCharsets.UTF_8),
                            providedHash.getBytes(StandardCharsets.UTF_8))) {
                throw CommerceOsException.of(ApiErrorCode.FORBIDDEN, "Domain verification challenge did not match.");
            }
            repository.markDomainVerified(domainId, now);
        });
    }

    public void promotePrimaryDomain(UUID tenantId, UUID domainId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(domainId, "domainId must not be null");
        Instant now = clock.instant();
        txTemplate.executeWithoutResult(status -> {
            TenantDomainRecord domain = repository
                    .lockDomainById(domainId)
                    .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
            if (!domain.tenantId().equals(tenantId)) {
                throw CommerceOsException.of(ApiErrorCode.FORBIDDEN, "Domain does not belong to target tenant.");
            }
            if (domain.status() != DomainStatus.VERIFIED) {
                throw CommerceOsException.conflict("Only VERIFIED domains can become primary.");
            }
            repository.clearPrimaryFlags(tenantId, now);
            repository.setDomainPrimaryFlag(domainId, true, now);
        });
    }

    public void updateDomainTlsStatus(UUID domainId, TlsStatus tlsStatus) {
        Objects.requireNonNull(domainId, "domainId must not be null");
        Objects.requireNonNull(tlsStatus, "tlsStatus must not be null");
        Instant now = clock.instant();
        txTemplate.executeWithoutResult(status -> {
            TenantDomainRecord domain = repository
                    .lockDomainById(domainId)
                    .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
            if (domain.status() != DomainStatus.VERIFIED && tlsStatus == TlsStatus.ACTIVE) {
                throw CommerceOsException.conflict("Unverified or disconnected domains cannot be marked TLS ACTIVE.");
            }
            boolean routingEnabled = domain.status() == DomainStatus.VERIFIED
                    && (domain.domainType() == DomainType.SUBDOMAIN || tlsStatus == TlsStatus.ACTIVE);
            repository.updateDomainTlsStatus(domainId, tlsStatus, routingEnabled, now);
        });
    }

    public void disconnectDomain(UUID domainId) {
        Objects.requireNonNull(domainId, "domainId must not be null");
        Instant now = clock.instant();
        txTemplate.executeWithoutResult(status -> {
            repository
                    .lockDomainById(domainId)
                    .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
            repository.disconnectDomain(domainId, now);
        });
    }

    public TlsEligibilityDecision evaluateTlsEligibility(String rawDomain) {
        String normalizedHost = HostnameNormalizer.normalizeDomainName(rawDomain);
        if (CustomDomainPolicy.isProtectedOrPlatformHost(
                normalizedHost, properties.baseDomain(), properties.protectedCustomDomains(), java.util.List.of())) {
            return new TlsEligibilityDecision(false, normalizedHost, null, null, "PROTECTED_HOST");
        }
        VerifiedDomainLookup match =
                repository.resolveVerifiedDomainViaLookupFn(normalizedHost).orElse(null);
        if (match == null || match.domainStatus() != DomainStatus.VERIFIED) {
            return new TlsEligibilityDecision(false, normalizedHost, null, null, "DOMAIN_NOT_VERIFIED");
        }
        if (match.tenantStatus() != TenantStatus.ACTIVE && match.tenantStatus() != TenantStatus.RESTRICTED) {
            return new TlsEligibilityDecision(
                    false, normalizedHost, match.tenantId(), match.tlsStatus(), "TENANT_INELIGIBLE");
        }
        if (match.tlsStatus() == TlsStatus.REVOKED) {
            return new TlsEligibilityDecision(
                    false, normalizedHost, match.tenantId(), match.tlsStatus(), "TLS_REVOKED");
        }
        // Eligible regardless of storefront_published and before tls_status reaches ACTIVE.
        return new TlsEligibilityDecision(true, normalizedHost, match.tenantId(), match.tlsStatus(), "ELIGIBLE");
    }

    private ProvisionTenantResult handleProvisionIdempotencyReplay(
            String idempotencyScope,
            String keyHash,
            String requestHash,
            UUID expectedActorUserId,
            boolean selfService) {
        IdempotencyRecord existing = repository
                .lockPlatformIdempotency(idempotencyScope, PROVISION_OPERATION, keyHash)
                .orElseThrow(() -> CommerceOsException.conflict("Idempotency state changed concurrently."));
        // Check actor ownership strictly before payload hash comparison so cross-account replays leak zero info.
        if (selfService && !Objects.equals(existing.actorUserId(), expectedActorUserId)) {
            throw CommerceOsException.forbidden("Access denied.");
        }
        if (!MessageDigest.isEqual(
                existing.requestHash().getBytes(StandardCharsets.UTF_8),
                requestHash.getBytes(StandardCharsets.UTF_8))) {
            if (selfService) {
                throw CommerceOsException.of(
                        ApiErrorCode.IDEMPOTENCY_CONFLICT,
                        "Idempotency-Key was already used with a different payload.");
            }
            throw CommerceOsException.conflict("Provision key was already used with a different payload.");
        }
        if (existing.resourceId() == null) {
            throw CommerceOsException.conflict("Tenant provisioning for this key did not reach completion.");
        }
        TenantRecord tenant = repository
                .findTenantById(existing.resourceId())
                .orElseThrow(() -> CommerceOsException.conflict("Provisioned tenant record not found."));
        String primaryHost = repository
                .findPrimaryVerifiedDomain(tenant.id())
                .map(TenantDomainRecord::normalizedHost)
                .orElse(SubdomainPolicy.managedSubdomainHost(tenant.slug(), properties.baseDomain()));
        return new ProvisionTenantResult(
                tenant.id(), tenant.slug(), primaryHost, tenant.status(), tenant.storefrontPublished(), true);
    }

    private void recordDualProvisionAudit(UUID tenantId, String slug, String primaryHost, Instant now) {
        String traceId = MDC.get("traceId");
        auditRecorder.recordPlatform(new PlatformAuditEntry(
                "system:provisioner",
                ActorType.SYSTEM,
                "TENANT_PROVISIONED",
                "tenant:" + tenantId,
                tenantId,
                AuditResult.SUCCESS,
                Map.of("slug", slug, "primaryHost", primaryHost),
                now,
                traceId));
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "system:provisioner",
                ActorType.SYSTEM,
                null,
                "TENANT_INITIALIZED",
                "tenant:" + tenantId,
                AuditResult.SUCCESS,
                Map.of("slug", slug, "primaryHost", primaryHost),
                now,
                traceId));
    }

    private Set<String> extraReservedSlugs() {
        return properties.reservedSubdomains().stream()
                .filter(Objects::nonNull)
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    private static Map<String, Object> buildBrandDefaults(String name, String tagline) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("storeName", name);
        if (tagline != null) {
            map.put("tagline", tagline);
        }
        return map;
    }

    private static Map<String, Object> initialOnboardingChecklist() {
        Map<String, Object> checklist = new LinkedHashMap<>();
        checklist.put("storeDetailsConfigured", false);
        checklist.put("taxProfileConfigured", false);
        checklist.put("shippingProfileConfigured", false);
        checklist.put("paymentTestVerified", false);
        checklist.put("livePaymentVerified", false);
        checklist.put("storefrontPublished", false);
        return checklist;
    }

    private static String normalizeProvisionKey(String key) {
        if (key == null || key.isBlank()) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "provisionKey is required.");
        }
        String trimmed = key.trim();
        if (trimmed.length() > 128) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "provisionKey exceeds maximum length.");
        }
        return trimmed;
    }

    private static String normalizeDisplayName(String name) {
        if (name == null || name.isBlank()) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Tenant name is required.");
        }
        String trimmed = name.trim();
        if (trimmed.length() < 2 || trimmed.length() > 120) {
            throw CommerceOsException.of(
                    ApiErrorCode.VALIDATION_FAILED, "Tenant name must be between 2 and 120 characters.");
        }
        return trimmed;
    }

    private static String validateTimezone(String rawTimezone) {
        String candidate = (rawTimezone == null || rawTimezone.isBlank()) ? "Asia/Kolkata" : rawTimezone.trim();
        try {
            ZoneId.of(candidate);
            return candidate;
        } catch (RuntimeException ex) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Invalid tenant timezone.");
        }
    }

    private static String normalizeOptionalText(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static String normalizeOptionalEmail(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String safeNull(String value) {
        return value == null ? "" : value;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
