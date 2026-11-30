package com.commerceos.tenancy.application;

import com.commerceos.tenancy.application.MembershipModels.MerchantWorkspaceSummary;
import com.commerceos.tenancy.application.MembershipModels.StaffInvitationSummary;
import com.commerceos.tenancy.application.MembershipModels.StaffMemberSummary;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * HTTP request and response DTOs for merchant workspace discovery and staff administration APIs.
 */
public final class StaffDtos {

    private StaffDtos() {}

    @Schema(description = "Authorized workspaces available to the authenticated merchant user.")
    public record WorkspaceListResponse(List<MerchantWorkspaceSummary> workspaces) {}

    @Schema(description = "Staff memberships within the active merchant workspace.")
    public record StaffListResponse(List<StaffMemberSummary> members) {}

    @Schema(description = "Staff invitations within the active merchant workspace.")
    public record StaffInvitationListResponse(List<StaffInvitationSummary> invitations) {}

    @Schema(description = "Request to update a staff member's fixed role and optional explicit extra permissions.")
    public record UpdateStaffRoleRequest(
            @NotNull(message = "systemRole is required") SystemRole systemRole,

            @Size(max = 3, message = "At most 3 explicit extra permissions are supported")
            List<String> extraPermissions) {}

    @Schema(description = "Request to create a single-use, expiring staff invitation email.")
    public record CreateStaffInvitationRequest(
            @NotBlank(message = "email is required")
            @Email(message = "email must be a valid email address")
            @Size(max = 320, message = "email exceeds maximum length")
            String email,

            @NotNull(message = "systemRole is required") SystemRole systemRole,

            @Size(max = 3, message = "At most 3 explicit extra permissions are supported")
            List<String> extraPermissions) {}

    @Schema(description = "Request to accept an opaque single-use staff invitation token.")
    public record AcceptStaffInvitationRequest(
            @NotBlank(message = "token is required") @Size(max = 512, message = "token exceeds maximum length")
            String token) {}
}
