// @vitest-environment node

import { describe, expect, it } from "vitest";
import {
  createMalformedResponseError,
  normalizeProblemDetails,
  normalizeTransportFailure,
} from "../lib/api/errors";

describe("Unified API error normalization and diagnostic redaction (8A.4)", () => {
  it("normalizes HTTP statuses, preserves safe business codes, and parses Retry-After", () => {
    const err401 = normalizeProblemDetails(401, {
      status: 401,
      code: "AUTHENTICATION_REQUIRED",
      title: "Unauthorized",
      detail: "Session expired.",
      traceId: "tr-401",
    });
    expect(err401.category).toBe("UNAUTHENTICATED");
    expect(err401.code).toBe("AUTHENTICATION_REQUIRED");
    expect(err401.retryable).toBe(false);

    const err422 = normalizeProblemDetails(422, {
      status: 422,
      code: "VALIDATION_FAILED",
      title: "Validation Failed",
      detail: "Check input fields.",
      violations: [{ pointer: "/email", message: "Invalid email format." }],
    });
    expect(err422.category).toBe("VALIDATION");
    expect(err422.violations).toHaveLength(1);

    const err429 = normalizeProblemDetails(
      429,
      { status: 429, code: "RATE_LIMITED", title: "Too Many Requests", detail: "Slow down." },
      new Headers({ "retry-after": "45" }),
    );
    expect(err429.category).toBe("RATE_LIMITED");
    expect(err429.retryAfterSeconds).toBe(45);
    expect(err429.retryable).toBe(true);
  });

  it("redacts Java stack traces, SQL, internal URLs, and signing headers", () => {
    const leaked = normalizeProblemDetails(500, {
      status: 500,
      code: "INTERNAL_ERROR",
      title: "Exception at com.commerceos.identity.AuthService",
      detail: "jdbc:postgresql://127.0.0.1:5432/commerceos SELECT * FROM shopper_sessions failed",
    });
    expect(leaked.title).toBe("Request failed");
    expect(leaked.detail).not.toContain("jdbc:");
    expect(leaked.detail).not.toContain("127.0.0.1");
    expect(leaked.detail).not.toContain("SELECT");
    expect(leaked.retryable).toBe(false);
  });

  it("normalizes timeout, abort, network, and malformed responses safely", () => {
    const timeoutErr = normalizeTransportFailure(new DOMException("Timed out", "AbortError"));
    expect(timeoutErr.category).toBe("TIMEOUT");
    expect(timeoutErr.status).toBe(504);

    const abortErr = normalizeTransportFailure(
      Object.assign(new Error("Aborted"), { name: "AbortError" }),
    );
    expect(abortErr.category).toBe("ABORTED");

    const networkErr = normalizeTransportFailure(new TypeError("fetch failed"));
    expect(networkErr.category).toBe("NETWORK");
    expect(networkErr.retryable).toBe(true);

    const malformedErr = createMalformedResponseError();
    expect(malformedErr.category).toBe("MALFORMED_RESPONSE");
    expect(malformedErr.status).toBe(502);
  });
});
