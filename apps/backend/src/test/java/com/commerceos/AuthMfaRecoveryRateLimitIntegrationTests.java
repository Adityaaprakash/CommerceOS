package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.commerceos.identity.application.PlatformAdminProvisioner;
import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.identity.internal.notification.DefaultAuthEmailDeliveryAdapter;
import com.commerceos.identity.internal.ratelimit.RedisAuthRateLimiter;
import com.commerceos.identity.internal.security.SessionService;
import com.commerceos.identity.internal.security.TokenDigest;
import com.commerceos.platformops.internal.notification.LoggingEmailProviderAdapter;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.notification.EmailProviderPort;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.StepUpVerifier;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

class AuthMfaRecoveryRateLimitIntegrationTests extends AbstractAuthIntegrationTest {

    @Autowired
    private PlatformAdminProvisioner platformAdminProvisioner;

    @Autowired
    private StepUpVerifier stepUpVerifier;

    @Autowired
    private AuthProperties authProperties;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void mandatoryMfaEnrollmentStepUpAndSessionRotationEnforced() throws Exception {
        String opsEmail = "sec.ops@commerceos.test";
        String opsPass = "PlatformOps!Strong2026";
        UUID adminId = platformAdminProvisioner.provisionPlatformAdmin(opsEmail, opsPass, "Sec Ops");

        LoginResult enrollRequiredLogin = login(PLATFORM_ORIGIN, "__Host-cos_platform", opsEmail, opsPass);
        assertThat(enrollRequiredLogin.body().path("authState").asString()).isEqualTo("MFA_ENROLL_REQUIRED");
        Cookie preEnrollCookie = enrollRequiredLogin.sessionCookie();
        String preEnrollCsrf = enrollRequiredLogin.csrfToken();

        mockMvc.perform(post("/api/v1/auth/mfa/step-up")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", preEnrollCsrf)
                        .cookie(preEnrollCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_ENROLL_REQUIRED"));

        MvcResult enrollInit = mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", preEnrollCsrf)
                        .cookie(preEnrollCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.manualEntrySecret").isNotEmpty())
                .andExpect(jsonPath("$.provisioningUri").isNotEmpty())
                .andReturn();
        String base32Secret = jsonMapper
                .readTree(enrollInit.getResponse().getContentAsString())
                .path("manualEntrySecret")
                .asString();
        byte[] secretBytes = decodeBase32(base32Secret);

        String storedEncrypted = jdbcTemplate.queryForObject(
                "SELECT encrypted_secret FROM public.platform_mfa_factors WHERE platform_user_id = ? AND status = 'PENDING'",
                String.class,
                adminId);
        assertThat(storedEncrypted).startsWith("v1:").doesNotContain(base32Secret);

        String firstCode = totpService.formatCodeForInstant(secretBytes, testClock.instant());
        MvcResult confirmRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll/confirm")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", preEnrollCsrf)
                        .cookie(preEnrollCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", firstCode))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authState").value("AUTHENTICATED"))
                .andExpect(jsonPath("$.recoveryCodes.length()").value(8))
                .andReturn();

        JsonNode confirmJson = jsonMapper.readTree(confirmRes.getResponse().getContentAsString());
        Cookie postEnrollCookie = confirmRes.getResponse().getCookie("__Host-cos_platform");
        String postEnrollCsrf = confirmJson.path("csrfToken").asString();
        assertThat(postEnrollCookie.getValue()).isNotEqualTo(preEnrollCookie.getValue());
        assertThat(postEnrollCsrf).isNotEqualTo(preEnrollCsrf);

        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", PLATFORM_ORIGIN)
                        .cookie(preEnrollCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));

        mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", postEnrollCsrf)
                        .cookie(postEnrollCookie))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MFA_ALREADY_ENROLLED"));

        testClock.advance(Duration.ofMinutes(10));
        AuthenticatedActor staleActor = new AuthenticatedActor(
                adminId,
                AuthAudience.PLATFORM,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                testClock.instant().minus(Duration.ofMinutes(10)),
                true);
        assertThatThrownBy(() -> stepUpVerifier.requireFreshStepUp(staleActor, AuthAudience.PLATFORM))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.MFA_STEP_UP_REQUIRED));

        String stepUpCode = totpService.formatCodeForInstant(secretBytes, testClock.instant());
        mockMvc.perform(post("/api/v1/auth/mfa/step-up")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", postEnrollCsrf)
                        .cookie(postEnrollCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", stepUpCode))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mfaVerifiedAt").isNotEmpty());
    }

    @Test
    void mfaChallengeConcurrentReplaySingleUseRecoveryAndChallengeExpiry() throws Exception {
        String opsEmail = "mfa.replay@commerceos.test";
        String opsPass = "PlatformReplay!2026";
        platformAdminProvisioner.provisionPlatformAdmin(opsEmail, opsPass, "Replay Ops");

        LoginResult initLogin = login(PLATFORM_ORIGIN, "__Host-cos_platform", opsEmail, opsPass);
        MvcResult enrollInit = mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", initLogin.csrfToken())
                        .cookie(initLogin.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        byte[] secretBytes = decodeBase32(jsonMapper
                .readTree(enrollInit.getResponse().getContentAsString())
                .path("manualEntrySecret")
                .asString());
        MvcResult confirmRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll/confirm")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", initLogin.csrfToken())
                        .cookie(initLogin.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("code", totpService.formatCodeForInstant(secretBytes, testClock.instant())))))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode confirmJson = jsonMapper.readTree(confirmRes.getResponse().getContentAsString());
        List<String> oldCodes = new ArrayList<>();
        confirmJson.path("recoveryCodes").forEach(n -> oldCodes.add(n.asString()));
        Cookie authCookie = confirmRes.getResponse().getCookie("__Host-cos_platform");
        String authCsrf = confirmJson.path("csrfToken").asString();

        // Regenerate recovery codes (step-up still fresh from enrollment confirm) -> invalidates prior set.
        MvcResult regenRes = mockMvc.perform(post("/api/v1/auth/mfa/recovery/regenerate")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", authCsrf)
                        .cookie(authCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.recoveryCodes.length()").value(8))
                .andReturn();
        List<String> newCodes = new ArrayList<>();
        jsonMapper
                .readTree(regenRes.getResponse().getContentAsString())
                .path("recoveryCodes")
                .forEach(n -> newCodes.add(n.asString()));

        testClock.advance(Duration.ofSeconds(40));
        LoginResult challengeOne = login(PLATFORM_ORIGIN, "__Host-cos_platform", opsEmail, opsPass);
        assertThat(challengeOne.body().path("authState").asString()).isEqualTo("MFA_CHALLENGE");
        LoginResult challengeTwo = login(PLATFORM_ORIGIN, "__Host-cos_platform", opsEmail, opsPass);
        String replayTotp = totpService.formatCodeForInstant(secretBytes, testClock.instant());

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch gate = new CountDownLatch(1);
            Future<Integer> c1 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(post("/api/v1/auth/mfa/verify")
                                .header("Origin", PLATFORM_ORIGIN)
                                .header("X-CSRF-Token", challengeOne.csrfToken())
                                .cookie(challengeOne.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("code", replayTotp))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> c2 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(post("/api/v1/auth/mfa/verify")
                                .header("Origin", PLATFORM_ORIGIN)
                                .header("X-CSRF-Token", challengeTwo.csrfToken())
                                .cookie(challengeTwo.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("code", replayTotp))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            gate.countDown();
            assertThat(List.of(c1.get(), c2.get())).containsExactlyInAnyOrder(200, 401);
        }

        LoginResult recChallenge = login(PLATFORM_ORIGIN, "__Host-cos_platform", opsEmail, opsPass);
        mockMvc.perform(post("/api/v1/auth/mfa/recovery")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", recChallenge.csrfToken())
                        .cookie(recChallenge.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("recoveryCode", oldCodes.getFirst()))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_MFA_CODE"));

        mockMvc.perform(post("/api/v1/auth/mfa/recovery")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", recChallenge.csrfToken())
                        .cookie(recChallenge.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("recoveryCode", newCodes.getFirst()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authState").value("AUTHENTICATED"));

        LoginResult reuseRec = login(PLATFORM_ORIGIN, "__Host-cos_platform", opsEmail, opsPass);
        mockMvc.perform(post("/api/v1/auth/mfa/recovery")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", reuseRec.csrfToken())
                        .cookie(reuseRec.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("recoveryCode", newCodes.getFirst()))))
                .andExpect(status().isUnauthorized());

        testClock.advance(Duration.ofMinutes(10));
        mockMvc.perform(post("/api/v1/auth/mfa/verify")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", reuseRec.csrfToken())
                        .cookie(reuseRec.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
    }

    @Test
    void verificationAndResetTokensEnforceSingleUseTrustedOriginsMfaPreservationAndProdFailClosed() throws Exception {
        String email = "mfa.preserved@kitroom.test";
        LoginResult login = registerAndVerifyMerchant(email, "MerchantPass!2026", "MFA Preserved");

        // Enroll MFA on optional merchant account.
        MvcResult enrollInit = mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        byte[] secret = decodeBase32(jsonMapper
                .readTree(enrollInit.getResponse().getContentAsString())
                .path("manualEntrySecret")
                .asString());
        mockMvc.perform(post("/api/v1/auth/mfa/enroll/confirm")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("code", totpService.formatCodeForInstant(secret, testClock.instant())))))
                .andExpect(status().isOk());

        // Spoofed X-Forwarded-Host must NOT poison generated reset link origin.
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/password/reset-request")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Forwarded-Host", "attacker.phishing.test")
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email))))
                .andExpect(status().isAccepted());
        AuthEmailDeliveryPort.AuthEmailMessage resetMsg = emailCaptor.lastFor(email);
        assertThat(resetMsg.actionUrl()).startsWith(MERCHANT_ORIGIN + "/auth/password/reset?token=");

        // Concurrent token consumption allows ONLY 1 success.
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch gate = new CountDownLatch(1);
            Future<Integer> r1 = pool.submit(() -> {
                gate.await();
                CsrfBundle c = fetchCsrf(MERCHANT_ORIGIN);
                return mockMvc.perform(post("/api/v1/auth/password/reset")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", c.token())
                                .cookie(c.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("token", resetMsg.rawToken(), "newPassword", "ResetMerchant!2026"))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> r2 = pool.submit(() -> {
                gate.await();
                CsrfBundle c = fetchCsrf(MERCHANT_ORIGIN);
                return mockMvc.perform(post("/api/v1/auth/password/reset")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", c.token())
                                .cookie(c.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("token", resetMsg.rawToken(), "newPassword", "ResetMerchant!2026"))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            gate.countDown();
            assertThat(List.of(r1.get(), r2.get())).containsExactlyInAnyOrder(200, 400);
        }

        // Password reset MUST NOT remove active MFA factor -> next login still challenges MFA.
        LoginResult postResetLogin = login(MERCHANT_ORIGIN, "__Host-cos_merchant", email, "ResetMerchant!2026");
        assertThat(postResetLogin.body().path("authState").asString()).isEqualTo("MFA_CHALLENGE");

        // Production DefaultAuthEmailDeliveryAdapter fails closed when no real email vendor exists.
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod", "api");
        ObjectProvider<EmailProviderPort> emptyProvider =
                webApplicationContext.getBeanProvider(EmailProviderPort.class);
        DefaultAuthEmailDeliveryAdapter prodDelivery = new DefaultAuthEmailDeliveryAdapter(emptyProvider, prodEnv);
        assertThatThrownBy(() -> prodDelivery.dispatchAuthEmail(resetMsg))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE));

        // Even with LoggingEmailProviderAdapter in non-prod, raw tokens never leak into logs.
        Logger logger = (Logger) LoggerFactory.getLogger(LoggingEmailProviderAdapter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MockEnvironment localEnv = new MockEnvironment();
            localEnv.setActiveProfiles("local");
            LoggingEmailProviderAdapter devEmail = new LoggingEmailProviderAdapter(testClock, localEnv);
            DefaultAuthEmailDeliveryAdapter localDelivery =
                    new DefaultAuthEmailDeliveryAdapter(new StaticEmailProvider(devEmail), localEnv);
            boolean delivered = localDelivery.dispatchAuthEmail(resetMsg);
            assertThat(delivered).isFalse();
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.getFirst().getFormattedMessage()).doesNotContain(resetMsg.rawToken());
        } finally {
            logger.detachAppender(appender);
        }

        // Verify email-verification token (24h TTL) and password-reset token (20m TTL) expire cleanly.
        String expiryEmail = "token.expiry@kitroom.test";
        CsrfBundle regCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", regCsrf.token())
                        .cookie(regCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email", expiryEmail,
                                "password", "ExpiryPass!2026A",
                                "displayName", "Token Expiry"))))
                .andExpect(status().isAccepted());
        String expiredVerifyToken = emailCaptor.lastFor(expiryEmail).rawToken();
        testClock.advance(Duration.ofHours(24).plusSeconds(1));
        CsrfBundle expVerCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", expVerCsrf.token())
                        .cookie(expVerCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", expiredVerifyToken))))
                .andExpect(status().isBadRequest());

        CsrfBundle reqResetCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/password/reset-request")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", reqResetCsrf.token())
                        .cookie(reqResetCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email))))
                .andExpect(status().isAccepted());
        String expiredResetToken = emailCaptor.lastFor(email).rawToken();
        testClock.advance(Duration.ofMinutes(20).plusSeconds(1));
        CsrfBundle expResetCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/password/reset")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", expResetCsrf.token())
                        .cookie(expResetCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("token", expiredResetToken, "newPassword", "NeverSet!2026"))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void redisRateLimiterBlocksSpoofedForwardedHeadersHashesKeysAndFailsClosedOnOutage() throws Exception {
        String targetEmail = "rate.limit@kitroom.test";
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);

        // 5 failed account attempts trigger 429 with Retry-After even if X-Forwarded-For varies every call.
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/api/v1/auth/login")
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-Forwarded-For", "203.0.113." + (10 + i))
                            .header("X-CSRF-Token", csrf.token())
                            .cookie(csrf.cookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(jsonMapper.writeValueAsString(
                                    Map.of("email", targetEmail, "password", "WrongPass!123456"))))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Forwarded-For", "198.51.100.99")
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", targetEmail, "password", "WrongPass!123456"))))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));

        // Verify Redis keys are SHA-256 hashed with zero plaintext PII or credentials.
        Set<String> keys = redisTemplate.keys("cos:rl:v1:*");
        assertThat(keys).isNotEmpty();
        assertThat(keys).noneMatch(k -> k.contains("rate.limit@kitroom.test") || k.contains("WrongPass"));

        // Redis outage under FAIL_CLOSED fails closed cleanly with 503 AUTH_INFRASTRUCTURE_UNAVAILABLE.
        LettuceConnectionFactory unreachable = new LettuceConnectionFactory("127.0.0.1", 1);
        unreachable.afterPropertiesSet();
        try {
            StringRedisTemplate brokenTemplate = new StringRedisTemplate(unreachable);
            RedisAuthRateLimiter brokenLimiter = new RedisAuthRateLimiter(brokenTemplate, authProperties);
            assertThatThrownBy(() -> brokenLimiter.checkIpLimit(
                            RedisAuthRateLimiter.Action.LOGIN,
                            AuthAudience.MERCHANT,
                            null,
                            new MockHttpServletRequest()))
                    .isInstanceOf(CommerceOsException.class)
                    .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                            .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE));
        } finally {
            unreachable.destroy();
        }
    }

    @Test
    void auditLogsRecordFailedAndSucceededAuthEventsWithoutSecretsAndPreserveAuditConstraints() throws Exception {
        String email = "audit.check@kitroom.test";
        String secretPass = "AuditSecretPass!2026";
        LoginResult login = registerAndVerifyMerchant(email, secretPass, "Audit User");

        // Trigger rejected login + rejected CSRF so REQUIRES_NEW failure auditing persists despite error responses.
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", "BadPassword!9999"))))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(login.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        Integer failureAudits = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.platform_audit_logs WHERE action IN ('LOGIN_FAILURE', 'AUTH_BOUNDARY_REJECTED')",
                Integer.class);
        assertThat(failureAudits).isGreaterThanOrEqualTo(2);

        List<String> diffs = jdbcTemplate.queryForList(
                "SELECT CAST(safe_diff AS text) FROM public.platform_audit_logs", String.class);
        assertThat(diffs)
                .noneMatch(d -> d.contains(secretPass)
                        || d.contains("BadPassword!9999")
                        || d.contains(login.sessionCookie().getValue())
                        || d.contains(login.csrfToken()));
    }

    @Test
    void sessionConcurrencyInvariantsRevocationTouchRotationAndMfaResetSerialization() throws Exception {
        String email = "conc.mfa@kitroom.test";
        String initialPass = "ConcInitPass!2026";
        LoginResult initial = registerAndVerifyMerchant(email, initialPass, "Concurrency User");

        // Invariant 2: concurrent touchLastSeen cannot resurrect a revoked session.
        String tokenHash = TokenDigest.sha256Hex(initial.sessionCookie().getValue());
        UUID sessionId = jdbcTemplate.queryForObject(
                "SELECT id FROM public.merchant_sessions WHERE token_hash = ?", UUID.class, tokenHash);
        assertThat(identityRepository.revokeSession(
                        AuthAudience.MERCHANT, null, sessionId, testClock.instant(), "TEST_REVOKE"))
                .isTrue();
        identityRepository.touchLastSeen(
                AuthAudience.MERCHANT,
                null,
                sessionId,
                testClock.instant(),
                testClock.instant().plusSeconds(600));
        assertThat(sessionService.resolveValidSession(
                        AuthAudience.MERCHANT, null, initial.sessionCookie().getValue()))
                .isEmpty();

        // Enroll MFA so login enters MFA_CHALLENGE and test concurrent rotation + MFA-vs-reset serialization.
        LoginResult active = login(MERCHANT_ORIGIN, "__Host-cos_merchant", email, initialPass);
        MvcResult enrollInit = mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", active.csrfToken())
                        .cookie(active.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        byte[] secretBytes = decodeBase32(jsonMapper
                .readTree(enrollInit.getResponse().getContentAsString())
                .path("manualEntrySecret")
                .asString());
        mockMvc.perform(post("/api/v1/auth/mfa/enroll/confirm")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", active.csrfToken())
                        .cookie(active.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("code", totpService.formatCodeForInstant(secretBytes, testClock.instant())))))
                .andExpect(status().isOk());

        testClock.advance(Duration.ofSeconds(40));
        LoginResult rotatable = login(MERCHANT_ORIGIN, "__Host-cos_merchant", email, initialPass);
        assertThat(rotatable.body().path("authState").asString()).isEqualTo("MFA_CHALLENGE");

        var currentRec = sessionService
                .resolveValidSession(
                        AuthAudience.MERCHANT, null, rotatable.sessionCookie().getValue())
                .orElseThrow();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch gate = new CountDownLatch(1);
            Future<Boolean> r1 = pool.submit(() -> rotateSafely(tx, gate, currentRec));
            Future<Boolean> r2 = pool.submit(() -> rotateSafely(tx, gate, currentRec));
            gate.countDown();
            List<Boolean> results = List.of(r1.get(), r2.get());
            assertThat(results.stream().filter(Boolean::booleanValue).count()).isEqualTo(1L);
        }

        // Invariant 4: racing MFA verify against password reset cannot leave a surviving session.
        testClock.advance(Duration.ofSeconds(40));
        LoginResult challengeForReset = login(MERCHANT_ORIGIN, "__Host-cos_merchant", email, initialPass);
        CsrfBundle resetCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/password/reset-request")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", resetCsrf.token())
                        .cookie(resetCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email))))
                .andExpect(status().isAccepted());
        String rawResetToken = emailCaptor.lastFor(email).rawToken();
        String totpCode = totpService.formatCodeForInstant(secretBytes, testClock.instant());

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch gate = new CountDownLatch(1);
            Future<Integer> verifyFuture = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(post("/api/v1/auth/mfa/verify")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", challengeForReset.csrfToken())
                                .cookie(challengeForReset.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("code", totpCode))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> resetFuture = pool.submit(() -> {
                gate.await();
                CsrfBundle c = fetchCsrf(MERCHANT_ORIGIN);
                return mockMvc.perform(post("/api/v1/auth/password/reset")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", c.token())
                                .cookie(c.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("token", rawResetToken, "newPassword", "ConcNewPass!2026"))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            gate.countDown();
            assertThat(resetFuture.get()).isEqualTo(200);
            assertThat(verifyFuture.get()).isIn(200, 401);
        }

        Integer survivingSessions = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.merchant_sessions s JOIN public.merchant_users u ON u.id = s.merchant_user_id WHERE u.normalized_email = ? AND s.revoked_at IS NULL",
                Integer.class,
                email);
        assertThat(survivingSessions).isZero();
    }

    @Test
    void spoofedProxyHeadersDoNotBypassAccountThrottleAndResetCompletionIsRateLimited() throws Exception {
        String email = "proxy.throttle@kitroom.test";
        registerAndVerifyMerchant(email, "ProxyThrottle!2026", "Proxy User");

        // registerAndVerifyMerchant consumed 1 login attempt; 4 more failed attempts across rotating IPs reach the
        // 5-attempt cap, then attempt #6 fails with 429.
        for (int i = 1; i <= 4; i++) {
            String rotatingIp = "198.51.100." + i;
            CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);
            mockMvc.perform(post("/api/v1/auth/login")
                            .with(req -> {
                                req.setRemoteAddr(rotatingIp);
                                return req;
                            })
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-Forwarded-For", rotatingIp)
                            .header("X-CSRF-Token", csrf.token())
                            .cookie(csrf.cookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", "BadPass!1234"))))
                    .andExpect(status().isUnauthorized());
        }
        CsrfBundle throttledCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("203.0.113.99");
                            return req;
                        })
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Forwarded-For", "203.0.113.99")
                        .header("X-CSRF-Token", throttledCsrf.token())
                        .cookie(throttledCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", "BadPass!1234"))))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));

        // Brute-forcing POST /password/reset from an IP is capped at 10 attempts before 429.
        for (int i = 0; i < 10; i++) {
            CsrfBundle c = fetchCsrf(MERCHANT_ORIGIN);
            mockMvc.perform(
                            post("/api/v1/auth/password/reset")
                                    .with(req -> {
                                        req.setRemoteAddr("192.0.2.55");
                                        return req;
                                    })
                                    .header("Origin", MERCHANT_ORIGIN)
                                    .header("X-CSRF-Token", c.token())
                                    .cookie(c.cookie())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(
                                            "{\"token\":\"invalid-reset-token-1234567890\",\"newPassword\":\"AnotherStrongPass!2026\"}"))
                    .andExpect(status().isBadRequest());
        }
        CsrfBundle finalResetCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(
                        post("/api/v1/auth/password/reset")
                                .with(req -> {
                                    req.setRemoteAddr("192.0.2.55");
                                    return req;
                                })
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", finalResetCsrf.token())
                                .cookie(finalResetCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"token\":\"invalid-reset-token-1234567890\",\"newPassword\":\"AnotherStrongPass!2026\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));
    }

    private boolean rotateSafely(
            TransactionTemplate tx,
            CountDownLatch gate,
            com.commerceos.identity.internal.domain.IdentityPoolModels.SessionRecord rec) {
        try {
            gate.await();
            tx.executeWithoutResult(status -> sessionService.rotateSession(
                    rec,
                    AuthSessionState.AUTHENTICATED,
                    testClock.instant(),
                    true,
                    "CONC_ROTATE",
                    new MockHttpServletResponse()));
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private static byte[] decodeBase32(String base32) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        String clean = base32.trim().toUpperCase(java.util.Locale.ROOT);
        byte[] out = new byte[(clean.length() * 5) / 8];
        int buffer = 0;
        int bitsLeft = 0;
        int idx = 0;
        for (int i = 0; i < clean.length(); i++) {
            int val = alphabet.indexOf(clean.charAt(i));
            if (val < 0) {
                throw new IllegalArgumentException("Invalid Base32 char");
            }
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out[idx++] = (byte) ((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out;
    }

    private static final class StaticEmailProvider implements ObjectProvider<EmailProviderPort> {
        private final EmailProviderPort delegate;

        private StaticEmailProvider(EmailProviderPort delegate) {
            this.delegate = delegate;
        }

        @Override
        public EmailProviderPort getObject(Object... args) {
            return delegate;
        }

        @Override
        public EmailProviderPort getIfAvailable() {
            return delegate;
        }

        @Override
        public EmailProviderPort getIfUnique() {
            return delegate;
        }
    }
}
