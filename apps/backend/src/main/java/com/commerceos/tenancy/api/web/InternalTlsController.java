package com.commerceos.tenancy.api.web;

import com.commerceos.tenancy.application.InternalTlsService;
import com.commerceos.tenancy.application.InternalTlsService.RoutingTargetCheckResult;
import com.commerceos.tenancy.application.InternalTlsService.TlsStatusUpdateResult;
import com.commerceos.tenancy.application.TenantModels.TlsEligibilityDecision;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal TLS issuance eligibility oracle (e.g. Caddy {@code on_demand_tls ask}), bounded
 * routing-target DNS readiness probe, and version-/host-bound TLS lifecycle transition endpoint.
 * Strictly excluded from public OpenAPI specifications and gated behind {@code ROLE_INTERNAL_CONTROL}.
 */
@RestController
@RequestMapping("/internal/domains")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Hidden
public class InternalTlsController {

    private final InternalTlsService tlsService;

    public InternalTlsController(InternalTlsService tlsService) {
        this.tlsService = Objects.requireNonNull(tlsService, "tlsService must not be null");
    }

    @GetMapping("/tls-eligible")
    public ResponseEntity<TlsEligibilityResponse> checkTlsEligibility(
            @RequestParam(value = "domain", required = false) String domain) {
        TlsEligibilityDecision decision = tlsService.evaluateTlsEligibility(domain);
        TlsEligibilityResponse body = new TlsEligibilityResponse(
                decision.eligible(),
                decision.normalizedHost(),
                decision.tlsStatus() != null ? decision.tlsStatus().name() : null,
                decision.reason());
        if (!decision.eligible()) {
            return switch (decision.reason()) {
                case "INVALID_HOSTNAME" -> ResponseEntity.badRequest().body(body);
                case "DOMAIN_NOT_VERIFIED" ->
                    ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
                case "RATE_LIMITED" ->
                    ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                            .header(HttpHeaders.RETRY_AFTER, "60")
                            .body(body);
                case "UNAVAILABLE" ->
                    ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                            .header(HttpHeaders.RETRY_AFTER, "15")
                            .body(body);
                default -> ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
            };
        }
        return ResponseEntity.ok(body);
    }

    @PostMapping("/tls-status")
    public ResponseEntity<TlsStatusUpdateResult> updateTlsStatus(
            @Valid @RequestBody UpdateTlsReadinessRequest request) {
        TlsStatusUpdateResult result = tlsService.updateTlsReadiness(
                request.domainId(),
                request.normalizedHost(),
                request.expectedVersion(),
                request.tlsStatus(),
                request.reason());
        return ResponseEntity.ok(result);
    }

    @GetMapping("/routing-target")
    public ResponseEntity<RoutingTargetCheckResult> checkRoutingTarget(@RequestParam("domain") String domain) {
        return ResponseEntity.ok(tlsService.checkRoutingTarget(domain));
    }

    public record TlsEligibilityResponse(boolean eligible, String normalizedHost, String tlsStatus, String reason) {}

    public record UpdateTlsReadinessRequest(
            @NotNull(message = "domainId is required.") UUID domainId,

            @NotBlank(message = "normalizedHost is required.")
            @Size(max = 253, message = "normalizedHost must not exceed 253 characters.")
            String normalizedHost,

            @NotNull(message = "expectedVersion is required.")
            @Min(value = 1, message = "expectedVersion must be >= 1.")
            Long expectedVersion,

            @NotBlank(message = "tlsStatus is required.") String tlsStatus,

            @Size(max = 160, message = "reason must not exceed 160 characters.")
            String reason) {}
}
