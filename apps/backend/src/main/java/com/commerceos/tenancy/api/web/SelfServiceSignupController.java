package com.commerceos.tenancy.api.web;

import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceSignupAcceptedResponse;
import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceSignupRequest;
import com.commerceos.tenancy.application.SelfServiceSignupService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public merchant-audience self-service signup entrypoint under {@code /api/v1/platform/signup}.
 * Never creates platform operator accounts or reserves subdomains before email verification.
 */
@RestController
@RequestMapping("/api/v1/platform/signup")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Self-Service Onboarding", description = "Merchant signup and verified self-service workspace onboarding")
public class SelfServiceSignupController {

    private final SelfServiceSignupService signupService;

    public SelfServiceSignupController(SelfServiceSignupService signupService) {
        this.signupService = Objects.requireNonNull(signupService, "signupService must not be null");
    }

    @PostMapping
    @Operation(summary = "Submit a self-service merchant signup request (non-enumerating, email verification required)")
    @ApiResponse(responseCode = "202", description = "Signup request accepted pending email verification")
    public ResponseEntity<SelfServiceSignupAcceptedResponse> signup(
            @Parameter(description = "Required idempotency key (1-128 visible ASCII characters).", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @Valid @RequestBody SelfServiceSignupRequest request,
            HttpServletRequest httpRequest) {
        SelfServiceSignupAcceptedResponse body = signupService.submitSignup(request, idempotencyKey, httpRequest);
        return ResponseEntity.accepted()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .header("Referrer-Policy", "no-referrer")
                .body(body);
    }
}
