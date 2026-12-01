package com.commerceos.tenancy.api.web;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.tenancy.application.MembershipModels.AcceptInvitationResult;
import com.commerceos.tenancy.application.MembershipModels.CreateInvitationResult;
import com.commerceos.tenancy.application.MembershipModels.StaffInvitationSummary;
import com.commerceos.tenancy.application.MembershipModels.StaffMemberSummary;
import com.commerceos.tenancy.application.StaffAdministrationService;
import com.commerceos.tenancy.application.StaffDtos.AcceptStaffInvitationRequest;
import com.commerceos.tenancy.application.StaffDtos.CreateStaffInvitationRequest;
import com.commerceos.tenancy.application.StaffDtos.StaffInvitationListResponse;
import com.commerceos.tenancy.application.StaffDtos.StaffListResponse;
import com.commerceos.tenancy.application.StaffDtos.UpdateStaffRoleRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-scoped merchant staff administration and invitation workflow endpoints under
 * {@code /api/v1/merchant/staff}. All workspace operations require {@code X-Tenant-Id}
 * except self-service {@code POST /invitations/accept}.
 */
@RestController
@RequestMapping("/api/v1/merchant/staff")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Staff", description = "Workspace membership, RBAC roles, extra grants, and staff invitations")
public class MerchantStaffController {

    private final StaffAdministrationService staffService;

    public MerchantStaffController(StaffAdministrationService staffService) {
        this.staffService = Objects.requireNonNull(staffService, "staffService must not be null");
    }

    @GetMapping
    @Operation(summary = "List staff memberships in the selected workspace")
    public ResponseEntity<StaffListResponse> listStaff(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = assertMatchingBoundTenant(tenantId);
        StaffListResponse response = new StaffListResponse(staffService.listStaff(actor, activeTenantId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PatchMapping("/{membershipId}")
    @Operation(summary = "Update a staff member's fixed role and optional extra permissions (OWNER step-up MFA)")
    public ResponseEntity<StaffMemberSummary> updateMemberRole(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID membershipId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateStaffRoleRequest request) {
        UUID activeTenantId = assertMatchingBoundTenant(tenantId);
        long expectedVersion = parseRequiredVersion(ifMatch);
        StaffMemberSummary updated = staffService.updateMemberRoleAndPermissions(
                actor, activeTenantId, membershipId, request.systemRole(), request.extraPermissions(), expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }

    @DeleteMapping("/{membershipId}")
    @Operation(summary = "Revoke an active staff membership with race-safe last-owner protection")
    public ResponseEntity<StaffMemberSummary> revokeMember(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID membershipId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = false)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = assertMatchingBoundTenant(tenantId);
        Long expectedVersion = parseOptionalVersion(ifMatch);
        StaffMemberSummary revoked = staffService.revokeMember(actor, activeTenantId, membershipId, expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(revoked.version()))
                .body(revoked);
    }

    @GetMapping("/invitations")
    @Operation(summary = "List workspace staff invitations (masked emails, zero raw tokens)")
    public ResponseEntity<StaffInvitationListResponse> listInvitations(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = assertMatchingBoundTenant(tenantId);
        StaffInvitationListResponse response =
                new StaffInvitationListResponse(staffService.listInvitations(actor, activeTenantId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/invitations")
    @Operation(summary = "Create an expiring single-use staff invitation (OWNER step-up MFA)")
    public ResponseEntity<CreateInvitationResult> createInvitation(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateStaffInvitationRequest request) {
        UUID activeTenantId = assertMatchingBoundTenant(tenantId);
        CreateInvitationResult created = staffService.createInvitation(
                actor, activeTenantId, request.email(), request.systemRole(), request.extraPermissions());
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @DeleteMapping("/invitations/{invitationId}")
    @Operation(summary = "Revoke a pending workspace staff invitation (OWNER step-up MFA)")
    public ResponseEntity<StaffInvitationSummary> revokeInvitation(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID invitationId) {
        UUID activeTenantId = assertMatchingBoundTenant(tenantId);
        StaffInvitationSummary revoked = staffService.revokeInvitation(actor, activeTenantId, invitationId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(revoked);
    }

    @PostMapping("/invitations/accept")
    @Operation(summary = "Accept a single-use staff invitation as the matching verified merchant user")
    public ResponseEntity<AcceptInvitationResult> acceptInvitation(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = false)
                    @RequestHeader(value = "X-Tenant-Id", required = false)
                    UUID optionalTenantId,
            @Valid @RequestBody AcceptStaffInvitationRequest request) {
        AcceptInvitationResult result = staffService.acceptInvitation(actor, request.token(), optionalTenantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    private static UUID assertMatchingBoundTenant(UUID headerTenantId) {
        UUID boundTenantId = TenantContextHolder.requireCurrentTenantId();
        if (!boundTenantId.equals(headerTenantId)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TENANT_SELECTION, "Bound workspace tenant does not match X-Tenant-Id.");
        }
        return boundTenantId;
    }

    private static long parseRequiredVersion(String rawHeader) {
        Long parsed = parseOptionalVersion(rawHeader);
        if (parsed == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "If-Match header containing the current ETag version is required.");
        }
        return parsed;
    }

    private static Long parseOptionalVersion(String rawHeader) {
        if (rawHeader == null) {
            return null;
        }
        String trimmed = rawHeader.trim();
        if (trimmed.isEmpty() || "*".equals(trimmed)) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "If-Match header must specify a concrete numeric ETag version.");
        }
        if (trimmed.contains(",")) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "Ambiguous or multiple If-Match headers are not supported.");
        }
        if (trimmed.startsWith("W/") || trimmed.startsWith("w/")) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Weak ETags are not permitted for mutation If-Match preconditions.");
        }
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        try {
            long version = Long.parseLong(trimmed);
            if (version < 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "If-Match version must be a positive integer.");
            }
            return version;
        } catch (NumberFormatException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "If-Match header is not a valid numeric ETag version.");
        }
    }
}
