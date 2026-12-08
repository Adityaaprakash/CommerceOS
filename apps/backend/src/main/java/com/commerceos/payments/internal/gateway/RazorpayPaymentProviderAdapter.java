package com.commerceos.payments.internal.gateway;

import com.commerceos.payments.application.MerchantPaymentConnectionService.PaymentConnectionHealthValidator;
import com.commerceos.payments.application.PaymentProviderPort;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Production Razorpay REST v1 adapter using JDK {@link HttpClient} with strict connect/read
 * timeouts, {@code Redirect.NEVER}, zero blind retries on money-movement mutations, strict mode-key
 * enforcement, and secret-redacted error reporting.
 */
@Component
public class RazorpayPaymentProviderAdapter implements PaymentProviderPort, PaymentConnectionHealthValidator {

    private static final Logger log = LoggerFactory.getLogger(RazorpayPaymentProviderAdapter.class);
    private static final long MIN_RAZORPAY_PAISE = 100L;

    private final PaymentProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public RazorpayPaymentProviderAdapter(PaymentProperties properties, ObjectMapper objectMapper) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.razorpay().connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public ValidationOutcome validate(
            PaymentProvider provider, PaymentMode mode, PaymentCredentialsPayload credentials) {
        if (provider != PaymentProvider.RAZORPAY) {
            return new ValidationOutcome(false, "UNSUPPORTED_PROVIDER", "Unsupported provider: " + provider);
        }
        if (!isKeyValidForMode(mode, credentials.keyId())) {
            return new ValidationOutcome(false, "MODE_KEY_MISMATCH", "Key prefix does not match mode " + mode);
        }
        try {
            HttpResponse<String> res = sendGet("/v1/orders?count=1", credentials);
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                return new ValidationOutcome(true, null, "Razorpay credentials verified cleanly.");
            }
            if (res.statusCode() == 401 || res.statusCode() == 403) {
                return new ValidationOutcome(
                        false,
                        "PROVIDER_UNAUTHORIZED",
                        "Razorpay rejected credentials (HTTP " + res.statusCode() + ").");
            }
            return new ValidationOutcome(
                    false,
                    "PROVIDER_HTTP_" + res.statusCode(),
                    "Razorpay verification returned HTTP " + res.statusCode() + ".");
        } catch (HttpTimeoutException ex) {
            return new ValidationOutcome(false, "PROVIDER_TIMEOUT", "Razorpay credential verification timed out.");
        } catch (IOException ex) {
            return new ValidationOutcome(false, "PROVIDER_IO_ERROR", "Unable to reach Razorpay API.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new ValidationOutcome(false, "PROVIDER_INTERRUPTED", "Razorpay verification interrupted.");
        }
    }

    @Override
    public CreateOrderOutcome createOrder(CreateProviderOrderCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        CreateOrderOutcome preflightRejection = validateCreateOrderCommand(command);
        if (preflightRejection != null) {
            return preflightRejection;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", command.amountPaise());
        body.put("currency", command.currency());
        body.put("receipt", command.receipt());
        body.put(
                "notes",
                Map.of(
                        "commerceos_order_id", command.orderId().toString(),
                        "commerceos_attempt_id", command.attemptId().toString()));
        try {
            String json = objectMapper.writeValueAsString(body);
            return mapCreateOrderResponse(command, sendPost("/v1/orders", command.credentials(), json));
        } catch (HttpTimeoutException ex) {
            log.warn("Razorpay POST /v1/orders timed out attemptId={}", command.attemptId());
            return new CreateOrderOutcome.AmbiguousFailure(
                    PaymentOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                    "PROVIDER_TIMEOUT",
                    "Gateway order creation timed out; outcome uncertain.");
        } catch (IOException ex) {
            log.warn("Razorpay POST /v1/orders I/O error attemptId={}", command.attemptId());
            return new CreateOrderOutcome.AmbiguousFailure(
                    PaymentOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                    "PROVIDER_IO_ERROR",
                    "Gateway transport error occurred; outcome uncertain.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new CreateOrderOutcome.AmbiguousFailure(
                    PaymentOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                    "PROVIDER_INTERRUPTED",
                    "Gateway request interrupted; outcome uncertain.");
        }
    }

    private static CreateOrderOutcome validateCreateOrderCommand(CreateProviderOrderCommand command) {
        if (!isKeyValidForMode(command.mode(), command.credentials().keyId())) {
            return new CreateOrderOutcome.DefinitiveRejection(
                    "MODE_KEY_MISMATCH", "Gateway credentials do not match expected mode " + command.mode());
        }
        if (command.amountPaise() < MIN_RAZORPAY_PAISE) {
            return new CreateOrderOutcome.DefinitiveRejection(
                    "AMOUNT_BELOW_MINIMUM", "Order amount must be at least 100 paise for Razorpay.");
        }
        if (!"INR".equals(command.currency())) {
            return new CreateOrderOutcome.DefinitiveRejection(
                    "UNSUPPORTED_CURRENCY", "Unsupported currency: " + command.currency());
        }
        if (command.receipt().length() > 40) {
            return new CreateOrderOutcome.DefinitiveRejection(
                    "RECEIPT_TOO_LONG", "Receipt exceeds 40-character Razorpay maximum.");
        }
        return null;
    }

    private CreateOrderOutcome mapCreateOrderResponse(CreateProviderOrderCommand command, HttpResponse<String> res) {
        int status = res.statusCode();
        if (status >= 200 && status < 300) {
            return parseAndValidateCreatedOrder(command, res.body());
        }
        if (status >= 400 && status < 500 && status != 408 && status != 429) {
            String providerCode = extractSafeRazorpayErrorCode(res.body());
            return new CreateOrderOutcome.DefinitiveRejection(
                    providerCode != null ? providerCode : "RAZORPAY_4XX_" + status,
                    "Gateway rejected order creation (HTTP " + status + ").");
        }
        log.warn("Razorpay POST /v1/orders returned ambiguous status={} attemptId={}", status, command.attemptId());
        return new CreateOrderOutcome.AmbiguousFailure(
                PaymentOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                "PROVIDER_HTTP_" + status,
                "Gateway returned transient HTTP " + status + "; initiation outcome uncertain.");
    }

    @Override
    public FindOrdersOutcome findOrdersByReceipt(
            PaymentMode mode, PaymentCredentialsPayload credentials, String receipt) {
        Objects.requireNonNull(receipt, "receipt must not be null");
        if (!isKeyValidForMode(mode, credentials.keyId())) {
            return new FindOrdersOutcome.LookupFailed("MODE_KEY_MISMATCH", "Credential key does not match mode.");
        }
        String encodedReceipt = URLEncoder.encode(receipt, StandardCharsets.UTF_8);
        try {
            HttpResponse<String> res = sendGet("/v1/orders?receipt=" + encodedReceipt, credentials);
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                return new FindOrdersOutcome.LookupFailed(
                        "PROVIDER_HTTP_" + res.statusCode(), "Receipt lookup returned HTTP " + res.statusCode() + ".");
            }
            JsonNode root = objectMapper.readTree(res.body());
            JsonNode itemsNode = root.path("items");
            if (!itemsNode.isArray()) {
                return new FindOrdersOutcome.LookupFailed(
                        "PROVIDER_MALFORMED_RESPONSE", "Razorpay orders collection missing items array.");
            }
            List<ProviderOrderSummary> items = new ArrayList<>();
            for (JsonNode item : itemsNode) {
                items.add(new ProviderOrderSummary(
                        textOrNull(item, "id"),
                        item.path("amount").asLong(-1L),
                        textOrNull(item, "currency"),
                        textOrNull(item, "receipt"),
                        textOrNull(item, "status")));
            }
            return new FindOrdersOutcome.Found(List.copyOf(items));
        } catch (HttpTimeoutException ex) {
            return new FindOrdersOutcome.LookupFailed("PROVIDER_TIMEOUT", "Razorpay receipt lookup timed out.");
        } catch (IOException ex) {
            return new FindOrdersOutcome.LookupFailed("PROVIDER_IO_ERROR", "Razorpay receipt lookup I/O failure.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FindOrdersOutcome.LookupFailed("PROVIDER_INTERRUPTED", "Razorpay receipt lookup interrupted.");
        } catch (Exception ex) {
            return new FindOrdersOutcome.LookupFailed(
                    "PROVIDER_PARSE_ERROR", "Razorpay receipt lookup payload unreadable.");
        }
    }

    @Override
    public FetchPaymentOutcome fetchPayment(
            PaymentMode mode, PaymentCredentialsPayload credentials, String providerPaymentId) {
        Objects.requireNonNull(providerPaymentId, "providerPaymentId must not be null");
        if (!isKeyValidForMode(mode, credentials.keyId())) {
            return new FetchPaymentOutcome.LookupFailed("MODE_KEY_MISMATCH", "Credential key does not match mode.");
        }
        String encodedId = URLEncoder.encode(providerPaymentId, StandardCharsets.UTF_8);
        try {
            HttpResponse<String> res = sendGet("/v1/payments/" + encodedId, credentials);
            if (res.statusCode() == 404) {
                return new FetchPaymentOutcome.NotFound();
            }
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                return new FetchPaymentOutcome.LookupFailed(
                        "PROVIDER_HTTP_" + res.statusCode(), "Payment lookup returned HTTP " + res.statusCode() + ".");
            }
            JsonNode root = objectMapper.readTree(res.body());
            return new FetchPaymentOutcome.Found(parsePaymentSummary(root));
        } catch (HttpTimeoutException ex) {
            return new FetchPaymentOutcome.LookupFailed("PROVIDER_TIMEOUT", "Razorpay payment lookup timed out.");
        } catch (IOException ex) {
            return new FetchPaymentOutcome.LookupFailed("PROVIDER_IO_ERROR", "Razorpay payment lookup I/O failure.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FetchPaymentOutcome.LookupFailed("PROVIDER_INTERRUPTED", "Razorpay payment lookup interrupted.");
        } catch (Exception ex) {
            return new FetchPaymentOutcome.LookupFailed("PROVIDER_PARSE_ERROR", "Razorpay payment payload unreadable.");
        }
    }

    @Override
    public FetchOrderPaymentsOutcome fetchPaymentsForOrder(
            PaymentMode mode, PaymentCredentialsPayload credentials, String providerOrderId) {
        Objects.requireNonNull(providerOrderId, "providerOrderId must not be null");
        if (!isKeyValidForMode(mode, credentials.keyId())) {
            return new FetchOrderPaymentsOutcome.LookupFailed(
                    "MODE_KEY_MISMATCH", "Credential key does not match mode.");
        }
        String encodedId = URLEncoder.encode(providerOrderId, StandardCharsets.UTF_8);
        try {
            HttpResponse<String> res = sendGet("/v1/orders/" + encodedId + "/payments", credentials);
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                return new FetchOrderPaymentsOutcome.LookupFailed(
                        "PROVIDER_HTTP_" + res.statusCode(),
                        "Order payments lookup returned HTTP " + res.statusCode() + ".");
            }
            JsonNode root = objectMapper.readTree(res.body());
            JsonNode itemsNode = root.path("items");
            if (!itemsNode.isArray()) {
                return new FetchOrderPaymentsOutcome.LookupFailed(
                        "PROVIDER_MALFORMED_RESPONSE", "Razorpay order payments missing items array.");
            }
            List<ProviderPaymentSummary> payments = new ArrayList<>();
            for (JsonNode item : itemsNode) {
                payments.add(parsePaymentSummary(item));
            }
            return new FetchOrderPaymentsOutcome.Found(List.copyOf(payments));
        } catch (HttpTimeoutException ex) {
            return new FetchOrderPaymentsOutcome.LookupFailed(
                    "PROVIDER_TIMEOUT", "Razorpay order payments lookup timed out.");
        } catch (IOException ex) {
            return new FetchOrderPaymentsOutcome.LookupFailed(
                    "PROVIDER_IO_ERROR", "Razorpay order payments lookup I/O failure.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FetchOrderPaymentsOutcome.LookupFailed(
                    "PROVIDER_INTERRUPTED", "Razorpay order payments lookup interrupted.");
        } catch (Exception ex) {
            return new FetchOrderPaymentsOutcome.LookupFailed(
                    "PROVIDER_PARSE_ERROR", "Razorpay order payments payload unreadable.");
        }
    }

    @Override
    public CreateRefundOutcome createRefund(CreateProviderRefundCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        CreateRefundOutcome preflightRejection = validateCreateRefundCommand(command);
        if (preflightRejection != null) {
            return preflightRejection;
        }
        String encodedPaymentId = URLEncoder.encode(command.providerPaymentId(), StandardCharsets.UTF_8);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", command.amountPaise());
        body.put("speed", "normal");
        body.put("receipt", command.receipt());
        Map<String, String> notes = new LinkedHashMap<>();
        notes.put("commerceos_order_id", command.orderId().toString());
        notes.put("commerceos_refund_id", command.refundId().toString());
        if (command.reasonCode() != null && !command.reasonCode().isBlank()) {
            notes.put("reason_code", SafeMetadataSanitizer.sanitizeSummary(command.reasonCode(), 64));
        }
        body.put("notes", notes);
        try {
            String json = objectMapper.writeValueAsString(body);
            HttpResponse<String> res =
                    sendPost("/v1/payments/" + encodedPaymentId + "/refund", command.credentials(), json);
            return mapCreateRefundResponse(command, res);
        } catch (HttpTimeoutException ex) {
            log.warn("Razorpay POST refund timed out refundId={}", command.refundId());
            return new CreateRefundOutcome.AmbiguousFailure(
                    RefundOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                    "PROVIDER_TIMEOUT",
                    "Gateway refund creation timed out; outcome uncertain.");
        } catch (IOException ex) {
            log.warn("Razorpay POST refund I/O error refundId={}", command.refundId());
            return new CreateRefundOutcome.AmbiguousFailure(
                    RefundOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                    "PROVIDER_IO_ERROR",
                    "Gateway transport error occurred during refund creation; outcome uncertain.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new CreateRefundOutcome.AmbiguousFailure(
                    RefundOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                    "PROVIDER_INTERRUPTED",
                    "Gateway refund request interrupted; outcome uncertain.");
        }
    }

    @Override
    public FetchRefundOutcome fetchRefund(
            PaymentMode mode, PaymentCredentialsPayload credentials, String providerRefundId) {
        Objects.requireNonNull(providerRefundId, "providerRefundId must not be null");
        if (!isKeyValidForMode(mode, credentials.keyId())) {
            return new FetchRefundOutcome.LookupFailed("MODE_KEY_MISMATCH", "Credential key does not match mode.");
        }
        String encodedId = URLEncoder.encode(providerRefundId, StandardCharsets.UTF_8);
        try {
            HttpResponse<String> res = sendGet("/v1/refunds/" + encodedId, credentials);
            if (res.statusCode() == 404) {
                return new FetchRefundOutcome.NotFound();
            }
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                return new FetchRefundOutcome.LookupFailed(
                        "PROVIDER_HTTP_" + res.statusCode(), "Refund lookup returned HTTP " + res.statusCode() + ".");
            }
            JsonNode root = objectMapper.readTree(res.body());
            ProviderRefundSummary summary = parseRefundSummary(root);
            if (summary.providerRefundId() == null || summary.providerPaymentId() == null) {
                return new FetchRefundOutcome.LookupFailed(
                        "PROVIDER_MALFORMED_RESPONSE", "Razorpay refund payload omitted identity fields.");
            }
            return new FetchRefundOutcome.Found(summary);
        } catch (HttpTimeoutException ex) {
            return new FetchRefundOutcome.LookupFailed("PROVIDER_TIMEOUT", "Razorpay refund lookup timed out.");
        } catch (IOException ex) {
            return new FetchRefundOutcome.LookupFailed("PROVIDER_IO_ERROR", "Razorpay refund lookup I/O failure.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FetchRefundOutcome.LookupFailed("PROVIDER_INTERRUPTED", "Razorpay refund lookup interrupted.");
        } catch (Exception ex) {
            return new FetchRefundOutcome.LookupFailed("PROVIDER_PARSE_ERROR", "Razorpay refund payload unreadable.");
        }
    }

    @Override
    public FetchPaymentRefundsOutcome fetchRefundsForPayment(
            PaymentMode mode, PaymentCredentialsPayload credentials, String providerPaymentId) {
        Objects.requireNonNull(providerPaymentId, "providerPaymentId must not be null");
        if (!isKeyValidForMode(mode, credentials.keyId())) {
            return new FetchPaymentRefundsOutcome.LookupFailed(
                    "MODE_KEY_MISMATCH", "Credential key does not match mode.");
        }
        String encodedId = URLEncoder.encode(providerPaymentId, StandardCharsets.UTF_8);
        try {
            HttpResponse<String> res = sendGet("/v1/payments/" + encodedId + "/refunds", credentials);
            if (res.statusCode() == 404) {
                return new FetchPaymentRefundsOutcome.NotFound();
            }
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                return new FetchPaymentRefundsOutcome.LookupFailed(
                        "PROVIDER_HTTP_" + res.statusCode(),
                        "Payment refunds lookup returned HTTP " + res.statusCode() + ".");
            }
            JsonNode root = objectMapper.readTree(res.body());
            JsonNode itemsNode = root.path("items");
            if (!itemsNode.isArray()) {
                return new FetchPaymentRefundsOutcome.LookupFailed(
                        "PROVIDER_MALFORMED_RESPONSE", "Razorpay payment refunds missing items array.");
            }
            List<ProviderRefundSummary> refunds = new ArrayList<>();
            for (JsonNode item : itemsNode) {
                refunds.add(parseRefundSummary(item));
            }
            return new FetchPaymentRefundsOutcome.Found(List.copyOf(refunds));
        } catch (HttpTimeoutException ex) {
            return new FetchPaymentRefundsOutcome.LookupFailed(
                    "PROVIDER_TIMEOUT", "Razorpay payment refunds lookup timed out.");
        } catch (IOException ex) {
            return new FetchPaymentRefundsOutcome.LookupFailed(
                    "PROVIDER_IO_ERROR", "Razorpay payment refunds lookup I/O failure.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FetchPaymentRefundsOutcome.LookupFailed(
                    "PROVIDER_INTERRUPTED", "Razorpay payment refunds lookup interrupted.");
        } catch (Exception ex) {
            return new FetchPaymentRefundsOutcome.LookupFailed(
                    "PROVIDER_PARSE_ERROR", "Razorpay payment refunds payload unreadable.");
        }
    }

    private static CreateRefundOutcome validateCreateRefundCommand(CreateProviderRefundCommand command) {
        if (!isKeyValidForMode(command.mode(), command.credentials().keyId())) {
            return new CreateRefundOutcome.DefinitiveRejection(
                    "MODE_KEY_MISMATCH", "Gateway credentials do not match expected mode " + command.mode());
        }
        if (command.amountPaise() < MIN_RAZORPAY_PAISE) {
            return new CreateRefundOutcome.DefinitiveRejection(
                    "AMOUNT_BELOW_MINIMUM", "Refund amount must be at least 100 paise for Razorpay.");
        }
        if (!"INR".equalsIgnoreCase(command.currency())) {
            return new CreateRefundOutcome.DefinitiveRejection(
                    "UNSUPPORTED_CURRENCY", "Unsupported currency: " + command.currency());
        }
        if (command.receipt().isBlank() || command.receipt().length() > 40) {
            return new CreateRefundOutcome.DefinitiveRejection(
                    "RECEIPT_INVALID", "Refund receipt must be 1..40 characters for Razorpay.");
        }
        return null;
    }

    private CreateRefundOutcome mapCreateRefundResponse(CreateProviderRefundCommand command, HttpResponse<String> res) {
        int status = res.statusCode();
        if (status >= 200 && status < 300) {
            return parseAndValidateCreatedRefund(command, res.body());
        }
        if (status >= 400 && status < 500 && status != 408 && status != 429) {
            String providerCode = extractSafeRazorpayErrorCode(res.body());
            return new CreateRefundOutcome.DefinitiveRejection(
                    providerCode != null ? providerCode : "RAZORPAY_4XX_" + status,
                    "Gateway rejected refund creation (HTTP " + status + ").");
        }
        log.warn("Razorpay POST refund returned ambiguous status={} refundId={}", status, command.refundId());
        return new CreateRefundOutcome.AmbiguousFailure(
                RefundOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                "PROVIDER_HTTP_" + status,
                "Gateway returned transient HTTP " + status + "; refund creation outcome uncertain.");
    }

    private CreateRefundOutcome parseAndValidateCreatedRefund(CreateProviderRefundCommand command, String body) {
        try {
            ProviderRefundSummary summary = parseRefundSummary(objectMapper.readTree(body));
            boolean validIdentity = summary.providerRefundId() != null
                    && !summary.providerRefundId().isBlank()
                    && command.providerPaymentId().equals(summary.providerPaymentId());
            boolean validMoney = summary.amountPaise() == command.amountPaise()
                    && summary.currency() != null
                    && command.currency().equalsIgnoreCase(summary.currency());
            boolean validReceipt =
                    summary.receipt() == null || command.receipt().equals(summary.receipt());
            boolean validStatus = summary.status() != null && !summary.status().isBlank();
            if (!validIdentity || !validMoney || !validReceipt || !validStatus) {
                return new CreateRefundOutcome.AmbiguousFailure(
                        RefundOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                        "PROVIDER_RESPONSE_MISMATCH",
                        "Gateway refund HTTP 200 response mismatched payment, amount, currency, or receipt.");
            }
            return new CreateRefundOutcome.Created(summary);
        } catch (Exception ex) {
            return new CreateRefundOutcome.AmbiguousFailure(
                    RefundOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                    "PROVIDER_PARSE_ERROR",
                    "Gateway returned HTTP 200 refund response with unreadable body.");
        }
    }

    private static ProviderRefundSummary parseRefundSummary(JsonNode root) {
        String id = textOrNull(root, "id");
        String paymentId = textOrNull(root, "payment_id");
        long amount = root.path("amount").asLong(-1L);
        String currency = textOrNull(root, "currency");
        String receipt = textOrNull(root, "receipt");
        String status = textOrNull(root, "status");
        String speedReq = textOrNull(root, "speed_requested");
        String speedProc = textOrNull(root, "speed_processed");
        Long createdAt = root.has("created_at") && root.path("created_at").isNumber()
                ? root.path("created_at").asLong()
                : null;
        String errCode = SafeMetadataSanitizer.sanitizeSummary(textOrNull(root, "error_code"), 64);
        String errDesc = SafeMetadataSanitizer.sanitizeSummary(textOrNull(root, "error_description"), 200);
        return new ProviderRefundSummary(
                id, paymentId, amount, currency, receipt, status, speedReq, speedProc, createdAt, errCode, errDesc);
    }

    private CreateOrderOutcome parseAndValidateCreatedOrder(CreateProviderOrderCommand command, String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            String providerOrderId = textOrNull(root, "id");
            long amount = root.path("amount").asLong(-1L);
            String currency = textOrNull(root, "currency");
            String receipt = textOrNull(root, "receipt");
            String status = textOrNull(root, "status");
            if (providerOrderId == null || providerOrderId.isBlank()) {
                return new CreateOrderOutcome.DefinitiveRejection(
                        "PROVIDER_INVALID_RESPONSE", "Gateway response omitted provider order ID.");
            }
            if (amount != command.amountPaise()
                    || currency == null
                    || !command.currency().equalsIgnoreCase(currency)
                    || !command.receipt().equals(receipt)) {
                return new CreateOrderOutcome.DefinitiveRejection(
                        "PROVIDER_RESPONSE_MISMATCH",
                        "Gateway order response mismatched amount, currency, or receipt.");
            }
            return new CreateOrderOutcome.Created(
                    providerOrderId, amount, currency.toUpperCase(Locale.ROOT), receipt, status);
        } catch (Exception ex) {
            return new CreateOrderOutcome.AmbiguousFailure(
                    PaymentOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                    "PROVIDER_PARSE_ERROR",
                    "Gateway returned HTTP 200 with unreadable response body.");
        }
    }

    private static ProviderPaymentSummary parsePaymentSummary(JsonNode root) {
        String id = textOrNull(root, "id");
        String orderId = textOrNull(root, "order_id");
        long amount = root.path("amount").asLong(-1L);
        String currency = textOrNull(root, "currency");
        String status = textOrNull(root, "status");
        boolean captured = root.path("captured").asBoolean(false) || "captured".equalsIgnoreCase(status);
        String errCode = SafeMetadataSanitizer.sanitizeSummary(textOrNull(root, "error_code"), 64);
        String errDesc = SafeMetadataSanitizer.sanitizeSummary(textOrNull(root, "error_description"), 200);
        return new ProviderPaymentSummary(id, orderId, amount, currency, status, captured, errCode, errDesc);
    }

    private HttpResponse<String> sendGet(String pathAndQuery, PaymentCredentialsPayload credentials)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(resolveEndpointUri(pathAndQuery))
                .timeout(properties.razorpay().readTimeout())
                .header("Authorization", basicAuthHeader(credentials))
                .header("Accept", "application/json")
                .GET()
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> sendPost(String path, PaymentCredentialsPayload credentials, String jsonBody)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(resolveEndpointUri(path))
                .timeout(properties.razorpay().readTimeout())
                .header("Authorization", basicAuthHeader(credentials))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private URI resolveEndpointUri(String pathAndQuery) {
        String base = properties.razorpay().baseUrl();
        String trimmedBase = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        return URI.create(trimmedBase + pathAndQuery);
    }

    private static String basicAuthHeader(PaymentCredentialsPayload credentials) {
        String raw = credentials.keyId() + ":" + credentials.keySecret();
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isKeyValidForMode(PaymentMode mode, String keyId) {
        if (mode == null || keyId == null) {
            return false;
        }
        return mode == PaymentMode.TEST ? keyId.startsWith("rzp_test_") : keyId.startsWith("rzp_live_");
    }

    private String extractSafeRazorpayErrorCode(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            String code = textOrNull(root.path("error"), "code");
            return SafeMetadataSanitizer.sanitizeSummary(code, 64);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        JsonNode child = node.path(field);
        return child.isMissingNode() || child.isNull() ? null : child.asString();
    }
}
