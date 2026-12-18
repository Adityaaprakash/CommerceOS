import { domainToASCII } from "node:url";

export interface NormalizedHostPort {
  readonly host: string;
  readonly port: number | null;
}

const MAX_HOST_LENGTH = 253;
const MAX_LABEL_LENGTH = 63;
const DNS_LABEL_PATTERN = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/;
const IPV4_PATTERN = /^\d{1,3}(?:\.\d{1,3}){3}$/;
const DIGITS_ONLY_PATTERN = /^[0-9]+$/;
const UNSAFE_HOST_CHARS = ",/\\?#@*[]";

function rejectUnsafeCharacters(value: string): void {
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code <= 0x20 || code === 0x7f || UNSAFE_HOST_CHARS.includes(value[i]!)) {
      throw new Error("Malformed hostname.");
    }
  }
  if (value.includes("://") || value.includes("..")) {
    throw new Error("Malformed hostname.");
  }
}

function parsePort(portStr: string): number {
  if (portStr.length === 0 || portStr.length > 5 || !DIGITS_ONLY_PATTERN.test(portStr)) {
    throw new Error("Malformed hostname port.");
  }
  const parsed = Number.parseInt(portStr, 10);
  if (parsed < 1 || parsed > 65535) {
    throw new Error("Hostname port out of range.");
  }
  return parsed;
}

function toNormalizedAsciiHost(hostPart: string): string {
  if (hostPart.length === 0 || hostPart.startsWith(".") || hostPart.endsWith(".")) {
    throw new Error("Malformed hostname dots.");
  }
  const ascii = domainToASCII(hostPart).toLowerCase();
  if (!ascii || ascii.length < 3 || ascii.length > MAX_HOST_LENGTH) {
    throw new Error("Invalid internationalized or out-of-bounds hostname.");
  }
  return ascii;
}

function validateDnsHost(host: string): void {
  if (IPV4_PATTERN.test(host)) {
    throw new Error("IP literals are not valid domain hostnames.");
  }
  const labels = host.split(".");
  if (labels.length < 2) {
    throw new Error("Hostname must include a domain label and TLD.");
  }
  for (const label of labels) {
    if (label.length === 0 || label.length > MAX_LABEL_LENGTH || !DNS_LABEL_PATTERN.test(label)) {
      throw new Error("Invalid DNS label in hostname.");
    }
  }
  const tld = labels[labels.length - 1]!;
  if (DIGITS_ONLY_PATTERN.test(tld)) {
    throw new Error("Top-level domain label must not be numeric.");
  }
}

function parseInternal(rawInput: string, allowPort: boolean): NormalizedHostPort {
  if (typeof rawInput !== "string") {
    throw new Error("Hostname is required.");
  }
  const trimmed = rawInput.trim();
  if (!trimmed) {
    throw new Error("Hostname must not be blank.");
  }
  rejectUnsafeCharacters(trimmed);

  let hostPart = trimmed;
  let port: number | null = null;
  const colonIdx = trimmed.indexOf(":");
  if (colonIdx !== -1) {
    if (!allowPort || colonIdx !== trimmed.lastIndexOf(":")) {
      throw new Error("Invalid hostname or unexpected port.");
    }
    const portStr = trimmed.substring(colonIdx + 1);
    hostPart = trimmed.substring(0, colonIdx);
    port = parsePort(portStr);
  }

  const ascii = toNormalizedAsciiHost(hostPart);
  validateDnsHost(ascii);
  return { host: ascii, port };
}

/**
 * Normalizes a request Host / X-Forwarded-Host header strictly matching backend
 * `HostnameNormalizer.normalizeRequestHostHeader`.
 */
export function normalizeStorefrontHostHeader(rawHostHeader: string): NormalizedHostPort {
  return parseInternal(rawHostHeader, true);
}

/**
 * Normalizes a bare domain name without port, matching `HostnameNormalizer.normalizeDomainName`.
 */
export function normalizeStorefrontDomain(rawDomain: string): string {
  return parseInternal(rawDomain, false).host;
}
