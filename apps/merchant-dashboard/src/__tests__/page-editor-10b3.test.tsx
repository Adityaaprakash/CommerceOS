import { QueryClient } from "@tanstack/react-query";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  CreateDraftPageRequest,
  MerchantPageDetailResponse,
  MerchantPageListResponse,
  MerchantPageRevisionView,
  MerchantWorkspaceSummary,
  SavePageDraftRequest,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import type { MerchantApiClient } from "../lib/api/merchant-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const WS_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom Athletic",
  systemRole: "OWNER",
  effectivePermissions: ["THEME_PUBLISH", "STORE_SETTINGS_MANAGE"],
  extraPermissions: [],
  mfaMandatory: true,
};

const WS_LOOMCRAFT: MerchantWorkspaceSummary = {
  tenantId: "tenant-loomcraft",
  slug: "loomcraft",
  name: "Loomcraft Home",
  systemRole: "OWNER",
  effectivePermissions: ["THEME_PUBLISH", "STORE_SETTINGS_MANAGE"],
  extraPermissions: [],
  mfaMandatory: true,
};

const WS_CATALOG: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom Athletic",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const SECTION_TYPES = [
  "ANNOUNCEMENT",
  "FOOTER",
  "FEATURED_COLLECTIONS",
  "HERO",
  "NEW_ARRIVALS",
  "TRUST_POLICY_STRIP",
];
const RESERVED = ["home", "cart", "checkout", "products", "api"];

function makeHomeDetail(
  tenantId: string,
  title: string,
  draft?: MerchantPageRevisionView,
): MerchantPageDetailResponse {
  return {
    tenantId,
    slug: "home",
    slugLocked: true,
    hasUnpublishedChanges: Boolean(draft),
    published: {
      id: `pub-${tenantId}-home`,
      slug: "home",
      title,
      seo: { title, description: "Published home" },
      bodyText: "Welcome to our storefront.",
      status: "PUBLISHED",
      version: 1,
      publishedAt: "2026-12-20T09:00:00Z",
      createdAt: "2026-12-20T09:00:00Z",
      updatedAt: "2026-12-20T09:00:00Z",
      sections: [
        {
          id: `sec-0-${tenantId}`,
          type: "ANNOUNCEMENT",
          position: 0,
          schemaVersion: 1,
          props: { text: "Welcome banner", href: "/products" },
        },
        {
          id: `sec-1-${tenantId}`,
          type: "HERO",
          position: 1,
          schemaVersion: 1,
          props: { heading: title, subheading: "Sub", ctaLabel: "Browse", ctaHref: "/collections" },
        },
      ],
    },
    draft,
    allowedSectionTypes: SECTION_TYPES,
    reservedSlugs: RESERVED,
  };
}

function makeList(tenantId: string, homeTitle: string, hasDraft = false): MerchantPageListResponse {
  return {
    tenantId,
    items: [
      {
        slug: "home",
        title: homeTitle,
        effectiveStatus: hasDraft ? "DRAFT" : "PUBLISHED",
        hasPublished: true,
        hasDraft,
        hasUnpublishedChanges: hasDraft,
        slugLocked: true,
        draftVersion: hasDraft ? 1 : 0,
        updatedAt: "2026-12-30T07:00:00Z",
      },
    ],
    allowedSectionTypes: SECTION_TYPES,
    reservedSlugs: RESERVED,
  };
}

function renderPagesEditor(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={["/storefront/pages"]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe("Phase 10B.3 — Secure merchant storefront page draft editor", () => {
  it("loads existing published page with locked slug, reorders sections, blocks unsafe markup, saves draft, and discards edits", async () => {
    let detail = makeHomeDetail("tenant-kitroom", "Kitroom Home");
    const savedCalls: Array<{ ifMatch?: number; body?: SavePageDraftRequest }> = [];

    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_KITROOM] })),
      request: vi.fn(
        async (
          path: string,
          opts?: { method?: string; ifMatchVersion?: number; body?: SavePageDraftRequest },
        ) => {
          if (path === "/merchant/storefront/pages" && opts?.method === "GET") {
            return makeList(
              "tenant-kitroom",
              detail.draft?.title ?? "Kitroom Home",
              Boolean(detail.draft),
            );
          }
          if (path === "/merchant/storefront/pages/home" && opts?.method === "GET") {
            return detail;
          }
          if (path === "/merchant/storefront/pages/home/draft" && opts?.method === "PUT") {
            savedCalls.push({ ifMatch: opts.ifMatchVersion, body: opts.body });
            const nextDraft: MerchantPageRevisionView = {
              id: "draft-home-1",
              slug: "home",
              title: opts.body?.title ?? "",
              seo: opts.body?.seo,
              bodyText: opts.body?.bodyText,
              status: "DRAFT",
              version: 1,
              createdAt: "2026-12-30T07:05:00Z",
              updatedAt: "2026-12-30T07:05:00Z",
              sections: (opts.body?.sections ?? []).map((s, idx) => ({
                id: `dsec-${idx}`,
                type: s.type,
                position: idx,
                schemaVersion: s.schemaVersion ?? 1,
                props: s.props ?? {},
              })),
            };
            detail = makeHomeDetail("tenant-kitroom", "Kitroom Home", nextDraft);
            return nextDraft;
          }
          throw new Error(`Unexpected: ${opts?.method} ${path}`);
        },
      ) as unknown as MerchantApiClient["request"],
    });

    renderPagesEditor(client);

    const slugInput = (await screen.findByLabelText(/page slug/i)) as HTMLInputElement;
    expect(slugInput.value).toBe("home");
    expect(slugInput).toBeDisabled();
    expect(screen.queryByRole("button", { name: /^publish$/i })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /open preview/i })).not.toBeInTheDocument();

    // Unsafe script injection blocks Save draft
    const bodyInput = screen.getByLabelText(/page body text/i);
    fireEvent.change(bodyInput, { target: { value: "<script>alert(1)</script>" } });
    expect(await screen.findByText(/disallowed html, script, css/i)).toBeVisible();
    expect(screen.getByRole("button", { name: /save draft/i })).toBeDisabled();

    // Normal prose semicolons are allowed; reorder section 2 up and save draft with If-Match: 0
    fireEvent.change(bodyInput, {
      target: { value: "Local reference fixture; safe updated storefront story." },
    });
    expect(screen.queryByText(/disallowed html, script, css/i)).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /move section 2 up/i }));
    fireEvent.click(screen.getByRole("button", { name: /save draft/i }));

    await waitFor(() => expect(savedCalls).toHaveLength(1));
    expect(savedCalls[0]?.ifMatch).toBe(0);
    expect(savedCalls[0]?.body?.sections?.[0]?.type).toBe("HERO");
    expect(savedCalls[0]?.body?.sections?.[1]?.type).toBe("ANNOUNCEMENT");
    expect(await screen.findByText(/page draft saved/i)).toBeVisible();

    // Discard reverts unsaved edits via confirmation dialog
    fireEvent.change(screen.getByLabelText(/page title/i), { target: { value: "Temp Title" } });
    fireEvent.click(screen.getByRole("button", { name: /discard changes/i }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.click(within(dialog).getByRole("button", { name: /discard changes/i }));
    await waitFor(() => {
      expect((screen.getByLabelText(/page title/i) as HTMLInputElement).value).toBe("Kitroom Home");
    });
  });

  it("blocks reserved slugs on new page creation and creates valid custom draft page", async () => {
    const createCalls: CreateDraftPageRequest[] = [];
    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_KITROOM] })),
      request: vi.fn(
        async (path: string, opts?: { method?: string; body?: CreateDraftPageRequest }) => {
          if (path === "/merchant/storefront/pages" && opts?.method === "GET") {
            return makeList("tenant-kitroom", "Kitroom Home", false);
          }
          if (path === "/merchant/storefront/pages/home" && opts?.method === "GET") {
            return makeHomeDetail("tenant-kitroom", "Kitroom Home");
          }
          if (path === "/merchant/storefront/pages" && opts?.method === "POST") {
            createCalls.push(opts.body!);
            return {
              id: "draft-story",
              slug: opts.body!.slug,
              title: opts.body!.title,
              status: "DRAFT",
              version: 1,
              createdAt: "2026-12-30T07:10:00Z",
              updatedAt: "2026-12-30T07:10:00Z",
              sections: [],
            };
          }
          if (path === "/merchant/storefront/pages/our-story" && opts?.method === "GET") {
            return {
              tenantId: "tenant-kitroom",
              slug: "our-story",
              slugLocked: false,
              hasUnpublishedChanges: true,
              draft: {
                id: "draft-story",
                slug: "our-story",
                title: "Our Story",
                status: "DRAFT",
                version: 1,
                createdAt: "2026-12-30T07:10:00Z",
                updatedAt: "2026-12-30T07:10:00Z",
                sections: [],
              },
              allowedSectionTypes: SECTION_TYPES,
              reservedSlugs: RESERVED,
            };
          }
          throw new Error(`Unexpected: ${opts?.method} ${path}`);
        },
      ) as unknown as MerchantApiClient["request"],
    });

    renderPagesEditor(client);
    fireEvent.click(await screen.findByRole("button", { name: /new draft page/i }));

    fireEvent.change(screen.getByLabelText(/page slug/i), { target: { value: "checkout" } });
    fireEvent.change(screen.getByLabelText(/page title/i), { target: { value: "Bad Route" } });
    expect(await screen.findByText(/reserved for storefront system routes/i)).toBeVisible();
    expect(screen.getByRole("button", { name: /create draft page/i })).toBeDisabled();

    fireEvent.change(screen.getByLabelText(/page slug/i), { target: { value: "our-story" } });
    fireEvent.change(screen.getByLabelText(/page title/i), { target: { value: "Our Story" } });
    fireEvent.click(screen.getByRole("button", { name: /create draft page/i }));

    await waitFor(() => expect(createCalls).toHaveLength(1));
    expect(createCalls[0]?.slug).toBe("our-story");
    expect(await screen.findByText(/new draft page created privately/i)).toBeVisible();
  });

  it("handles 412 conflict reload banner, denies unauthorized roles, and isolates workspace switches", async () => {
    const clientConflict = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_KITROOM] })),
      request: vi.fn(async (path: string, opts?: { method?: string }) => {
        if (path === "/merchant/storefront/pages" && opts?.method === "GET") {
          return makeList("tenant-kitroom", "Kitroom Home", true);
        }
        if (path === "/merchant/storefront/pages/home" && opts?.method === "GET") {
          return makeHomeDetail("tenant-kitroom", "Kitroom Home", {
            id: "d1",
            slug: "home",
            title: "Kitroom Draft",
            status: "DRAFT",
            version: 1,
            createdAt: "2026-12-30T07:00:00Z",
            updatedAt: "2026-12-30T07:00:00Z",
            sections: [],
          });
        }
        if (path === "/merchant/storefront/pages/home/draft" && opts?.method === "PUT") {
          throw new MerchantApiError({
            kind: "PRECONDITION_FAILED",
            status: 412,
            code: "PRECONDITION_FAILED",
            title: "Conflict",
            detail: "Stale draft version.",
          });
        }
        throw new Error(`Unexpected: ${opts?.method} ${path}`);
      }) as unknown as MerchantApiClient["request"],
    });
    const first = renderPagesEditor(clientConflict);
    fireEvent.change(await screen.findByLabelText(/page title/i), { target: { value: "Stale" } });
    fireEvent.click(screen.getByRole("button", { name: /save draft/i }));
    expect(await screen.findByText(/page draft modified in another session/i)).toBeVisible();
    first.unmount();

    const deniedSpy = vi.fn();
    const clientDenied = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_CATALOG] })),
      request: deniedSpy as unknown as MerchantApiClient["request"],
    });
    const second = renderPagesEditor(clientDenied);
    expect(await screen.findByText(/permission required/i)).toBeVisible();
    expect(deniedSpy).not.toHaveBeenCalled();
    second.unmount();

    let switched = false;
    const clientSwitch = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_KITROOM, WS_LOOMCRAFT] })),
      request: vi.fn(async (path: string, opts?: { method?: string }) => {
        if (path === "/merchant/storefront/pages" && opts?.method === "GET") {
          return makeList(
            switched ? "tenant-loomcraft" : "tenant-kitroom",
            switched ? "Loomcraft Home" : "Kitroom Home",
          );
        }
        if (path === "/merchant/storefront/pages/home" && opts?.method === "GET") {
          return makeHomeDetail(
            switched ? "tenant-loomcraft" : "tenant-kitroom",
            switched ? "Loomcraft Home" : "Kitroom Home",
          );
        }
        throw new Error(`Unexpected: ${opts?.method} ${path}`);
      }) as unknown as MerchantApiClient["request"],
    });
    renderPagesEditor(clientSwitch);
    const chooser = await screen.findByRole("list", { name: /authorized merchant workspaces/i });
    fireEvent.click(within(chooser).getByRole("button", { name: /kitroom athletic/i }));
    expect(((await screen.findByLabelText(/page title/i)) as HTMLInputElement).value).toBe(
      "Kitroom Home",
    );

    switched = true;
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /kitroom athletic — switch workspace/i }));
    });
    const menu = await screen.findByRole("menu", { name: /authorized workspaces/i });
    await act(async () => {
      fireEvent.click(within(menu).getByRole("menuitemradio", { name: /loomcraft home/i }));
    });
    await waitFor(() => {
      expect((screen.getByLabelText(/page title/i) as HTMLInputElement).value).toBe(
        "Loomcraft Home",
      );
    });
  });
});
