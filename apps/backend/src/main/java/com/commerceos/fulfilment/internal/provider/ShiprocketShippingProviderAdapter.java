package com.commerceos.fulfilment.internal.provider;

import com.commerceos.fulfilment.application.ShippingCapabilities;
import com.commerceos.fulfilment.application.ShippingProviderPort;
import com.commerceos.fulfilment.domain.ShippingCredentialsPayload;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.internal.config.ShippingProperties;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Production Shiprocket REST API adapter built on JDK {@link HttpClient} with strict connect/read
 * deadlines, {@code Redirect.NEVER}, tenant+connection-versioned Redis token caching with single
 * {@code 401} refresh, zero blind retries on creation timeouts, and secret-free structured error handling.
 */
@Component
public class ShiprocketShippingProviderAdapter implements ShippingProviderPort {

    private static final Logger log = LoggerFactory.getLogger(ShiprocketShippingProviderAdapter.class);

    private final ShippingProperties properties;
    private final ShiprocketTokenService tokenService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public ShiprocketShippingProviderAdapter(
            ShippingProperties properties, ShiprocketTokenService tokenService, ObjectMapper objectMapper) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.tokenService = Objects.requireNonNull(tokenService, "tokenService must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.shiprocket().connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public ShippingProvider provider() {
        return ShippingProvider.SHIPROCKET;
    }

    @Override
    public ShippingCapabilities capabilities() {
        return ShippingCapabilities.fullShiprocket();
    }

    @Override
    public ValidationOutcome validateCredentials(
            UUID tenantId,
            UUID connectionId,
            long credentialVersion,
            ShippingMode mode,
            ShippingCredentialsPayload creds) {
        try {
            tokenService.evictToken(tenantId, connectionId, credentialVersion, mode);
            String token = loginForToken(creds);
            if (token == null || token.isBlank()) {
                return new ValidationOutcome(false, "PROVIDER_UNAUTHORIZED", "Shiprocket rejected credentials.");
            }
            HttpResponse<String> check = sendJsonGet("/v1/external/orders?per_page=1", token);
            if (check.statusCode() >= 200 && check.statusCode() < 300) {
                return new ValidationOutcome(true, null, "Shiprocket credentials verified.");
            }
            return new ValidationOutcome(
                    false,
                    "PROVIDER_HTTP_" + check.statusCode(),
                    "Shiprocket returned HTTP " + check.statusCode() + ".");
        } catch (HttpTimeoutException ex) {
            return new ValidationOutcome(false, "PROVIDER_TIMEOUT", "Shiprocket verification timed out.");
        } catch (IOException ex) {
            return new ValidationOutcome(false, "PROVIDER_IO_ERROR", "Unable to reach Shiprocket API.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new ValidationOutcome(false, "PROVIDER_INTERRUPTED", "Shiprocket verification interrupted.");
        }
    }

    @Override
    public ExternalShipmentResult createExternalShipment(
            ShippingConnectionContext conn, CreateExternalShipmentRequest request) {
        try {
            String json = objectMapper.writeValueAsString(ShiprocketPayloadCodec.buildAdhocOrderPayload(request));
            HttpResponse<String> res =
                    sendAuthenticatedPostWithSingle401Refresh(conn, "/v1/external/orders/create/adhoc", json);
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                return ShiprocketPayloadCodec.parseCreateOrderResponse(objectMapper, res.body());
            }
            if (res.statusCode() >= 500 || res.statusCode() == 429) {
                return new ExternalShipmentResult(
                        true, null, null, null, "PROVIDER_HTTP_" + res.statusCode(), "Shiprocket transient failure");
            }
            return new ExternalShipmentResult(
                    false,
                    null,
                    null,
                    null,
                    "PROVIDER_HTTP_" + res.statusCode(),
                    extractSafeError(
                            res.body(), "Shiprocket rejected shipment creation (HTTP " + res.statusCode() + ")."));
        } catch (HttpTimeoutException ex) {
            return new ExternalShipmentResult(
                    true, null, null, null, "PROVIDER_TIMEOUT", "Shiprocket request timed out.");
        } catch (IOException ex) {
            return new ExternalShipmentResult(
                    true, null, null, null, "PROVIDER_IO_ERROR", "Shiprocket network failure.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new ExternalShipmentResult(true, null, null, null, "PROVIDER_INTERRUPTED", "Interrupted.");
        }
    }

    @Override
    public ExternalOrderLookupOutcome findExternalOrderByChannelOrderId(
            ShippingConnectionContext conn, String channelOrderId) {
        try {
            String path = "/v1/external/orders?filter_by=channel_order_id&filter=" + urlEncode(channelOrderId);
            HttpResponse<String> res = sendAuthenticatedGetWithSingle401Refresh(conn, path);
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                ExternalOrderLookupResult match =
                        ShiprocketPayloadCodec.parseOrderLookupResponse(objectMapper, res.body(), channelOrderId);
                return match != null
                        ? new ExternalOrderLookupOutcome.Found(match)
                        : new ExternalOrderLookupOutcome.NotFound();
            }
            return new ExternalOrderLookupOutcome.Unavailable(
                    "PROVIDER_HTTP_" + res.statusCode(), "Shiprocket order lookup returned HTTP " + res.statusCode());
        } catch (HttpTimeoutException ex) {
            return new ExternalOrderLookupOutcome.Unavailable("PROVIDER_TIMEOUT", "Order lookup timed out.");
        } catch (IOException ex) {
            return new ExternalOrderLookupOutcome.Unavailable("PROVIDER_IO_ERROR", "Order lookup network error.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new ExternalOrderLookupOutcome.Unavailable("PROVIDER_INTERRUPTED", "Order lookup interrupted.");
        }
    }

    @Override
    public List<CourierOption> checkServiceability(ShippingConnectionContext conn, ServiceabilityQuery q) {
        try {
            String path = "/v1/external/courier/serviceability/?pickup_postcode="
                    + urlEncode(q.pickupPostcode())
                    + "&delivery_postcode="
                    + urlEncode(q.deliveryPostcode())
                    + "&weight="
                    + urlEncode(q.weightKg().toPlainString())
                    + "&cod="
                    + (q.cod() ? "1" : "0");
            HttpResponse<String> res = sendAuthenticatedGetWithSingle401Refresh(conn, path);
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                return ShiprocketPayloadCodec.parseServiceabilityResponse(objectMapper, res.body());
            }
            return List.of();
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return List.of();
        }
    }

    @Override
    public AwbAssignmentResult assignAwb(ShippingConnectionContext conn, AssignAwbRequest request) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("shipment_id", parseNumericIdOrString(request.providerShipmentId()));
            if (request.courierCompanyId() != null) {
                body.put("courier_id", request.courierCompanyId());
            }
            HttpResponse<String> res = sendAuthenticatedPostWithSingle401Refresh(
                    conn, "/v1/external/courier/assign/awb", objectMapper.writeValueAsString(body));
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                return ShiprocketPayloadCodec.parseAwbResponse(objectMapper, res.body());
            }
            if (res.statusCode() >= 500 || res.statusCode() == 429) {
                return new AwbAssignmentResult(
                        true, null, null, null, null, "PROVIDER_HTTP_" + res.statusCode(), "Transient error");
            }
            return new AwbAssignmentResult(
                    false,
                    null,
                    null,
                    null,
                    null,
                    "PROVIDER_HTTP_" + res.statusCode(),
                    extractSafeError(res.body(), "Shiprocket rejected AWB assignment."));
        } catch (HttpTimeoutException ex) {
            return new AwbAssignmentResult(true, null, null, null, null, "PROVIDER_TIMEOUT", "Timed out.");
        } catch (IOException ex) {
            return new AwbAssignmentResult(true, null, null, null, null, "PROVIDER_IO_ERROR", "Network failure.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new AwbAssignmentResult(true, null, null, null, null, "PROVIDER_INTERRUPTED", "Interrupted.");
        }
    }

    @Override
    public PickupScheduleResult schedulePickup(ShippingConnectionContext conn, SchedulePickupRequest request) {
        try {
            Map<String, Object> body =
                    Map.of("shipment_id", List.of(parseNumericIdOrString(request.providerShipmentId())));
            HttpResponse<String> res = sendAuthenticatedPostWithSingle401Refresh(
                    conn, "/v1/external/courier/generate/pickup", objectMapper.writeValueAsString(body));
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                return ShiprocketPayloadCodec.parsePickupResponse(objectMapper, res.body());
            }
            if (res.statusCode() >= 500 || res.statusCode() == 429) {
                return new PickupScheduleResult(
                        true, false, null, null, null, "PROVIDER_HTTP_" + res.statusCode(), "Transient error");
            }
            return new PickupScheduleResult(
                    false,
                    false,
                    null,
                    null,
                    null,
                    "PROVIDER_HTTP_" + res.statusCode(),
                    extractSafeError(res.body(), "Shiprocket rejected pickup scheduling."));
        } catch (HttpTimeoutException ex) {
            return new PickupScheduleResult(true, false, null, null, null, "PROVIDER_TIMEOUT", "Timed out.");
        } catch (IOException ex) {
            return new PickupScheduleResult(true, false, null, null, null, "PROVIDER_IO_ERROR", "Network failure.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new PickupScheduleResult(true, false, null, null, null, "PROVIDER_INTERRUPTED", "Interrupted.");
        }
    }

    @Override
    public TrackingSnapshotResult fetchTracking(ShippingConnectionContext conn, TrackingLookupRequest request) {
        try {
            String path = request.awbCode() != null && !request.awbCode().isBlank()
                    ? "/v1/external/courier/track/awb/" + urlEncode(request.awbCode())
                    : "/v1/external/courier/track/shipment/" + urlEncode(request.providerShipmentId());
            HttpResponse<String> res = sendAuthenticatedGetWithSingle401Refresh(conn, path);
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                return ShiprocketPayloadCodec.parseTrackingResponse(objectMapper, res.body());
            }
            return new TrackingSnapshotResult(
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    "PROVIDER_HTTP_" + res.statusCode(),
                    "Tracking lookup returned HTTP " + res.statusCode());
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new TrackingSnapshotResult(
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    "PROVIDER_IO_ERROR",
                    "Tracking lookup failed");
        }
    }

    @Override
    public CancellationResult cancelExternalShipment(
            ShippingConnectionContext conn, CancelExternalShipmentRequest request) {
        try {
            Map<String, Object> body = Map.of("ids", List.of(parseNumericIdOrString(request.providerOrderId())));
            HttpResponse<String> res = sendAuthenticatedPostWithSingle401Refresh(
                    conn, "/v1/external/orders/cancel", objectMapper.writeValueAsString(body));
            return ShiprocketPayloadCodec.parseCancelResponse(objectMapper, res.body(), res.statusCode());
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new CancellationResult(false, null, "PROVIDER_IO_ERROR", "Shiprocket cancellation failed.");
        }
    }

    private HttpResponse<String> sendAuthenticatedPostWithSingle401Refresh(
            ShippingConnectionContext conn, String path, String jsonBody) throws IOException, InterruptedException {
        String token = acquireToken(conn);
        HttpResponse<String> res = sendJsonPost(path, jsonBody, token);
        if (res.statusCode() == 401) {
            tokenService.evictToken(conn.tenantId(), conn.connectionId(), conn.credentialVersion(), conn.mode());
            token = acquireToken(conn);
            res = sendJsonPost(path, jsonBody, token);
        }
        return res;
    }

    private HttpResponse<String> sendAuthenticatedGetWithSingle401Refresh(ShippingConnectionContext conn, String path)
            throws IOException, InterruptedException {
        String token = acquireToken(conn);
        HttpResponse<String> res = sendJsonGet(path, token);
        if (res.statusCode() == 401) {
            tokenService.evictToken(conn.tenantId(), conn.connectionId(), conn.credentialVersion(), conn.mode());
            token = acquireToken(conn);
            res = sendJsonGet(path, token);
        }
        return res;
    }

    private String acquireToken(ShippingConnectionContext conn) {
        return tokenService.getOrAcquireToken(
                conn.tenantId(), conn.connectionId(), conn.credentialVersion(), conn.mode(), () -> {
                    try {
                        String tok = loginForToken(conn.credentials());
                        if (tok == null || tok.isBlank()) {
                            throw new IllegalStateException("Shiprocket login returned no token");
                        }
                        return tok;
                    } catch (IOException ex) {
                        log.warn("Shiprocket auth login failed for connection {}", conn.connectionId());
                        return null;
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                });
    }

    private String loginForToken(ShippingCredentialsPayload creds) throws IOException, InterruptedException {
        String body =
                objectMapper.writeValueAsString(Map.of("email", creds.apiEmail(), "password", creds.apiPassword()));
        HttpResponse<String> res = sendJsonPost("/v1/external/auth/login", body, null);
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            return null;
        }
        JsonNode node = objectMapper.readTree(res.body());
        JsonNode tokenNode = node.get("token");
        return tokenNode == null || tokenNode.isNull() ? null : tokenNode.asString();
    }

    private HttpResponse<String> sendJsonGet(String path, String bearerToken) throws IOException, InterruptedException {
        HttpRequest.Builder req = HttpRequest.newBuilder(buildUri(path))
                .timeout(properties.shiprocket().readTimeout())
                .header("Accept", "application/json")
                .GET();
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> sendJsonPost(String path, String jsonBody, String bearerToken)
            throws IOException, InterruptedException {
        HttpRequest.Builder req = HttpRequest.newBuilder(buildUri(path))
                .timeout(properties.shiprocket().readTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private URI buildUri(String path) {
        String base = properties.shiprocket().baseUrl().trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + path);
    }

    private String extractSafeError(String rawBody, String fallback) {
        try {
            return ShiprocketPayloadCodec.safeSnippet(objectMapper.readTree(rawBody), fallback);
        } catch (Exception ex) {
            return fallback;
        }
    }

    private static Object parseNumericIdOrString(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            return raw;
        }
    }

    private static String urlEncode(String val) {
        return URLEncoder.encode(val, StandardCharsets.UTF_8);
    }
}
