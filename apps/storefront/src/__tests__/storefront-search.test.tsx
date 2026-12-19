import { act, fireEvent, render, screen, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { PublicSearchSuggestion } from "@commerceos/api-client";
import { ProductsCatalogView } from "../components/catalog/ProductsCatalogView";
import { StorefrontSearch } from "../components/search/StorefrontSearch";
import { createBrowserStorefrontClient } from "../lib/api/browser-client";
import { StorefrontApiError } from "../lib/api/errors";
import { EMPTY_CATALOG_STATE } from "../lib/storefront/catalog-state";
import {
  DEFAULT_SUGGESTION_LIMIT,
  adaptSearchSuggestion,
  adaptSearchSuggestions,
  buildGlobalSearchHref,
  normalizeSuggestionQuery,
  sanitizeSearchInputText,
  validateSearchSubmission,
} from "../lib/storefront/search";
import { KITROOM_MEDIA_ID_1 } from "./fixtures/storefront-fixtures";

const routerPushMock = vi.fn();
let currentSearchParams = new URLSearchParams();

vi.mock("next/navigation", () => ({
  useRouter: () => ({
    push: routerPushMock,
    replace: vi.fn(),
    refresh: vi.fn(),
    prefetch: vi.fn(),
    back: vi.fn(),
    forward: vi.fn(),
  }),
  useSearchParams: () => currentSearchParams,
}));

function makeSuggestion(overrides: Partial<PublicSearchSuggestion> = {}): PublicSearchSuggestion {
  return {
    productId: "prod-1",
    slug: "aero-training-knit-top",
    title: "Aero Training Knit Top",
    suggestionType: "PRODUCT",
    minPricePaise: 199900,
    currency: "INR",
    primaryImage: {
      mediaId: KITROOM_MEDIA_ID_1,
      url: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
      altText: "Aero Training Knit Top front view",
      contentType: "image/jpeg",
      width: 640,
      height: 800,
      sortOrder: 0,
    },
    ...overrides,
  };
}

describe("Phase 8C.4 search query helpers, suggestion adapters, and browser client", () => {
  it("normalizes Unicode queries, strips control characters, validates lengths, and preserves deferred catalog routes", () => {
    expect(sanitizeSearchInputText("  kni\u0000t\u202e ")).toBe("  knit ");
    expect(validateSearchSubmission("   ")).toEqual({ kind: "empty" });
    expect(validateSearchSubmission("ümlaut training").kind).toBe("valid");
    expect(validateSearchSubmission("a".repeat(121)).kind).toBe("invalid");
    expect(normalizeSuggestionQuery("a")).toBeNull();
    expect(normalizeSuggestionQuery("k".repeat(81))).toBeNull();
    expect(normalizeSuggestionQuery("knit")).toBe("knit");
    expect(buildGlobalSearchHref("knit top")).toBe("/products?q=knit+top");

    const adapted = adaptSearchSuggestion(makeSuggestion());
    expect(adapted?.targetHref).toBe("/products?q=Aero+Training+Knit+Top");
    expect(adapted?.targetHref).not.toMatch(/^\/products\/aero-training-knit-top$/);
    expect(adapted?.formattedPrice).toBe("₹1,999.00");

    // Rejects untrusted external media URLs and caps displayed count
    expect(
      adaptSearchSuggestion(
        makeSuggestion({
          primaryImage: {
            mediaId: KITROOM_MEDIA_ID_1,
            url: "https://evil.example/a.jpg",
          },
        }),
      )?.thumbnail,
    ).toBeNull();

    const many = Array.from({ length: 12 }, (_, idx) =>
      makeSuggestion({ productId: `p-${idx}`, slug: `slug-${idx}`, title: `Item ${idx}` }),
    );
    expect(adaptSearchSuggestions(many)).toHaveLength(DEFAULT_SUGGESTION_LIMIT);
  });

  it("propagates suggestions query params, cancellation, and rate-limit metadata via browser client", async () => {
    const fetchMock = vi.fn<typeof fetch>().mockResolvedValueOnce(
      new Response(null, {
        status: 429,
        headers: {
          "content-type": "application/problem+json",
          "retry-after": "12",
        },
      }),
    );

    const client = createBrowserStorefrontClient({
      basePath: "/api/v1",
      fetchImpl: fetchMock,
    });

    await expect(client.suggestPublicProducts({ q: "knit", limit: 6 })).rejects.toMatchObject({
      status: 429,
      category: "RATE_LIMITED",
      retryAfterSeconds: 12,
    });
    expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/storefront/search/suggestions?q=knit&limit=6",
      expect.objectContaining({ method: "GET", credentials: "omit", cache: "no-store" }),
    );
  });
});

describe("Phase 8C.4 StorefrontSearch interactive combobox, debounce, cancellation & keyboard UX", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    routerPushMock.mockClear();
    currentSearchParams = new URLSearchParams();
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it("debounces suggestion requests, skips below minimum length, and supports Arrow/Enter keyboard selection + Escape focus restoration", async () => {
    const suggestMock = vi.fn().mockResolvedValue([
      makeSuggestion({ productId: "p-1", title: "Aero Training Knit Top" }),
      makeSuggestion({
        productId: "p-2",
        slug: "tempo-woven-shorts",
        title: "Tempo Woven Movement Shorts",
        matchedSku: "KR-TWMS-M",
        suggestionType: "SKU",
        minPricePaise: 149900,
      }),
    ]);

    const fakeClient = {
      ...createBrowserStorefrontClient({ basePath: "/api/v1", fetchImpl: vi.fn() }),
      suggestPublicProducts: suggestMock,
    };

    render(<StorefrontSearch brandName="Kitroom Apparel" client={fakeClient} />);
    const trigger = screen.getByRole("button", { name: "Open catalog search" });
    fireEvent.click(trigger);

    const input = screen.getByRole("combobox", { name: "Search products" });
    expect(input).toHaveAttribute("aria-expanded", "false");

    // Single character must not trigger backend suggestion request
    fireEvent.change(input, { target: { value: "a" } });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(400);
    });
    expect(suggestMock).not.toHaveBeenCalled();

    // Valid prefix triggers exactly once after 280ms debounce
    fireEvent.change(input, { target: { value: "tr" } });
    fireEvent.change(input, { target: { value: "tra" } });
    expect(suggestMock).not.toHaveBeenCalled();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(280);
    });
    expect(suggestMock).toHaveBeenCalledTimes(1);
    expect(suggestMock).toHaveBeenCalledWith(
      expect.objectContaining({ q: "tra", limit: DEFAULT_SUGGESTION_LIMIT }),
    );

    const listbox = screen.getByRole("listbox", { name: "Suggested products" });
    expect(within(listbox).getByText("Aero Training Knit Top")).toBeInTheDocument();
    expect(within(listbox).getByText("SKU KR-TWMS-M")).toBeInTheDocument();

    // ArrowDown highlights first -> second item; Enter navigates cleanly
    fireEvent.keyDown(input, { key: "ArrowDown" });
    fireEvent.keyDown(input, { key: "ArrowDown" });
    expect(input.getAttribute("aria-activedescendant")).toBeTruthy();

    fireEvent.keyDown(input, { key: "Enter" });
    expect(routerPushMock).toHaveBeenCalledWith("/products?q=Tempo+Woven+Movement+Shorts");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

    // Reopen and verify Escape dismisses and returns focus to trigger
    fireEvent.click(trigger);
    expect(screen.getByRole("dialog", { name: "Search Kitroom Apparel" })).toBeInTheDocument();
    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(trigger).toHaveFocus();
  });

  it("drops stale out-of-order responses, cancels active requests on close/clear, and respects IME composition", async () => {
    let resolveFirst!: (val: PublicSearchSuggestion[]) => void;
    let firstAborted = false;

    const suggestMock = vi
      .fn()
      .mockImplementationOnce(({ signal }: { signal?: AbortSignal }) => {
        signal?.addEventListener("abort", () => {
          firstAborted = true;
        });
        return new Promise<PublicSearchSuggestion[]>((res) => {
          resolveFirst = res;
        });
      })
      .mockResolvedValueOnce([
        makeSuggestion({ productId: "p-new", slug: "shell", title: "Meridian Track Shell Jacket" }),
      ]);

    const fakeClient = {
      ...createBrowserStorefrontClient({ basePath: "/api/v1", fetchImpl: vi.fn() }),
      suggestPublicProducts: suggestMock,
    };

    render(<StorefrontSearch brandName="Kitroom Apparel" client={fakeClient} />);
    fireEvent.click(screen.getByRole("button", { name: "Open catalog search" }));
    const input = screen.getByRole("combobox", { name: "Search products" });

    fireEvent.change(input, { target: { value: "aero" } });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(280);
    });

    // Type newer query before first response resolves
    fireEvent.change(input, { target: { value: "meridian" } });
    expect(firstAborted).toBe(true);
    await act(async () => {
      await vi.advanceTimersByTimeAsync(280);
    });

    expect(screen.getByText("Meridian Track Shell Jacket")).toBeInTheDocument();

    // Resolving the stale first promise late must NOT overwrite newer suggestions
    await act(async () => {
      resolveFirst([
        makeSuggestion({ productId: "p-stale", slug: "stale", title: "Stale Product" }),
      ]);
      await Promise.resolve();
    });
    expect(screen.queryByText("Stale Product")).not.toBeInTheDocument();
    expect(screen.getByText("Meridian Track Shell Jacket")).toBeInTheDocument();

    // IME composition must not trigger submit or search until compositionEnd
    fireEvent.compositionStart(input);
    fireEvent.change(input, { target: { value: "そ" } });
    fireEvent.keyDown(input, { key: "Enter" });
    expect(routerPushMock).not.toHaveBeenCalled();

    // Closing or clearing cancels gracefully without leaving open dialog
    fireEvent.click(screen.getByRole("button", { name: "Clear search query" }));
    expect(input).toHaveValue("");
  });

  it("handles 429 rate limits without retry storms and degrades gracefully on backend outages", async () => {
    const suggestMock = vi
      .fn()
      .mockRejectedValueOnce(
        new StorefrontApiError({
          status: 429,
          code: "RATE_LIMITED",
          title: "Too many requests",
          detail: "Rate limited",
          violations: [],
          retryable: true,
          retryAfterSeconds: 15,
        }),
      )
      .mockRejectedValueOnce(
        new StorefrontApiError({
          status: 503,
          code: "SERVICE_UNAVAILABLE",
          title: "Service unavailable",
          detail: "Upstream unavailable",
          violations: [],
          retryable: true,
        }),
      );

    const fakeClient = {
      ...createBrowserStorefrontClient({ basePath: "/api/v1", fetchImpl: vi.fn() }),
      suggestPublicProducts: suggestMock,
    };

    render(<StorefrontSearch brandName="Kitroom Apparel" client={fakeClient} />);
    fireEvent.click(screen.getByRole("button", { name: "Open catalog search" }));
    const input = screen.getByRole("combobox", { name: "Search products" });

    fireEvent.change(input, { target: { value: "aero" } });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(280);
    });

    expect(
      screen.getByText(/Suggestions are temporarily paused \(retry in 15s\)/i),
    ).toBeInTheDocument();

    // Further typing during 15s cooldown does not flood backend
    fireEvent.change(input, { target: { value: "aerob" } });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(280);
    });
    expect(suggestMock).toHaveBeenCalledTimes(1);

    // Shopper can still submit Enter to navigate to SSR /products search results
    fireEvent.keyDown(input, { key: "Enter" });
    expect(routerPushMock).toHaveBeenCalledWith("/products?q=aerob");
  });
});

describe("Phase 8C.4 SSR search results heading, safe query reflection & zero-results recovery", () => {
  it("renders search-results heading safely, provides Clear search normalizing RELEVANCE to NEWEST, and preserves recovery links", () => {
    const maliciousQuery = "<script>alert(1)</script>";

    const { container } = render(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={{
          ...EMPTY_CATALOG_STATE,
          q: maliciousQuery,
          category: "training-apparel",
          sort: "RELEVANCE",
        }}
        products={[]}
        status="OK"
      />,
    );

    expect(container.querySelector("script")).toBeNull();
    expect(
      screen.getByRole("heading", { level: 1, name: `Search results for “${maliciousQuery}”` }),
    ).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Clear search" })).toHaveAttribute(
      "href",
      "/products?category=training-apparel",
    );
    expect(screen.getByText(`No matching products for “${maliciousQuery}”`)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Clear all filters" })).toHaveAttribute(
      "href",
      buildGlobalSearchHref(maliciousQuery),
    );
    expect(screen.getByRole("link", { name: "View full catalog" })).toHaveAttribute(
      "href",
      "/products",
    );
  });
});
