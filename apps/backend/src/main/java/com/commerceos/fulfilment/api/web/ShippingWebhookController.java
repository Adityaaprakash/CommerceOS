package com.commerceos.fulfilment.api.web;

import com.commerceos.fulfilment.application.ShippingWebhookService;
import com.commerceos.fulfilment.application.ShippingWebhookService.ShippingWebhookAckResponse;
import com.commerceos.fulfilment.internal.config.ShippingProperties;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Unauthenticated raw-body shipping webhook ingestion endpoint authenticated strictly by opaque
 * {@code connectionRef} and constant-time {@code x-api-key} shared-secret verification.
 */
@RestController
@RequestMapping("/api/v1/webhooks/shipping")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Shipping Webhooks", description = "Authenticated Shiprocket tracking webhook ingestion")
public class ShippingWebhookController {

    private static final String HEADER_X_API_KEY = "x-api-key";
    private static final String HEADER_EVENT_ID = "X-Shiprocket-Event-Id";
    private static final String HEADER_X_TENANT_ID = "X-Tenant-Id";

    private final ShippingWebhookService webhookService;
    private final ShippingProperties properties;

    public ShippingWebhookController(ShippingWebhookService webhookService, ShippingProperties properties) {
        this.webhookService = Objects.requireNonNull(webhookService, "webhookService must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @PostMapping("/{connectionRef}")
    @Operation(summary = "Ingest, verify x-api-key, deduplicate, and durably queue a Shiprocket tracking webhook")
    public ResponseEntity<ShippingWebhookAckResponse> receiveWebhook(
            @PathVariable String connectionRef,
            @RequestHeader(value = HEADER_EVENT_ID, required = false) String eventIdHeader,
            @RequestHeader(value = HEADER_X_API_KEY, required = false) String apiKeyHeader,
            HttpServletRequest httpRequest)
            throws IOException {
        if (httpRequest.getHeader(HEADER_X_TENANT_ID) != null) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED,
                    "Shipping webhook requests must not supply client X-Tenant-Id headers.");
        }
        int maxBytes = properties.webhook().maxPayloadBytes();
        long declaredLength = httpRequest.getContentLengthLong();
        if (declaredLength > maxBytes) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
                    .cacheControl(CacheControl.noStore())
                    .build();
        }
        byte[] rawBody = readBoundedRawBytes(httpRequest.getInputStream(), maxBytes);
        if (rawBody == null) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
                    .cacheControl(CacheControl.noStore())
                    .build();
        }
        ShippingWebhookAckResponse ack = webhookService.ingestShiprocketWebhook(
                connectionRef, eventIdHeader, apiKeyHeader, rawBody, httpRequest);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ack);
    }

    private static byte[] readBoundedRawBytes(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buf = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }
}
