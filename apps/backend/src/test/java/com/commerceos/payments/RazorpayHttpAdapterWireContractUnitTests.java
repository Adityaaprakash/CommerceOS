package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.payments.application.PaymentProviderPort;
import com.commerceos.payments.application.PaymentProviderPort.CreateOrderOutcome;
import com.commerceos.payments.application.PaymentProviderPort.CreateProviderOrderCommand;
import com.commerceos.payments.application.PaymentProviderPort.CreateProviderRefundCommand;
import com.commerceos.payments.application.PaymentProviderPort.CreateRefundOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FetchPaymentOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FetchPaymentRefundsOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FetchRefundOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FindOrdersOutcome;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.gateway.RazorpayPaymentProviderAdapter;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class RazorpayHttpAdapterWireContractUnitTests {

    private HttpServer server;
    private RazorpayPaymentProviderAdapter adapter;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicReference<String> responseBody = new AtomicReference<>("{}");
    private final AtomicReference<Integer> responseStatus = new AtomicReference<>(200);
    private final AtomicReference<Long> artificialDelayMs = new AtomicReference<>(0L);
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
        server.createContext("/", this::handle);
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        PaymentProperties props = new PaymentProperties(
                "kek-v1",
                "",
                Map.of(),
                false,
                Duration.ofSeconds(60),
                Duration.ofMinutes(15),
                Duration.ofSeconds(60),
                5,
                new PaymentProperties.RateLimitConfig(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED),
                new PaymentProperties.RazorpayConfig(baseUrl, true, Duration.ofSeconds(2), Duration.ofMillis(350)),
                null,
                null);
        adapter = new RazorpayPaymentProviderAdapter(props, objectMapper);
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void adapterSerializesOrdersVerifiesAmountCurrencyDetectsTimeoutsAndValidatesSignature() throws Exception {
        PaymentCredentialsPayload creds =
                new PaymentCredentialsPayload("rzp_test_Wire1234", "wire_secret_00112233", "whsec_wire_99");
        String expectedAuth =
                "Basic " + Base64.getEncoder().encodeToString("rzp_test_Wire1234:wire_secret_00112233".getBytes());

        // 1. Validate credentials read-only (GET /v1/orders?count=1)
        responseStatus.set(200);
        responseBody.set("{\"entity\":\"collection\",\"count\":0,\"items\":[]}");
        var valOk = adapter.validate(PaymentProvider.RAZORPAY, PaymentMode.TEST, creds);
        assertThat(valOk.valid()).isTrue();
        assertThat(lastPath.get()).isEqualTo("/v1/orders?count=1");
        assertThat(lastAuth.get()).isEqualTo(expectedAuth);

        // 2. Successful POST /v1/orders
        String receipt = "rcp_" + "a".repeat(36);
        responseStatus.set(200);
        responseBody.set("""
                {"id":"order_RzpWire01","entity":"order","amount":129900,"currency":"INR","receipt":"%s","status":"created"}
                """.formatted(receipt));
        var created = adapter.createOrder(new CreateProviderOrderCommand(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentMode.TEST,
                creds,
                129_900L,
                "INR",
                receipt));
        assertThat(created).isInstanceOf(CreateOrderOutcome.Created.class);
        assertThat(((CreateOrderOutcome.Created) created).providerOrderId()).isEqualTo("order_RzpWire01");

        // 3. Mismatched response amount/currency rejected definitively
        responseBody.set("""
                {"id":"order_RzpWire02","entity":"order","amount":99900,"currency":"INR","receipt":"%s","status":"created"}
                """.formatted(receipt));
        var badAmt = adapter.createOrder(new CreateProviderOrderCommand(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentMode.TEST,
                creds,
                129_900L,
                "INR",
                receipt));
        assertThat(badAmt).isInstanceOf(CreateOrderOutcome.DefinitiveRejection.class);
        assertThat(((CreateOrderOutcome.DefinitiveRejection) badAmt).safeCode())
                .isEqualTo("PROVIDER_RESPONSE_MISMATCH");

        // 4. HTTP 400 vs 502/read-timeout ambiguity classification
        responseStatus.set(400);
        responseBody.set("{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"Invalid receipt\"}}");
        var rej = adapter.createOrder(new CreateProviderOrderCommand(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentMode.TEST,
                creds,
                129_900L,
                "INR",
                receipt));
        assertThat(rej).isInstanceOf(CreateOrderOutcome.DefinitiveRejection.class);

        responseStatus.set(200);
        artificialDelayMs.set(700L);
        var timedOut = adapter.createOrder(new CreateProviderOrderCommand(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentMode.TEST,
                creds,
                129_900L,
                "INR",
                receipt));
        artificialDelayMs.set(0L);
        assertThat(timedOut).isInstanceOf(CreateOrderOutcome.AmbiguousFailure.class);
        assertThat(((CreateOrderOutcome.AmbiguousFailure) timedOut).uncertainty())
                .isEqualTo(PaymentOutcomeUncertainty.TIMEOUT_AMBIGUOUS);

        // 5. Receipt lookup and payment fetch distinguishing authorized vs captured
        responseStatus.set(200);
        responseBody.set("""
                {"entity":"collection","count":1,"items":[
                  {"id":"order_RzpRec01","amount":129900,"currency":"INR","receipt":"%s","status":"created"}
                ]}
                """.formatted(receipt));
        var found = adapter.findOrdersByReceipt(PaymentMode.TEST, creds, receipt);
        assertThat(found).isInstanceOf(FindOrdersOutcome.Found.class);
        assertThat(((FindOrdersOutcome.Found) found).items()).hasSize(1);

        responseBody.set("""
                {"id":"pay_Auth01","order_id":"order_RzpRec01","amount":129900,"currency":"INR","status":"authorized","captured":false}
                """);
        var payment = adapter.fetchPayment(PaymentMode.TEST, creds, "pay_Auth01");
        assertThat(payment).isInstanceOf(FetchPaymentOutcome.Found.class);
        var pSummary = ((FetchPaymentOutcome.Found) payment).payment();
        assertThat(pSummary.status()).isEqualTo("authorized");
        assertThat(pSummary.captured()).isFalse();

        // 6. Signature verification constant-time contract
        String validSig = hmacHex(creds.keySecret(), "order_RzpRec01|pay_Auth01");
        assertThat(PaymentProviderPort.verifyRazorpayPaymentSignature(
                        creds.keySecret(), "order_RzpRec01", "pay_Auth01", validSig))
                .isTrue();
        assertThat(PaymentProviderPort.verifyRazorpayPaymentSignature(
                        creds.keySecret(), "order_OTHER", "pay_Auth01", validSig))
                .isFalse();
        assertThat(PaymentProviderPort.verifyRazorpayPaymentSignature(
                        "wrong_secret_1234", "order_RzpRec01", "pay_Auth01", validSig))
                .isFalse();
        assertThat(PaymentProviderPort.verifyRazorpayPaymentSignature(
                        creds.keySecret(), "order_RzpRec01", "pay_Auth01", "not-hex"))
                .isFalse();
    }

    @Test
    void adapterExecutesRefundCreateFetchAndPaymentRefundsListWithoutBlindPostRetries() {
        PaymentCredentialsPayload creds =
                new PaymentCredentialsPayload("rzp_test_Wire1234", "wire_secret_00112233", "whsec_wire_99");
        String expectedAuth =
                "Basic " + Base64.getEncoder().encodeToString("rzp_test_Wire1234:wire_secret_00112233".getBytes());
        String refundReceipt = "rf_0123456789abcdef0123456789abcdef";

        // 1. Successful POST /v1/payments/{id}/refund
        responseStatus.set(200);
        responseBody.set("""
                {"id":"rfnd_Wire01","entity":"refund","amount":129900,"currency":"INR","payment_id":"pay_Cap01","receipt":"%s","status":"pending","speed_requested":"normal","speed_processed":"normal","created_at":1733600000}
                """.formatted(refundReceipt));
        var created = adapter.createRefund(new CreateProviderRefundCommand(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentMode.TEST,
                creds,
                "pay_Cap01",
                129_900L,
                "INR",
                refundReceipt,
                "LATE_CAPTURE_INSUFFICIENT_STOCK"));
        assertThat(lastPath.get()).isEqualTo("/v1/payments/pay_Cap01/refund");
        assertThat(lastAuth.get()).isEqualTo(expectedAuth);
        assertThat(created).isInstanceOf(CreateRefundOutcome.Created.class);
        var summary = ((CreateRefundOutcome.Created) created).refund();
        assertThat(summary.providerRefundId()).isEqualTo("rfnd_Wire01");
        assertThat(summary.status()).isEqualTo("pending");
        assertThat(summary.amountPaise()).isEqualTo(129_900L);

        // 2. HTTP 200 mismatched payment/amount is classified conservatively as AmbiguousFailure (no blind second POST)
        responseBody.set("""
                {"id":"rfnd_Wire02","entity":"refund","amount":100,"currency":"INR","payment_id":"pay_OTHER","receipt":"%s","status":"processed"}
                """.formatted(refundReceipt));
        var mismatched = adapter.createRefund(new CreateProviderRefundCommand(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentMode.TEST,
                creds,
                "pay_Cap01",
                129_900L,
                "INR",
                refundReceipt,
                "EXCESS_DUPLICATE_CAPTURE"));
        assertThat(mismatched).isInstanceOf(CreateRefundOutcome.AmbiguousFailure.class);
        assertThat(((CreateRefundOutcome.AmbiguousFailure) mismatched).safeCode())
                .isEqualTo("PROVIDER_RESPONSE_MISMATCH");

        // 3. HTTP 400 -> DefinitiveRejection vs read timeout -> AmbiguousFailure(TIMEOUT_AMBIGUOUS)
        responseStatus.set(400);
        responseBody.set("{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"Duplicate receipt\"}}");
        var rejected = adapter.createRefund(new CreateProviderRefundCommand(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentMode.TEST,
                creds,
                "pay_Cap01",
                129_900L,
                "INR",
                refundReceipt,
                "EXCESS_DUPLICATE_CAPTURE"));
        assertThat(rejected).isInstanceOf(CreateRefundOutcome.DefinitiveRejection.class);
        assertThat(((CreateRefundOutcome.DefinitiveRejection) rejected).safeCode())
                .isEqualTo("BAD_REQUEST_ERROR");

        responseStatus.set(200);
        artificialDelayMs.set(700L);
        var timedOut = adapter.createRefund(new CreateProviderRefundCommand(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentMode.TEST,
                creds,
                "pay_Cap01",
                129_900L,
                "INR",
                refundReceipt,
                "EXCESS_DUPLICATE_CAPTURE"));
        artificialDelayMs.set(0L);
        assertThat(timedOut).isInstanceOf(CreateRefundOutcome.AmbiguousFailure.class);
        assertThat(((CreateRefundOutcome.AmbiguousFailure) timedOut).uncertainty())
                .isEqualTo(RefundOutcomeUncertainty.TIMEOUT_AMBIGUOUS);

        // 4. GET /v1/refunds/{id} and GET /v1/payments/{id}/refunds
        responseStatus.set(200);
        responseBody.set("""
                {"id":"rfnd_Wire01","entity":"refund","amount":129900,"currency":"INR","payment_id":"pay_Cap01","receipt":"%s","status":"processed","speed_processed":"normal","created_at":1733600001}
                """.formatted(refundReceipt));
        var fetched = adapter.fetchRefund(PaymentMode.TEST, creds, "rfnd_Wire01");
        assertThat(lastPath.get()).isEqualTo("/v1/refunds/rfnd_Wire01");
        assertThat(fetched).isInstanceOf(FetchRefundOutcome.Found.class);
        assertThat(((FetchRefundOutcome.Found) fetched).refund().status()).isEqualTo("processed");

        responseBody.set("""
                {"entity":"collection","count":1,"items":[
                  {"id":"rfnd_Wire01","entity":"refund","amount":129900,"currency":"INR","payment_id":"pay_Cap01","receipt":"%s","status":"processed"}
                ]}
                """.formatted(refundReceipt));
        var list = adapter.fetchRefundsForPayment(PaymentMode.TEST, creds, "pay_Cap01");
        assertThat(lastPath.get()).isEqualTo("/v1/payments/pay_Cap01/refunds");
        assertThat(list).isInstanceOf(FetchPaymentRefundsOutcome.Found.class);
        assertThat(((FetchPaymentRefundsOutcome.Found) list).refunds()).hasSize(1);
    }

    private void handle(HttpExchange exchange) throws IOException {
        lastPath.set(exchange.getRequestURI().toString());
        lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
        long delay = artificialDelayMs.get();
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(responseStatus.get(), bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String hmacHex(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
