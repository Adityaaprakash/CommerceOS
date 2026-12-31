import type { TenantDomainResponse } from "@commerceos/api-client";

const DNS_LABEL_PATTERN = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/;
const IPV4_PATTERN = /^\d{1,3}(?:\.\d{1,3}){3}$/;
const NUMERIC_ONLY_PATTERN = /^[0-9]+$/;
const BLOCKED_SUFFIXES = [
  "localhost",
  "localdomain",
  "internal",
  "home.arpa",
  "invalid",
  "arpa",
] as const;

export interface HostnamePreviewResult {
  readonly valid: boolean;
  readonly normalized: string;
  readonly error: string | null;
}

/**
 * Lightweight client-side custom-domain preview matching backend normalization rules for fast UX
 * feedback. The backend (`HostnameNormalizer` + `CustomDomainPolicy`) remains the sole authority.
 */
export function previewCustomHostname(rawInput: string): HostnamePreviewResult {
  const trimmed = rawInput.trim();
  if (!trimmed) {
    return { valid: false, normalized: "", error: null };
  }
  if (
    trimmed.includes("://") ||
    trimmed.includes("/") ||
    trimmed.includes("\\") ||
    trimmed.includes("?") ||
    trimmed.includes("#") ||
    trimmed.includes("@") ||
    trimmed.includes("*") ||
    trimmed.includes(":") ||
    /\s/.test(trimmed)
  ) {
    return {
      valid: false,
      normalized: "",
      error:
        "Enter a hostname only (no https://, paths, ports, wildcards, or spaces), for example shop.yourbrand.com.",
    };
  }
  let candidate = trimmed.toLowerCase();
  if (candidate.endsWith(".")) {
    if (candidate.length === 1 || candidate.endsWith("..")) {
      return { valid: false, normalized: "", error: "Malformed trailing dot in hostname." };
    }
    candidate = candidate.slice(0, -1);
  }
  if (candidate.length < 3 || candidate.length > 253) {
    return {
      valid: false,
      normalized: "",
      error: "Hostname must be between 3 and 253 characters.",
    };
  }
  if (candidate.includes("..")) {
    return { valid: false, normalized: "", error: "Hostname cannot contain empty DNS labels." };
  }
  if (IPV4_PATTERN.test(candidate)) {
    return { valid: false, normalized: "", error: "IP addresses cannot be registered as domains." };
  }
  const labels = candidate.split(".");
  if (labels.length < 2) {
    return {
      valid: false,
      normalized: "",
      error: "Include both a domain name and top-level domain (e.g. shop.yourbrand.com).",
    };
  }
  for (const label of labels) {
    if (!DNS_LABEL_PATTERN.test(label)) {
      return {
        valid: false,
        normalized: "",
        error: "Each label must use letters, numbers, or hyphens and cannot start/end with '-'.",
      };
    }
  }
  const tld = labels[labels.length - 1] ?? "";
  if (NUMERIC_ONLY_PATTERN.test(tld)) {
    return {
      valid: false,
      normalized: "",
      error: "Top-level domain must not be numeric.",
    };
  }
  for (const suffix of BLOCKED_SUFFIXES) {
    if (candidate === suffix || candidate.endsWith(`.${suffix}`)) {
      return {
        valid: false,
        normalized: "",
        error: "Reserved, loopback, or internal hostnames are not permitted.",
      };
    }
  }
  return { valid: true, normalized: candidate, error: null };
}

export interface DomainStageMeta {
  readonly id:
    | "PERMANENT_SUBDOMAIN"
    | "DISCONNECTED"
    | "CONNECTED"
    | "CERT_FAILED"
    | "CERT_REVOKED"
    | "CERT_PENDING"
    | "OWNERSHIP_PENDING";
  readonly label: string;
  readonly tone: "success" | "info" | "warning" | "danger" | "neutral";
  readonly description: string;
}

export function deriveDomainStage(domain: TenantDomainResponse): DomainStageMeta {
  if (domain.domainType === "SUBDOMAIN") {
    return {
      id: "PERMANENT_SUBDOMAIN",
      label:
        domain.tlsStatus === "ACTIVE" ? "Platform subdomain (TLS active)" : "Platform subdomain",
      tone: domain.tlsStatus === "ACTIVE" ? "success" : "info",
      description:
        "Permanently reserved for this workspace under ADR-012. Cannot be removed or reassigned via self-service.",
    };
  }
  if (domain.status === "DISCONNECTED") {
    return {
      id: "DISCONNECTED",
      label: "Disconnected",
      tone: "neutral",
      description:
        "Routing disabled and future certificate renewals blocked. Previously issued public CA certificates expire naturally unless revoked externally.",
    };
  }
  if (domain.status === "PENDING") {
    return {
      id: "OWNERSHIP_PENDING",
      label: "Ownership verification pending",
      tone: "warning",
      description:
        "Publish the DNS TXT record and verify ownership. DNS proof alone does not enable public routing.",
    };
  }
  if (domain.tlsStatus === "ACTIVE" && domain.routingEnabled) {
    return {
      id: "CONNECTED",
      label: "Connected",
      tone: "success",
      description: "Ownership verified, TLS certificate active, and public routing enabled.",
    };
  }
  if (domain.tlsStatus === "FAILED") {
    return {
      id: "CERT_FAILED",
      label: "Certificate failed",
      tone: "danger",
      description:
        "Ownership is verified, but TLS provisioning or renewal failed. Public custom-domain routing is disabled until TLS succeeds.",
    };
  }
  if (domain.tlsStatus === "REVOKED") {
    return {
      id: "CERT_REVOKED",
      label: "Certificate revoked",
      tone: "danger",
      description: "TLS certificate is revoked. Public custom-domain routing is disabled.",
    };
  }
  return {
    id: "CERT_PENDING",
    label:
      domain.tlsStatus === "PROVISIONING"
        ? "Ownership verified — certificate provisioning"
        : "Ownership verified — certificate pending",
    tone: "info",
    description:
      "Ownership is verified, but public routing stays disabled until trusted edge TLS becomes ACTIVE.",
  };
}

export function formatVerificationErrorCode(code: string | null | undefined): string {
  switch (code) {
    case "DNS_TXT_NOT_FOUND":
      return "DNS TXT record was not found yet. DNS propagation can take several minutes.";
    case "DNS_TXT_MISMATCH":
      return "DNS TXT record did not match the latest challenge token. Verify you copied the active generation token.";
    case "DNS_LOOKUP_TIMEOUT":
      return "DNS lookup timed out. Please retry shortly.";
    case "DNS_LOOKUP_UNAVAILABLE":
      return "DNS resolver was temporarily unavailable. Please retry shortly.";
    case "CHALLENGE_EXPIRED":
      return "Challenge token expired. Rotate the token and update your DNS TXT record.";
    default:
      return code ? `Verification reported ${code}.` : "";
  }
}

export async function copyTextSafely(value: string): Promise<boolean> {
  if (typeof navigator !== "undefined" && navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(value);
      return true;
    } catch {
      return false;
    }
  }
  return false;
}
