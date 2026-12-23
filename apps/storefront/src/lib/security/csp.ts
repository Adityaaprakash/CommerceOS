export interface StorefrontCspOptions {
  readonly nonce: string;
  readonly isDev: boolean;
  readonly isHttps: boolean;
  readonly allowRazorpayCheckout?: boolean;
}

export interface StorefrontSecurityHeaderOptions extends StorefrontCspOptions {
  readonly isNoIndex?: boolean;
  readonly robotsTag?: string | null;
  readonly referrerPolicy?: "strict-origin-when-cross-origin" | "no-referrer";
}

const VALID_NONCE_RE = /^[A-Za-z0-9+/=_-]{16,128}$/;

export function generateCspNonce(): string {
  const bytes = new Uint8Array(16);
  globalThis.crypto.getRandomValues(bytes);
  if (typeof Buffer !== "undefined") {
    return Buffer.from(bytes).toString("base64");
  }
  let binary = "";
  for (const byte of bytes) {
    binary += String.fromCharCode(byte);
  }
  return btoa(binary);
}

export function buildStorefrontCsp(options: StorefrontCspOptions): string {
  if (!VALID_NONCE_RE.test(options.nonce)) {
    throw new Error("Invalid CSP nonce format.");
  }

  const scriptSources = ["'self'", `'nonce-${options.nonce}'`, "'strict-dynamic'"];
  if (options.allowRazorpayCheckout) {
    scriptSources.push("https://checkout.razorpay.com");
  }
  if (options.isDev) {
    scriptSources.push("'unsafe-eval'");
  }

  const styleSources = ["'self'", `'nonce-${options.nonce}'`];
  const imgSources = ["'self'", "blob:", "data:"];
  const connectSources = ["'self'"];
  const formActions = ["'self'"];
  const frameSources: string[] = [];

  if (options.allowRazorpayCheckout) {
    imgSources.push("https://cdn.razorpay.com", "https://checkout.razorpay.com");
    connectSources.push(
      "https://api.razorpay.com",
      "https://lumberjack.razorpay.com",
      "https://checkout.razorpay.com",
    );
    frameSources.push("'self'", "https://api.razorpay.com", "https://checkout.razorpay.com");
    formActions.push("https://api.razorpay.com");
  }

  const directives = [
    "default-src 'self'",
    `script-src ${scriptSources.join(" ")}`,
    `style-src ${styleSources.join(" ")}`,
    `img-src ${imgSources.join(" ")}`,
    "media-src 'self'",
    "font-src 'self'",
    `connect-src ${connectSources.join(" ")}`,
    ...(frameSources.length > 0 ? [`frame-src ${frameSources.join(" ")}`] : []),
    "object-src 'none'",
    "base-uri 'self'",
    `form-action ${formActions.join(" ")}`,
    "frame-ancestors 'none'",
  ];

  if (!options.isDev && options.isHttps) {
    directives.push("upgrade-insecure-requests");
  }

  return directives.join("; ");
}

export function applyStorefrontPageSecurityHeaders(
  headers: Headers,
  options: StorefrontSecurityHeaderOptions,
): string {
  const csp = buildStorefrontCsp(options);
  headers.set("Content-Security-Policy", csp);
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set("Referrer-Policy", options.referrerPolicy ?? "strict-origin-when-cross-origin");
  headers.set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=(), usb=()");
  headers.set("X-Frame-Options", "DENY");
  headers.set("Cross-Origin-Resource-Policy", "same-origin");
  headers.set("Cache-Control", "no-store, private, max-age=0");
  headers.set("Pragma", "no-cache");
  headers.set("Vary", "Host, Cookie");

  if (options.isHttps) {
    headers.set("Cross-Origin-Opener-Policy", "same-origin");
  }

  if (!options.isDev && options.isHttps) {
    headers.set("Strict-Transport-Security", "max-age=31536000; includeSubDomains");
  }

  if (typeof options.robotsTag === "string" && options.robotsTag.trim().length > 0) {
    headers.set("X-Robots-Tag", options.robotsTag.trim());
  } else if (options.isNoIndex) {
    headers.set("X-Robots-Tag", "noindex, nofollow");
  }

  return csp;
}

export function isHttpsRequest(headers: Headers, requestProtocol?: string): boolean {
  const forwardedProto = headers.get("x-forwarded-proto")?.split(",")[0]?.trim().toLowerCase();
  if (forwardedProto === "https") {
    return true;
  }
  if (forwardedProto === "http") {
    return false;
  }
  return requestProtocol === "https:";
}

export interface PageStyleDelivery {
  readonly cspNonce: string | undefined;
  readonly themeStylesheetHref: string | undefined;
}

/**
 * Deliver per-tenant CSS custom properties via a same-origin `'self'` stylesheet
 * (`/storefront-theme.css`) at runtime so strict `style-src 'self' 'nonce-...'` holds
 * cleanly across initial SSR loads and Next.js RSC soft navigations without inline style
 * violations when per-request nonces rotate.
 */
export function extractRequestCspNonce(requestHeaders?: Headers): string | undefined {
  if (!requestHeaders) {
    return undefined;
  }
  const candidate =
    requestHeaders.get("x-nonce")?.trim() ?? requestHeaders.get("x-csp-nonce")?.trim();
  if (candidate && VALID_NONCE_RE.test(candidate)) {
    return candidate;
  }
  return undefined;
}

export function resolvePageStyleDelivery(_requestHeaders?: Headers): PageStyleDelivery {
  return {
    cspNonce: undefined,
    themeStylesheetHref: "/storefront-theme.css",
  };
}
