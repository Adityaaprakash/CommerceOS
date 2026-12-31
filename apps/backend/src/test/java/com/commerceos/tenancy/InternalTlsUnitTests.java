package com.commerceos.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.CustomDomainPolicy;
import com.commerceos.tenancy.application.DnsRoutingTargetResolverPort;
import com.commerceos.tenancy.application.DnsRoutingTargetResolverPort.DnsRoutingRecords;
import com.commerceos.tenancy.application.DnsRoutingTargetResolverPort.RoutingLookupStatus;
import com.commerceos.tenancy.application.InternalTlsService;
import com.commerceos.tenancy.application.InternalTlsService.RoutingTargetCheckResult;
import com.commerceos.tenancy.application.TenantModels.DomainStatus;
import com.commerceos.tenancy.application.TenantModels.DomainType;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TlsEligibilityDecision;
import com.commerceos.tenancy.application.TenantModels.TlsStatus;
import com.commerceos.tenancy.application.TenantModels.VerifiedDomainLookup;
import com.commerceos.tenancy.internal.cache.DomainRoutingCacheService;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.config.TenancyStartupValidator;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.mock.env.MockEnvironment;

class InternalTlsUnitTests {

    private static final Instant NOW = Instant.parse("2026-12-31T08:00:00Z");

    @Test
    void startupValidatorChecksTlsRateLimitAndRoutingTargetConfig() {
        MockEnvironment env = new MockEnvironment();
        TenancyProperties badRate = props(-1, null, List.of(), false);
        assertThatThrownBy(() -> new TenancyStartupValidator(badRate, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tls-ask-max-requests-per-minute");

        TenancyProperties tooHighRate = props(10_001, null, List.of(), false);
        assertThatThrownBy(() -> new TenancyStartupValidator(tooHighRate, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tls-ask-max-requests-per-minute");

        TenancyProperties badIp = props(60, null, List.of("not-an-ip"), false);
        assertThatThrownBy(() -> new TenancyStartupValidator(badIp, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("routing-target-ips");

        TenancyProperties valid = props(60, "edge.commerceos.example", List.of("203.0.113.10", "2001:db8::10"), true);
        new TenancyStartupValidator(valid, env).afterPropertiesSet();
    }

    @Test
    void protectedHostPolicyBlocksControlPlaneAndLoopbackButAllowsTenantSubdomains() {
        List<String> protectedDomains = List.of("reserved.partner.example");
        List<String> origins = List.of("https://app.commerceos.example", "https://admin.commerceos.example");

        assertThat(CustomDomainPolicy.isProtectedOrPlatformHost(
                        "localhost", "commerceos.example", protectedDomains, origins))
                .isTrue();
        assertThat(CustomDomainPolicy.isProtectedOrPlatformHost(
                        "api.internal", "commerceos.example", protectedDomains, origins))
                .isTrue();
        assertThat(CustomDomainPolicy.isProtectedOrPlatformHost(
                        "commerceos.example", "commerceos.example", protectedDomains, origins))
                .isTrue();
        assertThat(CustomDomainPolicy.isProtectedOrPlatformHost(
                        "app.commerceos.example", "commerceos.example", protectedDomains, origins))
                .isTrue();
        assertThat(CustomDomainPolicy.isProtectedOrPlatformHost(
                        "sub.reserved.partner.example", "commerceos.example", protectedDomains, origins))
                .isTrue();
        assertThat(CustomDomainPolicy.isProtectedOrPlatformHost(
                        "kitroom.commerceos.example", "commerceos.example", protectedDomains, origins))
                .isFalse();
        assertThat(CustomDomainPolicy.isProtectedOrPlatformHost(
                        "shop.brand.example", "commerceos.example", protectedDomains, origins))
                .isFalse();
    }

    @Test
    void eligibilityPolicyFailsClosedEnforcesRateLimitAndUsesLowCardinalityMetrics() {
        TenancyJdbcRepository repo = mock(TenancyJdbcRepository.class);
        DnsRoutingTargetResolverPort dns = mock(DnsRoutingTargetResolverPort.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        StaticListableBeanFactory bf = new StaticListableBeanFactory();
        bf.addBean("meterRegistry", meterRegistry);

        UUID tenantId = UUID.randomUUID();
        when(repo.resolveVerifiedDomainViaLookupFn("pending-tls.brand.example"))
                .thenReturn(Optional.of(new VerifiedDomainLookup(
                        tenantId,
                        "brand",
                        TenantStatus.ACTIVE,
                        false,
                        "pending-tls.brand.example",
                        DomainType.CUSTOM,
                        DomainStatus.VERIFIED,
                        TlsStatus.PENDING,
                        false)));
        when(repo.resolveVerifiedDomainViaLookupFn("revoked.brand.example"))
                .thenReturn(Optional.of(new VerifiedDomainLookup(
                        tenantId,
                        "brand",
                        TenantStatus.ACTIVE,
                        true,
                        "revoked.brand.example",
                        DomainType.CUSTOM,
                        DomainStatus.VERIFIED,
                        TlsStatus.REVOKED,
                        false)));
        when(repo.resolveVerifiedDomainViaLookupFn("db-down.brand.example"))
                .thenThrow(new QueryTimeoutException("PostgreSQL timeout"));

        MockEnvironment env = new MockEnvironment()
                .withProperty("commerceos.auth.trusted-origins.platform[0]", "https://admin.commerceos.example");
        InternalTlsService service = new InternalTlsService(
                repo,
                mock(TenantTransactionExecutor.class),
                mock(OutboxPublisher.class),
                mock(DomainRoutingCacheService.class),
                dns,
                mock(AuditRecorder.class),
                props(5, null, List.of(), false),
                env,
                Clock.fixed(NOW, ZoneOffset.UTC),
                bf.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));

        TlsEligibilityDecision pending = service.evaluateTlsEligibility("pending-tls.brand.example");
        assertThat(pending.eligible()).isTrue();
        assertThat(pending.reason()).isEqualTo("ELIGIBLE");

        assertThat(service.evaluateTlsEligibility("revoked.brand.example").reason())
                .isEqualTo("TLS_REVOKED");
        assertThat(service.evaluateTlsEligibility("admin.commerceos.example").reason())
                .isEqualTo("PROTECTED_HOST");
        assertThat(service.evaluateTlsEligibility("bad host,x").reason()).isEqualTo("INVALID_HOSTNAME");
        assertThat(service.evaluateTlsEligibility("db-down.brand.example").reason())
                .isEqualTo("UNAVAILABLE");
        // 6th call within the same minute exceeds quota of 5.
        assertThat(service.evaluateTlsEligibility("pending-tls.brand.example").reason())
                .isEqualTo("RATE_LIMITED");

        meterRegistry
                .getMeters()
                .forEach(meter -> meter.getId().getTags().forEach(tag -> {
                    assertThat(tag.getKey()).isIn("outcome", "reason");
                    assertThat(tag.getValue()).doesNotContain("brand.example");
                }));
    }

    @Test
    void routingTargetReadinessIsConfigDrivenWithZeroUnconfiguredDnsCalls() {
        DnsRoutingTargetResolverPort dns = mock(DnsRoutingTargetResolverPort.class);
        InternalTlsService unconfigured = buildService(props(100, null, List.of(), false), dns);
        RoutingTargetCheckResult nc = unconfigured.checkRoutingTarget("shop.brand.example");
        assertThat(nc.status()).isEqualTo("NOT_CONFIGURED");
        assertThat(nc.configured()).isFalse();
        verifyNoInteractions(dns);

        when(dns.lookupRoutingRecords("cname.brand.example"))
                .thenReturn(new DnsRoutingRecords(
                        "cname.brand.example",
                        RoutingLookupStatus.FOUND,
                        List.of("edge.commerceos.example"),
                        List.of(),
                        List.of()));
        when(dns.lookupRoutingRecords("apex.brand.example"))
                .thenReturn(new DnsRoutingRecords(
                        "apex.brand.example",
                        RoutingLookupStatus.FOUND,
                        List.of(),
                        List.of("203.0.113.10"),
                        List.of()));
        when(dns.lookupRoutingRecords("mismatch.brand.example"))
                .thenReturn(new DnsRoutingRecords(
                        "mismatch.brand.example",
                        RoutingLookupStatus.FOUND,
                        List.of("other.example"),
                        List.of("198.51.100.7"),
                        List.of()));
        when(dns.lookupRoutingRecords("slow.brand.example"))
                .thenReturn(DnsRoutingRecords.ofStatus("slow.brand.example", RoutingLookupStatus.TIMEOUT));

        InternalTlsService configured =
                buildService(props(100, "edge.commerceos.example", List.of("203.0.113.10"), true), dns);
        assertThat(configured.checkRoutingTarget("cname.brand.example").status())
                .isEqualTo("READY");
        assertThat(configured.checkRoutingTarget("apex.brand.example").status()).isEqualTo("READY");
        assertThat(configured.checkRoutingTarget("mismatch.brand.example").status())
                .isEqualTo("MISMATCH");
        assertThat(configured.checkRoutingTarget("slow.brand.example").status()).isEqualTo("TIMEOUT");
    }

    private static InternalTlsService buildService(TenancyProperties props, DnsRoutingTargetResolverPort dns) {
        return new InternalTlsService(
                mock(TenancyJdbcRepository.class),
                mock(TenantTransactionExecutor.class),
                mock(OutboxPublisher.class),
                mock(DomainRoutingCacheService.class),
                dns,
                mock(AuditRecorder.class),
                props,
                new MockEnvironment(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                null);
    }

    private static TenancyProperties props(int maxAskPerMin, String cname, List<String> ips, boolean requireTarget) {
        return new TenancyProperties(
                "commerceos.example",
                "",
                "ctrl-token-long-enough-123456789012",
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of(),
                false,
                true,
                false,
                List.of(),
                "https://app.commerceos.example",
                Duration.ofHours(72),
                List.of(),
                Duration.ofHours(72),
                10,
                Duration.ofMinutes(15),
                maxAskPerMin,
                cname,
                ips,
                requireTarget);
    }
}
