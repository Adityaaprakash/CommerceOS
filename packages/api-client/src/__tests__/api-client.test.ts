import { describe, expect, it } from "vitest";
import {
  CSRF_HEADER_NAME,
  createApiClientConfig,
  createCredentialedRequestInit,
  type LoginRequest,
} from "../index";

describe("@commerceos/api-client foundation", () => {
  it("normalizes trailing slashes in baseUrl", () => {
    const config = createApiClientConfig({ baseUrl: "https://example.test/api/v1///" });
    expect(config.baseUrl).toBe("https://example.test/api/v1");
  });

  it("builds credentialed mutation request with in-memory CSRF header and no-store cache", () => {
    const payload: LoginRequest = { email: "buyer@example.com", password: "StrongPassword!123" };
    const init = createCredentialedRequestInit({
      method: "POST",
      csrfToken: "csrf-token-value",
      body: payload,
    });
    expect(init.credentials).toBe("include");
    expect(init.cache).toBe("no-store");
    expect(init.headers).toEqual({
      "Content-Type": "application/json",
      [CSRF_HEADER_NAME]: "csrf-token-value",
    });
    expect(init.body).toBe(JSON.stringify(payload));
  });

  it("omits CSRF header on safe GET requests", () => {
    const init = createCredentialedRequestInit({
      method: "GET",
      csrfToken: "should-not-leak-on-get",
    });
    expect(init.credentials).toBe("include");
    expect(init.headers).toEqual({});
  });
});
