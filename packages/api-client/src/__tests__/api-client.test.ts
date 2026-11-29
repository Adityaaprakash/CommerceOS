import { describe, expect, it } from "vitest";
import { createApiClientConfig } from "../index";

describe("@commerceos/api-client foundation", () => {
  it("normalizes trailing slashes in baseUrl", () => {
    const config = createApiClientConfig({ baseUrl: "https://example.test/api/v1///" });
    expect(config.baseUrl).toBe("https://example.test/api/v1");
  });
});
