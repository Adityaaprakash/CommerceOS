import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantPageDetailResponse,
  MerchantPageListResponse,
  MerchantThemeMediaListResponse,
  MerchantThemeStateResponse,
  MerchantWorkspaceSummary,
  StorefrontPageHistoryResponse,
  StorefrontPublishResultResponse,
  StorefrontThemeHistoryResponse,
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

function makeThemeState(hasDraft: boolean, pubVer = 1): MerchantThemeStateResponse {
  return {
    tenantId: "tenant-kitroom",
    published: {
      id: "theme-pub-1",
      revision: pubVer,
      status: "PUBLISHED",
      presetCode: "EDITORIAL_DEFAULT",
      schemaVersion: 1,
      settings: {
        brandName: pubVer >= 2 ? "Kitroom Live V2" : "Kitroom Athletic",
        accentColor: pubVer >= 2 ? "#1E3A8A" : "#0F4C5C",
        onAccentColor: "#FFFFFF",
        fontPreset: "GEIST",
        layoutPreset: "EDITORIAL",
        navigation: [{ label: "Catalog", href: "/products" }],
        footer: { tagline: "Built for performance", showPolicyLinks: true },
      },
      version: pubVer,
      publishedAt: "2026-12-20T09:00:00Z",
      createdAt: "2026-12-20T09:00:00Z",
      updatedAt: "2026-12-20T09:00:00Z",
    },
    draft: hasDraft
      ? {
          id: "theme-draft-2",
          revision: 2,
          status: "DRAFT",
          presetCode: "WARM_CRAFT",
          schemaVersion: 1,
          settings: {
            brandName: "Kitroom Draft V2",
            accentColor: "#1E3A8A",
            onAccentColor: "#FFFFFF",
            fontPreset: "INTER",
            layoutPreset: "SHOWCASE",
            navigation: [{ label: "Shop", href: "/products" }],
            footer: { tagline: "Draft tagline", showPolicyLinks: true },
          },
          version: 3,
          createdAt: "2026-12-29T09:00:00Z",
          updatedAt: "2026-12-30T09:00:00Z",
        }
      : undefined,
    hasUnpublishedChanges: hasDraft,
    resolvedAccentInkHex: "#0F4C5C",
    contrastChecks: [],
    allowedPresetCodes: ["EDITORIAL_DEFAULT", "WARM_CRAFT"],
    allowedFontPresets: ["GEIST", "INTER"],
    allowedLayoutPresets: ["EDITORIAL", "SHOWCASE"],
  };
}

function makeThemeHistory(pubVer: number): StorefrontThemeHistoryResponse {
  return {
    tenantId: "tenant-kitroom",
    items: [
      {
        id: pubVer >= 2 ? "theme-draft-2" : "theme-pub-1",
        revision: pubVer >= 2 ? 2 : 1,
        status: "PUBLISHED",
        presetCode: pubVer >= 2 ? "WARM_CRAFT" : "EDITORIAL_DEFAULT",
        schemaVersion: 1,
        settings: {
          brandName: pubVer >= 2 ? "Kitroom Live V2" : "Kitroom Athletic",
          accentColor: "#1E3A8A",
          onAccentColor: "#FFFFFF",
          fontPreset: "INTER",
          layoutPreset: "SHOWCASE",
          navigation: [],
          footer: { tagline: "Live", showPolicyLinks: true },
        },
        version: pubVer,
        publishedAt: "2026-12-30T09:10:00Z",
        createdAt: "2026-12-30T09:00:00Z",
        updatedAt: "2026-12-30T09:10:00Z",
      },
      ...(pubVer >= 2
        ? [
            {
              id: "theme-arch-1",
              revision: 1,
              status: "ARCHIVED" as const,
              presetCode: "EDITORIAL_DEFAULT",
              schemaVersion: 1,
              settings: {
                brandName: "Kitroom Athletic",
                accentColor: "#0F4C5C",
                onAccentColor: "#FFFFFF",
                fontPreset: "GEIST",
                layoutPreset: "EDITORIAL",
                navigation: [],
                footer: { tagline: "Old", showPolicyLinks: true },
              },
              version: 1,
              publishedAt: "2026-12-20T09:00:00Z",
              createdAt: "2026-12-20T09:00:00Z",
              updatedAt: "2026-12-30T09:10:00Z",
            },
          ]
        : []),
    ],
  };
}

function renderWithRouter(apiClient: MerchantApiClient, initialEntry: string) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AppProviders apiClient={apiClient} queryClient={queryClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe("Phase 10B.5 — Theme & Page Publishing, Step-Up MFA, and Immutable Rollback", () => {
  it("publishes theme draft via ConfirmDialog with If-Match, handles dirty disable, and rolls back archived revision", async () => {
    let pubVer = 1;
    let hasDraft = true;
    let firstPublish = true;
    const publishCalls: Array<{ path: string; ifMatch: unknown; body: unknown }> = [];

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_KITROOM] })),
      request: vi.fn(
        async (
          path: string,
          options?: { method?: string; ifMatchVersion?: number; body?: unknown },
        ) => {
          if (path === "/merchant/storefront/theme") return makeThemeState(hasDraft, pubVer);
          if (path === "/merchant/storefront/theme/media") {
            return { items: [] } satisfies MerchantThemeMediaListResponse;
          }
          if (path === "/merchant/storefront/theme/revisions") return makeThemeHistory(pubVer);
          if (path === "/merchant/storefront/theme/publish") {
            publishCalls.push({ path, ifMatch: options?.ifMatchVersion, body: options?.body });
            if (firstPublish) {
              firstPublish = false;
              throw new MerchantApiError({
                kind: "PRECONDITION_FAILED",
                status: 412,
                code: "PRECONDITION_FAILED",
                title: "Conflict",
                detail: "Theme draft changed.",
              });
            }
            hasDraft = false;
            pubVer = 2;
            return {
              tenantId: "tenant-kitroom",
              target: "THEME",
              publishedRevisionId: "theme-draft-2",
              archivedPreviousId: "theme-arch-1",
              revisionOrVersion: 2,
              invalidationSeq: 4,
              storefrontPublished: true,
            } satisfies StorefrontPublishResultResponse;
          }
          if (path === "/merchant/storefront/theme/rollback") {
            publishCalls.push({ path, ifMatch: options?.ifMatchVersion, body: options?.body });
            pubVer = 3;
            return {
              tenantId: "tenant-kitroom",
              target: "THEME",
              publishedRevisionId: "theme-restored-3",
              archivedPreviousId: "theme-draft-2",
              revisionOrVersion: 3,
              invalidationSeq: 5,
              storefrontPublished: true,
            } satisfies StorefrontPublishResultResponse;
          }
          throw new Error(`Unexpected path: ${path}`);
        },
      ) as unknown as MerchantApiClient["request"],
    });

    renderWithRouter(apiClient, "/storefront/theme");

    const publishBtn = await screen.findByRole("button", { name: /publish draft/i });
    expect(publishBtn).toBeEnabled();

    // Dirty edit disables publish button until saved or discarded
    const brandInput = screen.getByLabelText(/^brand name/i);
    fireEvent.change(brandInput, { target: { value: "Dirty Unsaved Brand" } });
    expect(publishBtn).toBeDisabled();
    fireEvent.change(brandInput, { target: { value: "Kitroom Draft V2" } });
    expect(publishBtn).toBeEnabled();

    // First publish returns 412 conflict warning
    fireEvent.click(publishBtn);
    const dlg1 = await screen.findByRole("dialog");
    fireEvent.click(within(dlg1).getByRole("button", { name: /publish theme/i }));
    expect(await screen.findByText(/theme changed before publish/i)).toBeInTheDocument();

    // Second publish succeeds and refetches authoritative state + archived history row
    fireEvent.click(screen.getByRole("button", { name: /publish draft/i }));
    const dlg2 = await screen.findByRole("dialog");
    fireEvent.click(within(dlg2).getByRole("button", { name: /publish theme/i }));
    expect(await screen.findByText(/published theme revision 2/i)).toBeInTheDocument();

    // Roll back archived Rev 1
    const restoreBtn = await screen.findByRole("button", { name: /restore rev 1/i });
    fireEvent.click(restoreBtn);
    const rbDlg = await screen.findByRole("dialog");
    fireEvent.click(within(rbDlg).getByRole("button", { name: /restore revision/i }));
    expect(
      await screen.findByText(/restored rev 1.*as new immutable revision 3/i),
    ).toBeInTheDocument();

    await waitFor(() => {
      expect(publishCalls[0]).toMatchObject({
        path: "/merchant/storefront/theme/publish",
        ifMatch: 3,
      });
      expect(publishCalls[2]).toMatchObject({
        path: "/merchant/storefront/theme/rollback",
        ifMatch: 2,
        body: { targetThemeId: "theme-arch-1" },
      });
    });
  });

  it("publishes page draft and restores archived page revision via ConfirmDialog", async () => {
    let hasDraft = true;
    let pubVer = 1;
    const calls: Array<{ path: string; ifMatch: unknown; body: unknown }> = [];

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_KITROOM] })),
      request: vi.fn(
        async (
          path: string,
          options?: { method?: string; ifMatchVersion?: number; body?: unknown },
        ) => {
          if (path === "/merchant/storefront/pages") {
            return {
              tenantId: "tenant-kitroom",
              items: [
                {
                  slug: "about",
                  title: "About",
                  effectiveStatus: hasDraft ? "DRAFT" : "PUBLISHED",
                  hasPublished: true,
                  hasDraft,
                  hasUnpublishedChanges: hasDraft,
                  slugLocked: true,
                  draftVersion: hasDraft ? 2 : 0,
                  updatedAt: "2026-12-30T09:00:00Z",
                },
              ],
              allowedSectionTypes: ["HERO"],
              reservedSlugs: ["home"],
            } satisfies MerchantPageListResponse;
          }
          if (path === "/merchant/storefront/pages/about") {
            return {
              tenantId: "tenant-kitroom",
              slug: "about",
              slugLocked: true,
              hasUnpublishedChanges: hasDraft,
              published: {
                id: pubVer >= 2 ? "about-v2" : "about-v1",
                slug: "about",
                title: pubVer >= 2 ? "About V2" : "About V1",
                seo: { title: "About", description: "Desc" },
                bodyText: "Store info.",
                status: "PUBLISHED",
                version: pubVer,
                publishedAt: "2026-12-30T09:00:00Z",
                createdAt: "2026-12-20T09:00:00Z",
                updatedAt: "2026-12-30T09:00:00Z",
                sections: [],
              },
              draft: hasDraft
                ? {
                    id: "about-draft-2",
                    slug: "about",
                    title: "About Draft V2",
                    seo: { title: "About", description: "Desc" },
                    bodyText: "Updated store info.",
                    status: "DRAFT",
                    version: 2,
                    createdAt: "2026-12-29T09:00:00Z",
                    updatedAt: "2026-12-30T09:00:00Z",
                    sections: [],
                  }
                : undefined,
              allowedSectionTypes: ["HERO"],
              reservedSlugs: ["home"],
            } satisfies MerchantPageDetailResponse;
          }
          if (path === "/merchant/storefront/pages/about/revisions") {
            return {
              tenantId: "tenant-kitroom",
              slug: "about",
              items: [
                {
                  id: "about-v2",
                  slug: "about",
                  title: "About V2",
                  seo: {},
                  status: pubVer >= 2 ? "PUBLISHED" : "DRAFT",
                  version: pubVer,
                  createdAt: "2026-12-30T09:00:00Z",
                  updatedAt: "2026-12-30T09:00:00Z",
                  sections: [],
                },
                ...(pubVer >= 2
                  ? [
                      {
                        id: "about-arch-1",
                        slug: "about",
                        title: "About V1",
                        seo: {},
                        status: "ARCHIVED" as const,
                        version: 1,
                        createdAt: "2026-12-20T09:00:00Z",
                        updatedAt: "2026-12-30T09:00:00Z",
                        sections: [],
                      },
                    ]
                  : []),
              ],
            } satisfies StorefrontPageHistoryResponse;
          }
          if (path === "/merchant/storefront/pages/about/publish") {
            calls.push({ path, ifMatch: options?.ifMatchVersion, body: options?.body });
            hasDraft = false;
            pubVer = 2;
            return {
              tenantId: "tenant-kitroom",
              target: "PAGE",
              pageSlug: "about",
              publishedRevisionId: "about-v2",
              revisionOrVersion: 2,
              invalidationSeq: 3,
              storefrontPublished: true,
            } satisfies StorefrontPublishResultResponse;
          }
          if (path === "/merchant/storefront/pages/about/rollback") {
            calls.push({ path, ifMatch: options?.ifMatchVersion, body: options?.body });
            pubVer = 3;
            return {
              tenantId: "tenant-kitroom",
              target: "PAGE",
              pageSlug: "about",
              publishedRevisionId: "about-v3",
              revisionOrVersion: 3,
              invalidationSeq: 4,
              storefrontPublished: true,
            } satisfies StorefrontPublishResultResponse;
          }
          throw new Error(`Unexpected path: ${path}`);
        },
      ) as unknown as MerchantApiClient["request"],
    });

    renderWithRouter(apiClient, "/storefront/pages");

    fireEvent.click(await screen.findByRole("button", { name: /publish draft/i }));
    const dlg = await screen.findByRole("dialog");
    fireEvent.click(within(dlg).getByRole("button", { name: /publish page/i }));
    expect(await screen.findByText(/published \/about \(v2\)/i)).toBeInTheDocument();

    fireEvent.click(await screen.findByRole("button", { name: /restore v1 · about v1/i }));
    const rbDlg = await screen.findByRole("dialog");
    fireEvent.click(within(rbDlg).getByRole("button", { name: /restore revision/i }));
    expect(await screen.findByText(/restored v1 · about v1.*v3/i)).toBeInTheDocument();

    expect(calls[0]).toMatchObject({
      path: "/merchant/storefront/pages/about/publish",
      ifMatch: 2,
    });
    expect(calls[1]).toMatchObject({
      path: "/merchant/storefront/pages/about/rollback",
      ifMatch: 2,
      body: { targetPageId: "about-arch-1" },
    });
  });
});
