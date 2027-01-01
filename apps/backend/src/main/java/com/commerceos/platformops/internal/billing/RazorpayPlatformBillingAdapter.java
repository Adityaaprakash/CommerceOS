package com.commerceos.platformops.internal.billing;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Isolated platform Razorpay Subscriptions REST v1 adapter ({@code /v1/subscriptions}).
 * Strictly separated from merchant commerce credentials and payment-attempt adapters.
 * Uses {@code Redirect.NEVER}, bounded timeouts, zero blind retries on mutations, and validates
 * every untrusted provider response field against expected local plan/state invariants.
 *
 * <p>Official Razorpay limitation: {@code POST /v1/subscriptions} has no documented client
 * idempotency header or note-based lookup endpoint, so timeouts/5xx return {@code AmbiguousFailure}
 * rather than retrying blindly.
 */
@Component
public class RazorpayPlatformBillingAdapter implements PlatformSubscriptionProviderPort {

    private static final Logger log = LoggerFactory.getLogger(RazorpayPlatformBillingAdapter.class);
    private static final Pattern SUB_ID_PATTERN = Pattern.compile("^sub_[A-Za-z0-9]{6,64}$");
    private static final Pattern PLAN_ID_PATTERN = Pattern.compile("^plan_[A-Za-z0-9]{6,64}$");
    private static final Set<String> KNOWN_STATUSES = Set.of(
            "created", "authenticated", "active", "pending", "halted", "paused", "cancelled", "completed", "expired");

    private final PlatformBillingProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public RazorpayPlatformBillingAdapter(PlatformBillingProperties properties, ObjectMapper objectMapper) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.razorpay().connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public CreateSubscriptionOutcome createSubscription(CreateProviderSubscriptionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        if (!properties.enabled()) {
            return new CreateSubscriptionOutcome.DefinitiveRejection(
                    "PLATFORM_BILLING_DISABLED", "Platform billing provider is not configured.");
        }
        if (!PLAN_ID_PATTERN.matcher(command.providerPlanId()).matches()) {
            return new CreateSubscriptionOutcome.DefinitiveRejection(
                    "INVALID_PROVIDER_PLAN_ID", "Configured provider plan identifier is invalid.");
        }
        Map<String, Object> body = buildCreateBody(command);
        try {
            String json = objectMapper.writeValueAsString(body);
            HttpResponse<String> res = sendPost("/v1/subscriptions", json);
            return mapCreateResponse(command, res);
        } catch (HttpTimeoutException ex) {
            log.warn("Platform Razorpay POST /v1/subscriptions timed out opId={}", command.operationId());
            return new CreateSubscriptionOutcome.AmbiguousFailure(
                    "TIMEOUT_AMBIGUOUS", "PROVIDER_TIMEOUT", "Subscription creation timed out; outcome uncertain.");
        } catch (IOException ex) {
            log.warn("Platform Razorpay POST /v1/subscriptions I/O error opId={}", command.operationId());
            return new CreateSubscriptionOutcome.AmbiguousFailure(
                    "IO_ERROR_AMBIGUOUS", "PROVIDER_IO_ERROR", "Transport error occurred; outcome uncertain.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new CreateSubscriptionOutcome.AmbiguousFailure(
                    "INTERRUPTED_AMBIGUOUS", "PROVIDER_INTERRUPTED", "Request interrupted; outcome uncertain.");
        }
    }

    @Override
    public FetchSubscriptionOutcome fetchSubscription(String externalSubscriptionId) {
        if (!properties.enabled()) {
            return new FetchSubscriptionOutcome.Unavailable(
                    "PLATFORM_BILLING_DISABLED", "Platform billing provider is not configured.");
        }
        if (externalSubscriptionId == null
                || !SUB_ID_PATTERN.matcher(externalSubscriptionId).matches()) {
            return new FetchSubscriptionOutcome.NotFound("Invalid subscription identifier format.");
        }
        try {
            HttpResponse<String> res = sendGet("/v1/subscriptions/" + externalSubscriptionId);
            if (res.statusCode() == 404) {
                return new FetchSubscriptionOutcome.NotFound("Subscription not found at provider.");
            }
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                return new FetchSubscriptionOutcome.Unavailable(
                        "PROVIDER_HTTP_" + res.statusCode(), "Provider fetch returned HTTP " + res.statusCode() + ".");
            }
            ProviderSubscriptionSnapshot snap = parseAndValidateSnapshot(res.body(), null);
            return snap == null
                    ? new FetchSubscriptionOutcome.Unavailable(
                            "PROVIDER_MALFORMED_RESPONSE", "Provider subscription response failed validation.")
                    : new FetchSubscriptionOutcome.Found(snap);
        } catch (HttpTimeoutException ex) {
            return new FetchSubscriptionOutcome.Unavailable("PROVIDER_TIMEOUT", "Provider fetch timed out.");
        } catch (IOException ex) {
            return new FetchSubscriptionOutcome.Unavailable("PROVIDER_IO_ERROR", "Unable to reach provider API.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FetchSubscriptionOutcome.Unavailable("PROVIDER_INTERRUPTED", "Provider fetch interrupted.");
        }
    }

    @Override
    public CancelSubscriptionOutcome cancelSubscription(String externalSubscriptionId, boolean cancelAtCycleEnd) {
        if (!properties.enabled()) {
            return new CancelSubscriptionOutcome.Unavailable(
                    "PLATFORM_BILLING_DISABLED", "Platform billing provider is not configured.");
        }
        if (externalSubscriptionId == null
                || !SUB_ID_PATTERN.matcher(externalSubscriptionId).matches()) {
            return new CancelSubscriptionOutcome.Rejected(
                    "INVALID_SUBSCRIPTION_ID", "Invalid provider subscription identifier.");
        }
        try {
            String json = objectMapper.writeValueAsString(Map.of("cancel_at_cycle_end", cancelAtCycleEnd ? 1 : 0));
            return mapCancelResponse(sendPost("/v1/subscriptions/" + externalSubscriptionId + "/cancel", json));
        } catch (HttpTimeoutException ex) {
            return new CancelSubscriptionOutcome.Unavailable("PROVIDER_TIMEOUT", "Provider cancel timed out.");
        } catch (IOException ex) {
            return new CancelSubscriptionOutcome.Unavailable("PROVIDER_IO_ERROR", "Unable to reach provider API.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new CancelSubscriptionOutcome.Unavailable("PROVIDER_INTERRUPTED", "Provider cancel interrupted.");
        }
    }

    private CancelSubscriptionOutcome mapCancelResponse(HttpResponse<String> res) {
        int status = res.statusCode();
        if (status >= 200 && status < 300) {
            ProviderSubscriptionSnapshot snap = parseAndValidateSnapshot(res.body(), null);
            return snap == null
                    ? new CancelSubscriptionOutcome.Unavailable(
                            "PROVIDER_MALFORMED_RESPONSE", "Provider cancel response failed validation.")
                    : new CancelSubscriptionOutcome.Cancelled(snap);
        }
        if (status >= 400 && status < 500 && status != 429) {
            return new CancelSubscriptionOutcome.Rejected(
                    extractSafeErrorCode(res.body(), status), "Provider rejected subscription cancellation.");
        }
        return new CancelSubscriptionOutcome.Unavailable(
                "PROVIDER_HTTP_" + status, "Provider cancel returned HTTP " + status + ".");
    }

    private CreateSubscriptionOutcome mapCreateResponse(
            CreateProviderSubscriptionCommand command, HttpResponse<String> res) {
        int status = res.statusCode();
        if (status >= 200 && status < 300) {
            ProviderSubscriptionSnapshot snap = parseAndValidateSnapshot(res.body(), command.providerPlanId());
            if (snap == null) {
                return new CreateSubscriptionOutcome.AmbiguousFailure(
                        "MALFORMED_PROVIDER_RESPONSE",
                        "PROVIDER_MALFORMED_RESPONSE",
                        "Provider response failed schema/plan validation; manual reconciliation required.");
            }
            return new CreateSubscriptionOutcome.Created(snap);
        }
        if (status >= 400 && status < 500 && status != 408 && status != 429) {
            return new CreateSubscriptionOutcome.DefinitiveRejection(
                    extractSafeErrorCode(res.body(), status),
                    "Provider rejected subscription creation (HTTP " + status + ").");
        }
        log.warn("Platform Razorpay create ambiguous status={} opId={}", status, command.operationId());
        return new CreateSubscriptionOutcome.AmbiguousFailure(
                "HTTP_" + status + "_AMBIGUOUS",
                "PROVIDER_HTTP_" + status,
                "Provider returned transient HTTP " + status + "; initiation outcome uncertain.");
    }

    private ProviderSubscriptionSnapshot parseAndValidateSnapshot(String rawJson, String expectedPlanId) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            String id = textOrNull(root, "id");
            String planId = textOrNull(root, "plan_id");
            String status = textOrNull(root, "status");
            String shortUrl = textOrNull(root, "short_url");
            if (id == null || !SUB_ID_PATTERN.matcher(id).matches()) {
                return null;
            }
            if (planId == null || !PLAN_ID_PATTERN.matcher(planId).matches()) {
                return null;
            }
            if (expectedPlanId != null && !expectedPlanId.equals(planId)) {
                return null;
            }
            if (status == null || !KNOWN_STATUSES.contains(status.toLowerCase(Locale.ROOT))) {
                return null;
            }
            if (shortUrl != null && !isSafeAuthUrl(shortUrl)) {
                return null;
            }
            return new ProviderSubscriptionSnapshot(
                    id,
                    planId,
                    status.toLowerCase(Locale.ROOT),
                    shortUrl,
                    epochOrNull(root, "current_start"),
                    epochOrNull(root, "current_end"),
                    epochOrNull(root, "charge_at"),
                    root.path("paid_count").asInt(0),
                    root.path("total_count").asInt(0),
                    root.path("remaining_count").asInt(0));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private boolean isSafeAuthUrl(String rawUrl) {
        try {
            URI uri = URI.create(rawUrl);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return false;
            }
            if ("https".equalsIgnoreCase(uri.getScheme())) {
                return true;
            }
            return properties.razorpay().allowCustomBaseUrl() && "http".equalsIgnoreCase(uri.getScheme());
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private Map<String, Object> buildCreateBody(CreateProviderSubscriptionCommand command) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plan_id", command.providerPlanId());
        body.put("total_count", command.totalCount());
        body.put("quantity", 1);
        body.put("customer_notify", false);
        if (command.expireBy() != null) {
            body.put("expire_by", command.expireBy().getEpochSecond());
        }
        if (command.notes() != null && !command.notes().isEmpty()) {
            Map<String, String> boundedNotes = new LinkedHashMap<>();
            command.notes().entrySet().stream().limit(15).forEach(e -> boundedNotes.put(e.getKey(), e.getValue()));
            body.put("notes", boundedNotes);
        }
        return body;
    }

    private HttpResponse<String> sendPost(String path, String jsonBody) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(resolveUri(path))
                .timeout(properties.razorpay().readTimeout())
                .header("Authorization", basicAuthHeader())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> sendGet(String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(resolveUri(path))
                .timeout(properties.razorpay().readTimeout())
                .header("Authorization", basicAuthHeader())
                .header("Accept", "application/json")
                .GET()
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private URI resolveUri(String path) {
        String base = properties.razorpay().baseUrl().replaceAll("/+$", "");
        URI uri = URI.create(base + path);
        if (!properties.razorpay().allowCustomBaseUrl()) {
            if (!"https".equalsIgnoreCase(uri.getScheme()) || !"api.razorpay.com".equalsIgnoreCase(uri.getHost())) {
                throw new IllegalStateException("Custom platform Razorpay base URL is prohibited.");
            }
        }
        return uri;
    }

    private String basicAuthHeader() {
        var rzp = properties.razorpay();
        String raw = rzp.keyId().trim() + ":" + rzp.keySecret().trim();
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private String extractSafeErrorCode(String rawBody, int status) {
        try {
            JsonNode errCode = objectMapper.readTree(rawBody).path("error").path("code");
            if (errCode.isString() && !errCode.asString().isBlank()) {
                return SafeMetadataSanitizer.sanitizeSummary(errCode.asString(), 64);
            }
        } catch (RuntimeException ignored) {
            // Fall back to HTTP status code below.
        }
        return "RAZORPAY_HTTP_" + status;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() && !value.asString().isBlank()
                ? value.asString().trim()
                : null;
    }

    private static Instant epochOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() && value.asLong(0L) > 0L ? Instant.ofEpochSecond(value.asLong()) : null;
    }
}
