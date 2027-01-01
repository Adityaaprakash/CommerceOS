package com.commerceos.platformops.api.web;

import com.commerceos.platformops.application.PlatformBillingWebhookService;
import com.commerceos.platformops.application.PlatformBillingWebhookService.PlatformWebhookAckResponse;
import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Unauthenticated raw-body webhook ingestion controller for CommerceOS platform SaaS billing
 * ({@code POST /api/v1/webhooks/subscription-billing}). Strictly isolated from merchant commerce
 * payment webhooks ({@code /api/v1/webhooks/commerce-payments/**}).
 */
@RestController
@RequestMapping("/api/v1/webhooks/subscription-billing")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Platform Billing Webhooks", description = "Raw-body HMAC platform SaaS billing webhook ingestion")
public class PlatformBillingWebhookController {

    private static final String HEADER_RAZORPAY_SIGNATURE = "X-Razorpay-Signature";
    private static final String HEADER_RAZORPAY_EVENT_ID = "X-Razorpay-Event-Id";
    private static final String HEADER_X_TENANT_ID = "X-Tenant-Id";

    private final PlatformBillingWebhookService webhookService;
    private final PlatformBillingProperties properties;

    public PlatformBillingWebhookController(
            PlatformBillingWebhookService webhookService, PlatformBillingProperties properties) {
        this.webhookService = Objects.requireNonNull(webhookService, "webhookService must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @PostMapping
    @Operation(summary = "Authenticate raw bytes, deduplicate, and durably queue a platform SaaS billing webhook event")
    public ResponseEntity<PlatformWebhookAckResponse> receivePlatformWebhook(
            @RequestHeader(value = HEADER_RAZORPAY_EVENT_ID, required = false) String eventIdHeader,
            @RequestHeader(value = HEADER_RAZORPAY_SIGNATURE, required = false) String signatureHeader,
            HttpServletRequest httpRequest)
            throws IOException {
        if (httpRequest.getHeader(HEADER_X_TENANT_ID) != null) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED,
                    "Platform billing webhook requests must not supply client X-Tenant-Id headers.");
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
        PlatformWebhookAckResponse ack = webhookService.ingestRazorpayWebhook(eventIdHeader, signatureHeader, rawBody);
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
