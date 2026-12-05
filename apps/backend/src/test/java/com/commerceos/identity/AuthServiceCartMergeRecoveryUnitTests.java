package com.commerceos.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.commerceos.identity.application.AuthDtos.LoginRequest;
import com.commerceos.identity.application.AuthDtos.SessionResponse;
import com.commerceos.identity.application.AuthService;
import com.commerceos.identity.internal.audit.IdentityAuditHelper;
import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityAccount;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityStatus;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.identity.internal.persistence.IdentityJdbcRepository;
import com.commerceos.identity.internal.ratelimit.RedisAuthRateLimiter;
import com.commerceos.identity.internal.security.AudienceResolver;
import com.commerceos.identity.internal.security.AudienceResolver.ResolvedRequestBoundary;
import com.commerceos.identity.internal.security.CsrfTokenService;
import com.commerceos.identity.internal.security.PasswordService;
import com.commerceos.identity.internal.security.SessionCookieCodec;
import com.commerceos.identity.internal.security.SessionService;
import com.commerceos.identity.internal.security.SessionService.IssuedSession;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.MerchantMfaRequirementPort;
import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.shared.security.ShopperCartLoginMergePort;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class AuthServiceCartMergeRecoveryUnitTests {

    @Test
    @SuppressWarnings("unchecked")
    void loginCommitsVerifiedShopperSessionAndPreservesGuestCartWhenMergeFailsRecoverably() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-04T08:00:00Z");

        IdentityJdbcRepository repo = mock(IdentityJdbcRepository.class);
        PasswordService pwd = mock(PasswordService.class);
        SessionService sessions = mock(SessionService.class);
        SessionCookieCodec cookieCodec = mock(SessionCookieCodec.class);
        CsrfTokenService csrf = mock(CsrfTokenService.class);
        AudienceResolver audience = mock(AudienceResolver.class);
        RedisAuthRateLimiter rateLimiter = mock(RedisAuthRateLimiter.class);
        AuthEmailDeliveryPort email = mock(AuthEmailDeliveryPort.class);
        IdentityAuditHelper audit = mock(IdentityAuditHelper.class);
        String hmacKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        AuthProperties props = new AuthProperties(hmacKey, hmacKey, null, null, null, null, null, null, null);
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        when(txMgr.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        TenantTransactionExecutor tenantTx = mock(TenantTransactionExecutor.class);
        when(tenantTx.executeInTenantReadOnlyTransaction(eq(tenantId), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(tenantTx.executeInTenantTransaction(eq(tenantId), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());

        ObjectProvider<MerchantMfaRequirementPort> mfaProvider = mock(ObjectProvider.class);
        ShopperCartLoginMergePort failingMerge = mock(ShopperCartLoginMergePort.class);
        when(failingMerge.mergeGuestCartOnLogin(eq(tenantId), eq(userId), any(), any(), any()))
                .thenThrow(new IllegalStateException("Simulated transient DB failure"));
        ObjectProvider<ShopperCartLoginMergePort> mergeProvider = mock(ObjectProvider.class);
        when(mergeProvider.getIfAvailable()).thenReturn(failingMerge);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

        IdentityAccount account = new IdentityAccount(
                userId,
                AuthAudience.SHOPPER,
                tenantId,
                "shopper@kitroom.test",
                "hash",
                "Shopper",
                IdentityStatus.ACTIVE,
                now,
                now,
                1L,
                false,
                false);
        when(repo.findByEmail(AuthAudience.SHOPPER, tenantId, "shopper@kitroom.test"))
                .thenReturn(Optional.of(account));
        when(repo.lockById(AuthAudience.SHOPPER, tenantId, userId)).thenReturn(Optional.of(account));
        when(pwd.matches("GoodPass!2026Z", "hash")).thenReturn(true);
        when(sessions.createSession(eq(account), eq(AuthSessionState.AUTHENTICATED), any(), any()))
                .thenReturn(new IssuedSession(
                        new AuthenticatedActor(
                                userId,
                                AuthAudience.SHOPPER,
                                AuthSessionState.AUTHENTICATED,
                                tenantId,
                                UUID.randomUUID(),
                                null,
                                false),
                        "raw-session-token",
                        "csrf-token-123",
                        now.plus(Duration.ofHours(24)),
                        now.plus(Duration.ofDays(30))));

        AuthService service = new AuthService(
                repo,
                pwd,
                sessions,
                cookieCodec,
                csrf,
                audience,
                rateLimiter,
                email,
                audit,
                props,
                clock,
                txMgr,
                tenantTx,
                mfaProvider,
                mergeProvider,
                events);

        ResolvedRequestBoundary boundary = new ResolvedRequestBoundary(
                AuthAudience.SHOPPER,
                "https://kitroom.commerceos.local",
                new ResolvedTenantContext(tenantId, "https://kitroom.commerceos.local", true));

        SessionResponse res = service.login(
                new LoginRequest("shopper@kitroom.test", "GoodPass!2026Z"),
                boundary,
                new MockHttpServletRequest(),
                new MockHttpServletResponse());

        assertThat(res.authenticated()).isTrue();
        assertThat(res.cartMerge()).isNotNull();
        assertThat(res.cartMerge().attempted()).isTrue();
        assertThat(res.cartMerge().merged()).isFalse();
        assertThat(res.cartMerge().guestTokenCleared()).isFalse();
        assertThat(res.cartMerge().warnings()).hasSize(1);
        assertThat(res.cartMerge().warnings().getFirst().reasonCode()).isEqualTo("MERGE_RETRY_REQUIRED");
    }
}
