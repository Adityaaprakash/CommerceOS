import type {
  AcceptInvitationResult,
  CreateInvitationResult,
  CreateStaffInvitationRequest,
  StaffInvitationListResponse,
  StaffInvitationSummary,
  StaffListResponse,
  StaffMemberSummary,
  UpdateStaffRoleRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function listStaffMembers(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<StaffListResponse> {
  return apiClient.request<StaffListResponse>("/merchant/staff", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function updateStaffMemberRole(
  apiClient: MerchantApiClient,
  membershipId: string,
  ifMatchVersion: number,
  payload: UpdateStaffRoleRequest,
  signal?: AbortSignal,
): Promise<StaffMemberSummary> {
  return apiClient.request<StaffMemberSummary>(
    `/merchant/staff/${encodeURIComponent(membershipId)}`,
    {
      method: "PATCH",
      body: payload,
      ifMatchVersion,
      includeTenantHeader: true,
      signal,
    },
  );
}

export function revokeStaffMember(
  apiClient: MerchantApiClient,
  membershipId: string,
  ifMatchVersion: number,
  signal?: AbortSignal,
): Promise<StaffMemberSummary> {
  return apiClient.request<StaffMemberSummary>(
    `/merchant/staff/${encodeURIComponent(membershipId)}`,
    {
      method: "DELETE",
      ifMatchVersion,
      includeTenantHeader: true,
      signal,
    },
  );
}

export function listStaffInvitations(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<StaffInvitationListResponse> {
  return apiClient.request<StaffInvitationListResponse>("/merchant/staff/invitations", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function createStaffInvitation(
  apiClient: MerchantApiClient,
  payload: CreateStaffInvitationRequest,
  signal?: AbortSignal,
): Promise<CreateInvitationResult> {
  return apiClient.request<CreateInvitationResult>("/merchant/staff/invitations", {
    method: "POST",
    body: payload,
    includeTenantHeader: true,
    signal,
  });
}

export function revokeStaffInvitation(
  apiClient: MerchantApiClient,
  invitationId: string,
  signal?: AbortSignal,
): Promise<StaffInvitationSummary> {
  return apiClient.request<StaffInvitationSummary>(
    `/merchant/staff/invitations/${encodeURIComponent(invitationId)}`,
    {
      method: "DELETE",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function acceptStaffInvitation(
  apiClient: MerchantApiClient,
  token: string,
  signal?: AbortSignal,
): Promise<AcceptInvitationResult> {
  return apiClient.request<AcceptInvitationResult>("/merchant/staff/invitations/accept", {
    method: "POST",
    body: { token },
    includeTenantHeader: false,
    signal,
  });
}
