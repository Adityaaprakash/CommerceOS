package com.commerceos.identity.api.web;

import com.commerceos.identity.application.AuthDtos.CsrfTokenResponse;
import com.commerceos.identity.application.AuthDtos.EmailActionRequest;
import com.commerceos.identity.application.AuthDtos.GenericAcceptedResponse;
import com.commerceos.identity.application.AuthDtos.LoginRequest;
import com.commerceos.identity.application.AuthDtos.MfaEnrollConfirmResponse;
import com.commerceos.identity.application.AuthDtos.MfaEnrollResponse;
import com.commerceos.identity.application.AuthDtos.MfaRecoveryRequest;
import com.commerceos.identity.application.AuthDtos.MfaStepUpResponse;
import com.commerceos.identity.application.AuthDtos.PasswordResetRequest;
import com.commerceos.identity.application.AuthDtos.RecoveryCodesResponse;
import com.commerceos.identity.application.AuthDtos.RegisterRequest;
import com.commerceos.identity.application.AuthDtos.SessionResponse;
import com.commerceos.identity.application.AuthDtos.TotpCodeRequest;
import com.commerceos.identity.application.AuthDtos.VerifyEmailRequest;
import com.commerceos.identity.application.AuthService;
import com.commerceos.identity.application.MfaService;
import com.commerceos.identity.internal.security.AudienceResolver.ResolvedRequestBoundary;
import com.commerceos.identity.internal.security.IdentityAuthFilter;
import com.commerceos.shared.security.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Audience-isolated REST endpoints under {@code /api/v1/auth} covering registration,
 * opaque session login/logout, CSRF token binding, email verification, password reset,
 * TOTP MFA enrollment/challenge/recovery, and MFA step-up.
 */
@RestController
@RequestMapping("/api/v1/auth")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Authentication", description = "Audience-isolated identity, sessions, CSRF, MFA, and recovery APIs")
public class AuthController {

    private final AuthService authService;
    private final MfaService mfaService;

    public AuthController(AuthService authService, MfaService mfaService) {
        this.authService = Objects.requireNonNull(authService, "authService must not be null");
        this.mfaService = Objects.requireNonNull(mfaService, "mfaService must not be null");
    }

    @GetMapping("/csrf")
    @Operation(summary = "Issue CSRF synchronizer token bound to session or pre-authentication context")
    public CsrfTokenResponse csrf(
            @AuthenticationPrincipal AuthenticatedActor actor,
            HttpServletRequest request,
            HttpServletResponse response) {
        return authService.issueCsrfToken(actor, requireBoundary(request), request, response);
    }

    @GetMapping("/session")
    @Operation(summary = "Inspect current audience-scoped authentication session")
    public SessionResponse session(@AuthenticationPrincipal AuthenticatedActor actor, HttpServletRequest request) {
        return authService.currentSession(actor, requireBoundary(request), request);
    }

    @PostMapping("/register")
    @Operation(summary = "Register a shopper or merchant identity (platform self-registration forbidden)")
    public ResponseEntity<GenericAcceptedResponse> register(
            @Valid @RequestBody RegisterRequest request, HttpServletRequest httpRequest) {
        GenericAcceptedResponse body = authService.register(request, requireBoundary(httpRequest), httpRequest);
        return ResponseEntity.accepted().body(body);
    }

    @PostMapping("/login")
    @Operation(summary = "Authenticate with email and password for the origin audience")
    public SessionResponse login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        return authService.login(request, requireBoundary(httpRequest), httpRequest, httpResponse);
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Revoke current session and clear audience session cookie")
    public void logout(
            @AuthenticationPrincipal AuthenticatedActor actor,
            HttpServletRequest request,
            HttpServletResponse response) {
        authService.logout(actor, requireBoundary(request), request, response);
    }

    @PostMapping("/verify-email")
    @Operation(summary = "Verify identity email using single-use token")
    public GenericAcceptedResponse verifyEmail(
            @Valid @RequestBody VerifyEmailRequest request, HttpServletRequest httpRequest) {
        return authService.verifyEmail(request.token(), requireBoundary(httpRequest));
    }

    @PostMapping("/verify-email/resend")
    @Operation(summary = "Request a new verification email with non-enumerating acknowledgment")
    public ResponseEntity<GenericAcceptedResponse> resendVerification(
            @Valid @RequestBody EmailActionRequest request, HttpServletRequest httpRequest) {
        return ResponseEntity.accepted()
                .body(authService.resendVerification(request.email(), requireBoundary(httpRequest), httpRequest));
    }

    @PostMapping("/password/reset-request")
    @Operation(summary = "Initiate password reset flow with non-enumerating acknowledgment")
    public ResponseEntity<GenericAcceptedResponse> requestPasswordReset(
            @Valid @RequestBody EmailActionRequest request, HttpServletRequest httpRequest) {
        return ResponseEntity.accepted()
                .body(authService.requestPasswordReset(request.email(), requireBoundary(httpRequest), httpRequest));
    }

    @PostMapping("/password/reset")
    @Operation(summary = "Complete password reset atomically and revoke all active sessions")
    public GenericAcceptedResponse resetPassword(
            @Valid @RequestBody PasswordResetRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        return authService.resetPassword(request, requireBoundary(httpRequest), httpRequest, httpResponse);
    }

    @PostMapping("/mfa/enroll")
    @Operation(summary = "Initiate TOTP MFA enrollment for merchant or platform accounts")
    public MfaEnrollResponse enrollMfa(@AuthenticationPrincipal AuthenticatedActor actor, HttpServletRequest request) {
        return mfaService.initiateEnrollment(actor, request);
    }

    @PostMapping("/mfa/enroll/confirm")
    @Operation(summary = "Confirm TOTP enrollment with first authenticator code and emit single-display recovery codes")
    public MfaEnrollConfirmResponse confirmMfaEnrollment(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody TotpCodeRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        return mfaService.confirmEnrollment(actor, request.code(), httpRequest, httpResponse);
    }

    @PostMapping("/mfa/verify")
    @Operation(summary = "Complete MFA challenge using 6-digit TOTP code with atomic replay protection")
    public SessionResponse verifyMfaChallenge(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody TotpCodeRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        return mfaService.verifyChallenge(actor, request.code(), httpRequest, httpResponse);
    }

    @PostMapping("/mfa/step-up")
    @Operation(summary = "Refresh mfa_verified_at timestamp via fresh TOTP verification")
    public MfaStepUpResponse stepUpMfa(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody TotpCodeRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        return mfaService.stepUp(actor, request.code(), httpRequest, httpResponse);
    }

    @PostMapping("/mfa/recovery")
    @Operation(summary = "Complete MFA challenge using a single-use recovery code")
    public SessionResponse recoverMfa(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody MfaRecoveryRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        return mfaService.recoverWithCode(actor, request.recoveryCode(), httpRequest, httpResponse);
    }

    @PostMapping("/mfa/recovery/regenerate")
    @Operation(summary = "Regenerate single-use MFA recovery codes after recent step-up MFA")
    public RecoveryCodesResponse regenerateRecoveryCodes(
            @AuthenticationPrincipal AuthenticatedActor actor,
            HttpServletRequest request,
            HttpServletResponse response) {
        return mfaService.regenerateRecoveryCodes(actor, request, response);
    }

    private static ResolvedRequestBoundary requireBoundary(HttpServletRequest request) {
        ResolvedRequestBoundary boundary =
                (ResolvedRequestBoundary) request.getAttribute(IdentityAuthFilter.REQUEST_BOUNDARY_ATTR);
        if (boundary == null) {
            throw new IllegalStateException("IdentityAuthFilter boundary attribute missing");
        }
        return boundary;
    }
}
