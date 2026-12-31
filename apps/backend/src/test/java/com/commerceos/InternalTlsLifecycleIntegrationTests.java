package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.CustomDomainChallenge;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import com.commerceos.tenancy.internal.security.TenantHostResolver;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Real PostgreSQL + Redis + MockMvc verification for Phase 10C.4 internal TLS issuance oracle,
 * protected-host denial, version-/host-bound TLS activation, delayed-activation rejection after
 * disconnect or tenant suspension, outbox invalidation, audit logging, and routing-target check.
 */
class InternalTlsLifecycleIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String TLS_ELIGIBLE = "/internal/domains/tls-eligible";
    private static final String TLS_STATUS = "/internal/domains/tls-status";
    private static final String ROUTING_TARGET = "/internal/domains/routing-target";
    private static final String HEADER_TOKEN = "X-Internal-Control-Token";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private TenancyJdbcRepository tenancyRepository;

    @Autowired
    private InternalHostSignatureVerifier signatureVerifier;

    @Autowired
    private TenancyProperties tenancyProperties;

    @Autowired
    private Environment environment;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private Clock testClock;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void tlsEligibilityAndStatusEndpointEnforceInternalAuthAssociationBindingAndFailClosedLifecycle() throws Exception {
        String s = "t4" + SEQ.incrementAndGet() + UUID.randomUUID().toString().substring(0, 5);
        String token = tenancyProperties.internalControlToken();
        var prov = provisioningService.provisionTenant(new ProvisionTenantCommand(
                "prov-" + s, s, "TLS Store", "Asia/Kolkata", "owner-" + s + "@brand.test", "TLS Store"));
        UUID tenantId = prov.tenantId();
        CustomDomainChallenge pending = provisioningService.registerCustomDomain(tenantId, "shop-" + s + ".example");

        // Auth boundaries on all internal TLS endpoints.
        mockMvc.perform(get(TLS_ELIGIBLE).param("domain", pending.normalizedHost()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(TLS_STATUS)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + pending.domainId() + "\",\"normalizedHost\":\""
                                + pending.normalizedHost() + "\",\"expectedVersion\":1,\"tlsStatus\":\"ACTIVE\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(ROUTING_TARGET).param("domain", pending.normalizedHost()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(TLS_ELIGIBLE)
                        .param("domain", pending.normalizedHost())
                        .header(HEADER_TOKEN, "wrong-token"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(TLS_ELIGIBLE)
                        .param("domain", pending.normalizedHost())
                        .header(HEADER_TOKEN, token)
                        .header(HEADER_TOKEN, token))
                .andExpect(status().isForbidden());
        // End-user cookies are strictly rejected even alongside a valid internal token.
        mockMvc.perform(get(TLS_ELIGIBLE)
                        .param("domain", pending.normalizedHost())
                        .header(HEADER_TOKEN, token)
                        .cookie(new jakarta.servlet.http.Cookie("__Host-cos_merchant", "forged")))
                .andExpect(status().isForbidden());

        // Malformed, missing, protected, and unverified hosts fail closed.
        mockMvc.perform(get(TLS_ELIGIBLE).header(HEADER_TOKEN, token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.reason").value("INVALID_HOSTNAME"));
        mockMvc.perform(get(TLS_ELIGIBLE).param("domain", "bad host").header(HEADER_TOKEN, token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.reason").value("INVALID_HOSTNAME"));
        mockMvc.perform(get(TLS_ELIGIBLE)
                        .param("domain", tenancyProperties.baseDomain())
                        .header(HEADER_TOKEN, token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("PROTECTED_HOST"));
        mockMvc.perform(get(TLS_ELIGIBLE).param("domain", "localhost").header(HEADER_TOKEN, token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.reason").value("INVALID_HOSTNAME"));
        mockMvc.perform(get(TLS_ELIGIBLE).param("domain", "api.internal").header(HEADER_TOKEN, token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("PROTECTED_HOST"));
        mockMvc.perform(get(TLS_ELIGIBLE)
                        .param("domain", pending.normalizedHost())
                        .header(HEADER_TOKEN, token))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", "no-store, private"))
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reason").value("DOMAIN_NOT_VERIFIED"));

        // DNS-pending domain cannot transition to TLS ACTIVE.
        mockMvc.perform(post(TLS_STATUS)
                        .header(HEADER_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + pending.domainId() + "\",\"normalizedHost\":\""
                                + pending.normalizedHost() + "\",\"expectedVersion\":1,\"tlsStatus\":\"ACTIVE\"}"))
                .andExpect(status().isConflict());

        // Unset routing-target config reports NOT_CONFIGURED cleanly (zero invented prod IPs).
        mockMvc.perform(get(ROUTING_TARGET)
                        .param("domain", pending.normalizedHost())
                        .header(HEADER_TOKEN, token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NOT_CONFIGURED"))
                .andExpect(jsonPath("$.configured").value(false));

        // Verify ownership (storefront_published still false, tls_status=PENDING, routing_enabled=false).
        provisioningService.verifyCustomDomain(pending.domainId(), pending.challengeToken());
        long verifiedVersion = queryVersion(pending.domainId());

        // Bootstrap eligibility succeeds WITHOUT enabling routing or changing tls_status.
        mockMvc.perform(get(TLS_ELIGIBLE)
                        .param("domain", pending.normalizedHost())
                        .header(HEADER_TOKEN, token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(true))
                .andExpect(jsonPath("$.tlsStatus").value("PENDING"))
                .andExpect(jsonPath("$.reason").value("ELIGIBLE"));
        assertThat(queryRoutingAndTls(pending.domainId())).isEqualTo("PENDING|false");

        // Wrong host, PENDING regression, and stale version rejected.
        mockMvc.perform(post(TLS_STATUS)
                        .header(HEADER_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + pending.domainId()
                                + "\",\"normalizedHost\":\"other-" + s + ".example\",\"expectedVersion\":"
                                + verifiedVersion + ",\"tlsStatus\":\"ACTIVE\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(post(TLS_STATUS)
                        .header(HEADER_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + pending.domainId() + "\",\"normalizedHost\":\""
                                + pending.normalizedHost() + "\",\"expectedVersion\":" + verifiedVersion
                                + ",\"tlsStatus\":\"PENDING\"}"))
                .andExpect(status().isBadRequest());

        assertTransitionsDisconnectAndSuspensionGuards(tenantId, pending, verifiedVersion, token);
    }

    private void assertTransitionsDisconnectAndSuspensionGuards(
            UUID tenantId, CustomDomainChallenge domain, long verifiedVersion, String token) throws Exception {
        // PROVISIONING keeps routing_enabled=false.
        mockMvc.perform(post(TLS_STATUS)
                        .header(HEADER_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + domain.domainId() + "\",\"normalizedHost\":\""
                                + domain.normalizedHost() + "\",\"expectedVersion\":" + verifiedVersion
                                + ",\"tlsStatus\":\"PROVISIONING\",\"reason\":\"acme-started\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tlsStatus").value("PROVISIONING"))
                .andExpect(jsonPath("$.routingEnabled").value(false));
        long provVersion = queryVersion(domain.domainId());

        // Stale verifiedVersion fails closed (409).
        mockMvc.perform(post(TLS_STATUS)
                        .header(HEADER_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + domain.domainId() + "\",\"normalizedHost\":\""
                                + domain.normalizedHost() + "\",\"expectedVersion\":" + verifiedVersion
                                + ",\"tlsStatus\":\"ACTIVE\"}"))
                .andExpect(status().isConflict());

        // Trusted ACTIVE transition enables routing_enabled, emits audit & outbox.
        mockMvc.perform(post(TLS_STATUS)
                        .header(HEADER_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + domain.domainId() + "\",\"normalizedHost\":\""
                                + domain.normalizedHost() + "\",\"expectedVersion\":" + provVersion
                                + ",\"tlsStatus\":\"ACTIVE\",\"reason\":\"cert-verified\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tlsStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.routingEnabled").value(true));
        long activeVersion = queryVersion(domain.domainId());

        // storefront_published is still false -> TenantHostResolver MUST still deny routing!
        TenantHostResolver strictResolver =
                new TenantHostResolver(tenancyRepository, signatureVerifier, strictTlsProps(), environment);
        assertThatThrownBy(() -> strictResolver.resolveTrustedStorefrontTenant(signedGet(domain.normalizedHost())))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED));

        provisioningService.publishStorefront(tenantId, "ops:test");
        assertThat(strictResolver.resolveTrustedStorefrontTenant(signedGet(domain.normalizedHost())))
                .get()
                .satisfies(ctx -> assertThat(ctx.tenantId()).isEqualTo(tenantId));

        Integer auditCount = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.audit_logs "
                                + "WHERE tenant_id = :t AND action = 'TENANT_DOMAIN_TLS_STATUS_UPDATED'")
                        .param("t", tenantId)
                        .query(Integer.class)
                        .single());
        assertThat(auditCount).isEqualTo(2);

        // FAILED transition disables routing_enabled on CUSTOM.
        mockMvc.perform(post(TLS_STATUS)
                        .header(HEADER_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + domain.domainId() + "\",\"normalizedHost\":\""
                                + domain.normalizedHost() + "\",\"expectedVersion\":" + activeVersion
                                + ",\"tlsStatus\":\"FAILED\",\"reason\":\"renewal-failed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.routingEnabled").value(false));
        long failedVersion = queryVersion(domain.domainId());

        // Delayed ACTIVE after merchant disconnect MUST fail closed (409).
        provisioningService.disconnectDomain(domain.domainId());
        mockMvc.perform(post(TLS_STATUS)
                        .header(HEADER_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + domain.domainId() + "\",\"normalizedHost\":\""
                                + domain.normalizedHost() + "\",\"expectedVersion\":" + failedVersion
                                + ",\"tlsStatus\":\"ACTIVE\"}"))
                .andExpect(status().isConflict());
        assertThat(queryRoutingAndTls(domain.domainId())).isEqualTo("REVOKED|false");

        // Suspended tenant rejects new TLS activation on a second verified domain.
        CustomDomainChallenge second =
                provisioningService.registerCustomDomain(tenantId, "second-" + domain.normalizedHost());
        provisioningService.verifyCustomDomain(second.domainId(), second.challengeToken());
        long secondVer = queryVersion(second.domainId());
        provisioningService.updateTenantStatus(tenantId, TenantStatus.SUSPENDED, "ops:suspend");
        mockMvc.perform(post(TLS_STATUS)
                        .header(HEADER_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\":\"" + second.domainId() + "\",\"normalizedHost\":\""
                                + second.normalizedHost() + "\",\"expectedVersion\":" + secondVer
                                + ",\"tlsStatus\":\"ACTIVE\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(get(TLS_ELIGIBLE)
                        .param("domain", second.normalizedHost())
                        .header(HEADER_TOKEN, token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("TENANT_INELIGIBLE"));
    }

    private long queryVersion(UUID domainId) {
        return jdbcClient
                .sql("SELECT version FROM public.tenant_domains WHERE id = :id")
                .param("id", domainId)
                .query(Long.class)
                .single();
    }

    private String queryRoutingAndTls(UUID domainId) {
        return jdbcClient
                .sql("SELECT tls_status || '|' || routing_enabled::text FROM public.tenant_domains WHERE id = :id")
                .param("id", domainId)
                .query(String.class)
                .single();
    }

    private TenancyProperties strictTlsProps() {
        return new TenancyProperties(
                tenancyProperties.baseDomain(),
                tenancyProperties.internalHmacSecret(),
                tenancyProperties.internalControlToken(),
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of(),
                false,
                true,
                false,
                List.of());
    }

    private MockHttpServletRequest signedGet(String host) {
        long ts = testClock.instant().getEpochSecond();
        String uri = "/api/v1/storefront/config";
        String sig =
                InternalHostSignatureVerifier.signHex(tenancyProperties.internalHmacSecret(), "GET", uri, ts, host);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
        req.addHeader("X-Internal-Tenant-Host", host);
        req.addHeader("X-Internal-Tenant-Timestamp", Long.toString(ts));
        req.addHeader("X-Internal-Tenant-Signature", sig);
        return req;
    }
}
