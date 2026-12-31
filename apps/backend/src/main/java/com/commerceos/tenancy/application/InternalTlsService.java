package com.commerceos.tenancy.application;

import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.DnsRoutingTargetResolverPort.DnsRoutingRecords;
import com.commerceos.tenancy.application.DnsRoutingTargetResolverPort.RoutingLookupStatus;
import com.commerceos.tenancy.application.TenantModels.DomainStatus;
import com.commerceos.tenancy.application.TenantModels.DomainType;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TlsEligibilityDecision;
import com.commerceos.tenancy.application.TenantModels.TlsStatus;
import com.commerceos.tenancy.application.TenantModels.VerifiedDomainLookup;
import com.commerceos.tenancy.internal.cache.DomainRoutingCacheService;
import com.commerceos.tenancy.internal.cache.DomainRoutingInvalidationOutboxHandler;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Authoritative internal TLS issuance eligibility, bounded routing-target DNS readiness, and
 * version-/host-bound TLS activation coordinator.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>DNS proof, Caddy {@code ask} checks, or browser claims never activate {@code tls_status} or
 *       {@code routing_enabled}.
 *   <li>TLS readiness updates strictly bind to {@code domainId}, {@code normalizedHost}, and
 *       {@code expectedVersion}, locking tenant before domain so delayed activation after
 *       disconnect, suspension, archival, or host reassociation always fails closed ({@code 409}).
 *   <li>Micrometer metrics strictly use low-cardinality bounded labels — zero raw hostnames or
 *       tenant identifiers.
 * </ul>
 */
@Service
public class InternalTlsService {

    private static final String METRIC_ELIGIBILITY = "commerceos.tenancy.tls.eligibility";
    private static final String METRIC_STATUS_UPDATE = "commerceos.tenancy.tls.status_update";
    private static final Set<TlsStatus> ALLOWED_INTERNAL_TLS_TARGETS =
            Set.of(TlsStatus.PROVISIONING, TlsStatus.ACTIVE, TlsStatus.FAILED, TlsStatus.REVOKED);

    private final TenancyJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final OutboxPublisher outboxPublisher;
    private final DomainRoutingCacheService routingCacheService;
    private final DnsRoutingTargetResolverPort routingTargetResolver;
    private final AuditRecorder auditRecorder;
    private final TenancyProperties properties;
    private final Environment environment;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    private final AtomicLong askWindowEpochMinute = new AtomicLong(-1L);
    private final AtomicInteger askWindowCount = new AtomicInteger(0);

    public InternalTlsService(
            TenancyJdbcRepository repository,
            TenantTransactionExecutor tenantTxExecutor,
            OutboxPublisher outboxPublisher,
            DomainRoutingCacheService routingCacheService,
            DnsRoutingTargetResolverPort routingTargetResolver,
            AuditRecorder auditRecorder,
            TenancyProperties properties,
            Environment environment,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.routingCacheService = Objects.requireNonNull(routingCacheService, "routingCacheService must not be null");
        this.routingTargetResolver =
                Objects.requireNonNull(routingTargetResolver, "routingTargetResolver must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null;
    }

    public TlsEligibilityDecision evaluateTlsEligibility(String rawDomain) {
        if (!tryAcquireAskQuota()) {
            recordEligibilityMetric("denied", "RATE_LIMITED");
            return new TlsEligibilityDecision(false, null, null, null, "RATE_LIMITED");
        }
        final String normalizedHost;
        try {
            normalizedHost = HostnameNormalizer.normalizeDomainName(rawDomain);
        } catch (CommerceOsException ex) {
            recordEligibilityMetric("denied", "INVALID_HOSTNAME");
            return new TlsEligibilityDecision(false, null, null, null, "INVALID_HOSTNAME");
        }

        if (CustomDomainPolicy.isProtectedOrPlatformHost(
                normalizedHost,
                properties.baseDomain(),
                properties.protectedCustomDomains(),
                collectControlPlaneOrigins())) {
            recordEligibilityMetric("denied", "PROTECTED_HOST");
            return new TlsEligibilityDecision(false, normalizedHost, null, null, "PROTECTED_HOST");
        }

        final VerifiedDomainLookup match;
        try {
            match = repository.resolveVerifiedDomainViaLookupFn(normalizedHost).orElse(null);
        } catch (DataAccessException ex) {
            recordEligibilityMetric("denied", "UNAVAILABLE");
            return new TlsEligibilityDecision(false, normalizedHost, null, null, "UNAVAILABLE");
        }

        return evaluateVerifiedMatch(normalizedHost, match);
    }

    private TlsEligibilityDecision evaluateVerifiedMatch(String normalizedHost, VerifiedDomainLookup match) {
        if (match == null || match.domainStatus() != DomainStatus.VERIFIED) {
            recordEligibilityMetric("denied", "DOMAIN_NOT_VERIFIED");
            return new TlsEligibilityDecision(false, normalizedHost, null, null, "DOMAIN_NOT_VERIFIED");
        }
        if (match.tenantStatus() != TenantStatus.ACTIVE && match.tenantStatus() != TenantStatus.RESTRICTED) {
            recordEligibilityMetric("denied", "TENANT_INELIGIBLE");
            return new TlsEligibilityDecision(
                    false, normalizedHost, match.tenantId(), match.tlsStatus(), "TENANT_INELIGIBLE");
        }
        if (match.tlsStatus() == TlsStatus.REVOKED) {
            recordEligibilityMetric("denied", "TLS_REVOKED");
            return new TlsEligibilityDecision(
                    false, normalizedHost, match.tenantId(), match.tlsStatus(), "TLS_REVOKED");
        }
        if (match.domainType() == DomainType.CUSTOM && isBlockedCustomNamespace(normalizedHost)) {
            recordEligibilityMetric("denied", "PROTECTED_HOST");
            return new TlsEligibilityDecision(
                    false, normalizedHost, match.tenantId(), match.tlsStatus(), "PROTECTED_HOST");
        }
        if (properties.requireRoutingTargetBeforeTls() && match.domainType() == DomainType.CUSTOM) {
            RoutingTargetCheckResult targetCheck = checkRoutingTarget(normalizedHost);
            if (!"READY".equals(targetCheck.status())) {
                String reason = "NOT_CONFIGURED".equals(targetCheck.status())
                        ? "ROUTING_TARGET_NOT_CONFIGURED"
                        : "ROUTING_TARGET_NOT_READY";
                recordEligibilityMetric("denied", reason);
                return new TlsEligibilityDecision(false, normalizedHost, match.tenantId(), match.tlsStatus(), reason);
            }
        }
        // Eligible regardless of storefront_published and before tls_status reaches ACTIVE (no bootstrap circularity).
        recordEligibilityMetric("eligible", "ELIGIBLE");
        return new TlsEligibilityDecision(true, normalizedHost, match.tenantId(), match.tlsStatus(), "ELIGIBLE");
    }

    public TlsStatusUpdateResult updateTlsReadiness(
            UUID domainId, String rawHost, long expectedVersion, String rawTlsStatus, String rawReason) {
        Objects.requireNonNull(domainId, "domainId must not be null");
        if (expectedVersion < 1) {
            throw CommerceOsException.badRequest("expectedVersion must be >= 1.");
        }
        String normalizedHost = HostnameNormalizer.normalizeDomainName(rawHost);
        TlsStatus targetStatus = parseAllowedTargetStatus(rawTlsStatus);
        String reason = normalizeReason(rawReason);

        TenantDomainRecord initial = repository.findDomainById(domainId).orElseThrow(() -> {
            recordStatusUpdateMetric(targetStatus, "not_found");
            return CommerceOsException.notFound("Domain was not found.");
        });
        UUID tenantId = initial.tenantId();
        Instant now = clock.instant();

        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                TenantRecord tenant = repository
                        .lockTenantForAuthorization(tenantId)
                        .orElseThrow(() -> CommerceOsException.conflict("Tenant record not found."));
                TenantDomainRecord current = repository
                        .lockDomainByIdForTenant(tenantId, domainId)
                        .orElseThrow(() -> CommerceOsException.notFound("Domain was not found."));
                assertUpdatePreconditions(tenant, current, normalizedHost, expectedVersion, targetStatus);

                boolean routingEnabled =
                        current.domainType() == DomainType.SUBDOMAIN || targetStatus == TlsStatus.ACTIVE;
                int updated = repository.updateVerifiedDomainTlsStatusAtomically(
                        tenantId, domainId, normalizedHost, expectedVersion, targetStatus, routingEnabled, now);
                if (updated != 1) {
                    throw CommerceOsException.conflict("Domain state changed concurrently; TLS update rejected.");
                }
                TenantDomainRecord persisted = repository
                        .findDomainByIdForTenant(tenantId, domainId)
                        .orElseThrow(() -> CommerceOsException.conflict("Domain record could not be reloaded."));
                if (persisted.routingEnabled() != current.routingEnabled()
                        || persisted.tlsStatus() != current.tlsStatus()) {
                    enqueueInvalidationAndHint(
                            tenantId, domainId, normalizedHost, persisted.version(), targetStatus, now);
                }
                recordTlsAudit(tenantId, domainId, persisted, targetStatus, reason, now);
                recordStatusUpdateMetric(targetStatus, "updated");
                return new TlsStatusUpdateResult(
                        persisted.id(),
                        persisted.normalizedHost(),
                        persisted.status().name(),
                        persisted.tlsStatus().name(),
                        persisted.routingEnabled(),
                        persisted.version());
            });
        } catch (CommerceOsException ex) {
            recordStatusUpdateMetric(targetStatus, "rejected");
            throw ex;
        }
    }

    public RoutingTargetCheckResult checkRoutingTarget(String rawDomain) {
        String normalizedHost = HostnameNormalizer.normalizeDomainName(rawDomain);
        String expectedCname = properties.routingTargetCname() == null
                ? null
                : HostnameNormalizer.normalizeCustomDomainInput(properties.routingTargetCname());
        List<String> expectedIps = properties.routingTargetIps().stream()
                .filter(Objects::nonNull)
                .map(ip -> ip.trim().toLowerCase(Locale.ROOT))
                .filter(ip -> !ip.isEmpty())
                .toList();
        if (expectedCname == null && expectedIps.isEmpty()) {
            return new RoutingTargetCheckResult(normalizedHost, "NOT_CONFIGURED", false, null, List.of());
        }
        DnsRoutingRecords records = routingTargetResolver.lookupRoutingRecords(normalizedHost);
        if (records.status() == RoutingLookupStatus.TIMEOUT) {
            return new RoutingTargetCheckResult(normalizedHost, "TIMEOUT", true, expectedCname, expectedIps);
        }
        if (records.status() == RoutingLookupStatus.SERVFAIL || records.status() == RoutingLookupStatus.UNAVAILABLE) {
            return new RoutingTargetCheckResult(normalizedHost, "UNAVAILABLE", true, expectedCname, expectedIps);
        }
        boolean cnameMatch = expectedCname != null
                && records.cnameTargets().stream().anyMatch(c -> c.equalsIgnoreCase(expectedCname));
        boolean ipMatch = !expectedIps.isEmpty()
                && (records.ipv4Addresses().stream().anyMatch(ip -> expectedIps.contains(ip.toLowerCase(Locale.ROOT)))
                        || records.ipv6Addresses().stream()
                                .anyMatch(ip -> expectedIps.contains(ip.toLowerCase(Locale.ROOT))));
        if (cnameMatch || ipMatch) {
            return new RoutingTargetCheckResult(normalizedHost, "READY", true, expectedCname, expectedIps);
        }
        return new RoutingTargetCheckResult(normalizedHost, "MISMATCH", true, expectedCname, expectedIps);
    }

    private void assertUpdatePreconditions(
            TenantRecord tenant,
            TenantDomainRecord current,
            String normalizedHost,
            long expectedVersion,
            TlsStatus targetStatus) {
        if (!current.normalizedHost().equals(normalizedHost)) {
            throw CommerceOsException.conflict("TLS update hostname does not match current domain association.");
        }
        if (current.status() != DomainStatus.VERIFIED) {
            throw CommerceOsException.conflict(
                    "Unverified or disconnected domains cannot accept TLS lifecycle transitions.");
        }
        if (current.version() != expectedVersion) {
            throw CommerceOsException.conflict("Stale TLS update rejected because domain association version changed.");
        }
        if ((targetStatus == TlsStatus.ACTIVE || targetStatus == TlsStatus.PROVISIONING)
                && tenant.status() != TenantStatus.ACTIVE
                && tenant.status() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.conflict("Suspended or archived tenants cannot activate TLS or routing.");
        }
    }

    private void enqueueInvalidationAndHint(
            UUID tenantId, UUID domainId, String normalizedHost, long newVersion, TlsStatus targetStatus, Instant now) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("host", normalizedHost);
        payload.put("reason", "TLS_" + targetStatus.name());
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

    private void recordTlsAudit(
            UUID tenantId,
            UUID domainId,
            TenantDomainRecord persisted,
            TlsStatus targetStatus,
            String reason,
            Instant now) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("domainId", domainId.toString());
        meta.put("normalizedHost", persisted.normalizedHost());
        meta.put("tlsStatus", targetStatus.name());
        meta.put("routingEnabled", persisted.routingEnabled());
        meta.put("version", persisted.version());
        if (reason != null) {
            meta.put("reason", reason);
        }
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "internal:tls-control",
                ActorType.SYSTEM,
                null,
                "TENANT_DOMAIN_TLS_STATUS_UPDATED",
                "domain:" + domainId,
                AuditResult.SUCCESS,
                meta,
                now,
                MDC.get("traceId")));
    }

    private boolean isBlockedCustomNamespace(String normalizedHost) {
        try {
            CustomDomainPolicy.validateCustomDomainCandidate(
                    normalizedHost,
                    properties.baseDomain(),
                    properties.protectedCustomDomains(),
                    collectControlPlaneOrigins());
            return false;
        } catch (CommerceOsException ex) {
            return true;
        }
    }

    private boolean tryAcquireAskQuota() {
        long currentMinute = clock.instant().getEpochSecond() / 60L;
        long observed = askWindowEpochMinute.get();
        if (observed != currentMinute) {
            if (askWindowEpochMinute.compareAndSet(observed, currentMinute)) {
                askWindowCount.set(1);
                return true;
            }
        }
        return askWindowCount.incrementAndGet() <= properties.tlsAskMaxRequestsPerMinute();
    }

    private static TlsStatus parseAllowedTargetStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.badRequest("tlsStatus is required.");
        }
        final TlsStatus parsed;
        try {
            parsed = TlsStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.badRequest("Unsupported tlsStatus value.");
        }
        if (!ALLOWED_INTERNAL_TLS_TARGETS.contains(parsed)) {
            throw CommerceOsException.badRequest("tlsStatus cannot transition to PENDING via internal TLS callback.");
        }
        return parsed;
    }

    private static String normalizeReason(String rawReason) {
        if (rawReason == null) {
            return null;
        }
        String trimmed = rawReason.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= 160 ? trimmed : trimmed.substring(0, 160);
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

    private void recordEligibilityMetric(String outcome, String reason) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter(METRIC_ELIGIBILITY, "outcome", outcome, "reason", reason)
                    .increment();
        }
    }

    private void recordStatusUpdateMetric(TlsStatus status, String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter(METRIC_STATUS_UPDATE, "status", status.name(), "outcome", outcome)
                    .increment();
        }
    }

    public record TlsStatusUpdateResult(
            UUID domainId,
            String normalizedHost,
            String domainStatus,
            String tlsStatus,
            boolean routingEnabled,
            long version) {}

    public record RoutingTargetCheckResult(
            String normalizedHost, String status, boolean configured, String expectedCname, List<String> expectedIps) {}
}
