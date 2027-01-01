package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
import com.commerceos.platformops.internal.billing.PlatformBillingProperties.RazorpayPlatformConfig;
import com.commerceos.platformops.internal.billing.PlatformBillingStartupValidator;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateProviderSubscriptionCommand;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.FetchSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.RazorpayPlatformBillingAdapter;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class PlatformBillingAdapterUnitTests {

    private static final SecureRandom RNG = new SecureRandom();

    @Test
    void validatesProdConfigurationAndKeyPrefixFailClosed() {
        String keyIdLive = "rzp_live_" + randomToken(10);
        String keyIdTest = "rzp_test_" + randomToken(10);
        String secret = randomToken(24);
        String whSecret = randomToken(32);
        String kek = randomBase64Key();

        PlatformBillingProperties validProd = new PlatformBillingProperties(
                true,
                "RAZORPAY",
                "LIVE",
                "billing-kek-v1",
                kek,
                Map.of(),
                Duration.ofSeconds(60),
                Duration.ofHours(24),
                120,
                10,
                new RazorpayPlatformConfig(
                        "https://api.razorpay.com", false, keyIdLive, secret, whSecret, "", null, null),
                null,
                null,
                Map.of("GROWTH:1:MONTHLY", "plan_LiveGrowth01"));
        PlatformBillingStartupValidator.validateConfiguration(validProd, true);

        PlatformBillingProperties wrongPrefix = new PlatformBillingProperties(
                true,
                "RAZORPAY",
                "LIVE",
                "billing-kek-v1",
                kek,
                Map.of(),
                Duration.ofSeconds(60),
                Duration.ofHours(24),
                120,
                10,
                new RazorpayPlatformConfig(
                        "https://api.razorpay.com", false, keyIdTest, secret, whSecret, "", null, null),
                null,
                null,
                Map.of());
        assertThatThrownBy(() -> PlatformBillingStartupValidator.validateConfiguration(wrongPrefix, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rzp_live_");

        PlatformBillingProperties customUrlProd = new PlatformBillingProperties(
                true,
                "RAZORPAY",
                "LIVE",
                "billing-kek-v1",
                kek,
                Map.of(),
                Duration.ofSeconds(60),
                Duration.ofHours(24),
                120,
                10,
                new RazorpayPlatformConfig("http://localhost:9999", true, keyIdLive, secret, whSecret, "", null, null),
                null,
                null,
                Map.of());
        assertThatThrownBy(() -> PlatformBillingStartupValidator.validateConfiguration(customUrlProd, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("allow-custom-base-url");
    }

    @Test
    void handlesCreatedRejectionPlanMismatchTimeoutAndZeroBlindRetry() throws Exception {
        AtomicInteger postCount = new AtomicInteger();
        AtomicInteger mode = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/subscriptions", ex -> {
            if ("POST".equals(ex.getRequestMethod())) {
                postCount.incrementAndGet();
                int m = mode.get();
                if (m == 0) {
                    writeJson(
                            ex,
                            200,
                            "{\"id\":\"sub_TestSub12345\",\"plan_id\":\"plan_Growth001\",\"status\":\"created\",\"short_url\":\"https://rzp.io/i/test123\"}");
                } else if (m == 1) {
                    writeJson(ex, 400, "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\"}}");
                } else if (m == 2) {
                    writeJson(
                            ex,
                            200,
                            "{\"id\":\"sub_BadPlan12345\",\"plan_id\":\"plan_Tampered99\",\"status\":\"created\"}");
                } else {
                    writeJson(ex, 503, "{\"error\":{\"code\":\"SERVER_ERROR\"}}");
                }
            } else {
                writeJson(
                        ex,
                        200,
                        "{\"id\":\"sub_TestSub12345\",\"plan_id\":\"plan_Growth001\",\"status\":\"active\",\"paid_count\":1,\"total_count\":120,\"remaining_count\":119}");
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            PlatformBillingProperties props = new PlatformBillingProperties(
                    true,
                    "RAZORPAY",
                    "TEST",
                    "billing-kek-v1",
                    randomBase64Key(),
                    Map.of(),
                    Duration.ofSeconds(60),
                    Duration.ofHours(24),
                    120,
                    10,
                    new RazorpayPlatformConfig(
                            "http://127.0.0.1:" + port,
                            true,
                            "rzp_test_" + randomToken(10),
                            randomToken(20),
                            randomToken(28),
                            "",
                            Duration.ofSeconds(2),
                            Duration.ofSeconds(2)),
                    null,
                    null,
                    Map.of("GROWTH:1:MONTHLY", "plan_Growth001"));
            RazorpayPlatformBillingAdapter adapter = new RazorpayPlatformBillingAdapter(props, new ObjectMapper());
            CreateProviderSubscriptionCommand cmd = new CreateProviderSubscriptionCommand(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "plan_Growth001",
                    120,
                    Instant.now().plusSeconds(3600),
                    Map.of("op", "test"));

            CreateSubscriptionOutcome ok = adapter.createSubscription(cmd);
            assertThat(ok).isInstanceOf(CreateSubscriptionOutcome.Created.class);

            mode.set(1);
            assertThat(adapter.createSubscription(cmd))
                    .isInstanceOf(CreateSubscriptionOutcome.DefinitiveRejection.class);

            mode.set(2);
            assertThat(adapter.createSubscription(cmd)).isInstanceOf(CreateSubscriptionOutcome.AmbiguousFailure.class);

            mode.set(3);
            int before = postCount.get();
            assertThat(adapter.createSubscription(cmd)).isInstanceOf(CreateSubscriptionOutcome.AmbiguousFailure.class);
            assertThat(postCount.get()).isEqualTo(before + 1);

            FetchSubscriptionOutcome fetched = adapter.fetchSubscription("sub_TestSub12345");
            assertThat(fetched).isInstanceOf(FetchSubscriptionOutcome.Found.class);
        } finally {
            server.stop(0);
        }
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange ex, int status, String json)
            throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static String randomToken(int bytes) {
        byte[] b = new byte[bytes];
        RNG.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String randomBase64Key() {
        byte[] b = new byte[32];
        RNG.nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }
}
