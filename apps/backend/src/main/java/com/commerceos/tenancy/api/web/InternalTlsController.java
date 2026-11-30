package com.commerceos.tenancy.api.web;

import com.commerceos.tenancy.application.TenantModels.TlsEligibilityDecision;
import com.commerceos.tenancy.application.TenantProvisioningService;
import io.swagger.v3.oas.annotations.Hidden;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal TLS issuance eligibility oracle (e.g. Caddy {@code on_demand_tls ask} endpoint).
 * Strictly excluded from public OpenAPI specifications and gated behind internal authentication.
 */
@RestController
@RequestMapping("/internal/domains")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Hidden
public class InternalTlsController {

    private final TenantProvisioningService provisioningService;

    public InternalTlsController(TenantProvisioningService provisioningService) {
        this.provisioningService = Objects.requireNonNull(provisioningService, "provisioningService must not be null");
    }

    @GetMapping("/tls-eligible")
    public ResponseEntity<TlsEligibilityResponse> checkTlsEligibility(@RequestParam("domain") String domain) {
        TlsEligibilityDecision decision = provisioningService.evaluateTlsEligibility(domain);
        TlsEligibilityResponse body = new TlsEligibilityResponse(
                decision.eligible(),
                decision.normalizedHost(),
                decision.tlsStatus() != null ? decision.tlsStatus().name() : null,
                decision.reason());
        if (!decision.eligible()) {
            HttpStatus status =
                    "DOMAIN_NOT_VERIFIED".equals(decision.reason()) ? HttpStatus.NOT_FOUND : HttpStatus.FORBIDDEN;
            return ResponseEntity.status(status).body(body);
        }
        return ResponseEntity.ok(body);
    }

    public record TlsEligibilityResponse(boolean eligible, String normalizedHost, String tlsStatus, String reason) {}
}
