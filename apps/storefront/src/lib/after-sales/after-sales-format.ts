import type { BadgeTone } from "../orders/orders-format";

export function formatCancellationStatusBadge(status: string | undefined): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  switch (status) {
    case "AUTO_APPROVED":
    case "APPROVED":
      return { label: "Approved", tone: "info" };
    case "PENDING_REVIEW":
      return { label: "Pending merchant review", tone: "warning" };
    case "APPLIED":
      return { label: "Applied", tone: "success" };
    case "RECOVERY_REQUIRED":
      return { label: "Refund recovery pending", tone: "warning" };
    case "REJECTED":
      return { label: "Rejected", tone: "danger" };
    default:
      return { label: String(status ?? "Pending").replaceAll("_", " "), tone: "neutral" };
  }
}

export function formatReturnStatusBadge(status: string | undefined): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  switch (status) {
    case "REQUESTED":
      return { label: "Requested", tone: "info" };
    case "APPROVED":
      return { label: "Approved for return", tone: "info" };
    case "IN_TRANSIT":
      return { label: "In transit back", tone: "info" };
    case "RECEIVED":
      return { label: "Received at warehouse", tone: "info" };
    case "INSPECTED":
      return { label: "Inspected", tone: "info" };
    case "RESOLUTION_PENDING":
      return { label: "Resolution pending", tone: "warning" };
    case "RESOLVED":
      return { label: "Resolved", tone: "success" };
    case "WITHDRAWN":
      return { label: "Withdrawn", tone: "neutral" };
    case "REJECTED":
      return { label: "Rejected", tone: "danger" };
    default:
      return { label: String(status ?? "Pending").replaceAll("_", " "), tone: "neutral" };
  }
}

export function formatExchangeStatusBadge(status: string | undefined): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  switch (status) {
    case "PENDING":
      return { label: "Exchange pending", tone: "info" };
    case "RESERVED":
      return { label: "Replacement reserved", tone: "info" };
    case "CONFIRMED":
    case "FULFILLED":
    case "COMPLETED":
      return {
        label: status === "COMPLETED" ? "Completed" : "Replacement confirmed",
        tone: "success",
      };
    case "REFUND_FALLBACK":
      return { label: "Refund fallback", tone: "warning" };
    case "CANCELLED":
    case "ROLLED_BACK":
      return { label: "Rolled back", tone: "neutral" };
    default:
      return { label: String(status ?? "Pending").replaceAll("_", " "), tone: "neutral" };
  }
}

export function formatPrivacyStatusBadge(status: string | undefined): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  switch (status) {
    case "REQUESTED":
      return { label: "Requested", tone: "info" };
    case "VERIFIED":
      return { label: "Verified", tone: "info" };
    case "PROCESSING":
      return { label: "In progress", tone: "warning" };
    case "COMPLETED":
      return { label: "Completed", tone: "success" };
    case "REJECTED":
      return { label: "Rejected", tone: "danger" };
    default:
      return { label: String(status ?? "Pending").replaceAll("_", " "), tone: "neutral" };
  }
}

export function formatPrivacyTypeLabel(type: string | undefined): string {
  switch (type) {
    case "ACCESS":
      return "Data access";
    case "EXPORT":
      return "Data export";
    case "CORRECTION":
      return "Data correction";
    case "DELETE":
      return "Account erasure";
    default:
      return String(type ?? "Privacy request").replaceAll("_", " ");
  }
}

export function formatReturnReasonLabel(reason: string | undefined): string {
  switch (reason) {
    case "CHANGE_OF_MIND":
      return "Change of mind";
    case "DEFECTIVE":
      return "Defective item";
    case "DAMAGED":
      return "Damaged on delivery";
    case "INCORRECT_ITEM":
      return "Incorrect item received";
    case "OTHER":
      return "Other";
    default:
      return String(reason ?? "Other").replaceAll("_", " ");
  }
}

export const RETURN_REASON_OPTIONS = [
  { value: "DEFECTIVE", label: "Defective item" },
  { value: "DAMAGED", label: "Damaged on delivery" },
  { value: "INCORRECT_ITEM", label: "Incorrect item received" },
  { value: "CHANGE_OF_MIND", label: "Change of mind (non-customized items)" },
  { value: "OTHER", label: "Other" },
] as const;

export const RETURN_RESOLUTION_OPTIONS = [
  { value: "REFUND", label: "Refund" },
  { value: "EXCHANGE", label: "Equal-price exchange (when eligible)" },
] as const;

export const PRIVACY_TYPE_OPTIONS = [
  { value: "ACCESS", label: "Data access (view stored personal data)" },
  { value: "EXPORT", label: "Data export (download portable JSON)" },
  { value: "CORRECTION", label: "Data correction request" },
  { value: "DELETE", label: "Account erasure request (DPDP)" },
] as const;
