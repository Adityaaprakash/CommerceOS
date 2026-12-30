import { QueryClient } from "@tanstack/react-query";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantThemeMediaListResponse,
  MerchantThemeRevisionView,
  MerchantThemeStateResponse,
  MerchantWorkspaceSummary,
  SaveThemeDraftRequest,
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

const WS_CATALOG_ONLY: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom Athletic",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_WRITE", "CATALOG_READ"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeThemeState(overrides?: {
  tenantId?: string;
  brandName?: string;
  accentColor?: string;
  onAccentColor?: string;
  draft?: MerchantThemeRevisionView | null;
}): MerchantThemeStateResponse {
  const tenantId = overrides?.tenantId ?? "tenant-kitroom";
  const brandName = overrides?.brandName ?? "Kitroom Athletic";
  const accentColor = overrides?.accentColor ?? "#0F4C5C";
  const onAccentColor = overrides?.onAccentColor ?? "#FFFFFF";
  return {
    tenantId,
    published: {
      id: `pub-${tenantId}`,
      revision: 1,
      status: "PUBLISHED",
      presetCode: "EDITORIAL_DEFAULT",
      schemaVersion: 1,
      settings: {
        brandName,
        accentColor,
        onAccentColor,
        fontPreset: "GEIST",
        layoutPreset: "EDITORIAL",
        navigation: [{ label: "Catalog", href: "/products" }],
        footer: { tagline: "Built for performance", showPolicyLinks: true },
      },
      version: 1,
      publishedAt: "2026-12-20T09:00:00Z",
      createdAt: "2026-12-20T09:00:00Z",
      updatedAt: "2026-12-20T09:00:00Z",
    },
    draft: overrides?.draft ?? undefined,
    allowedPresetCodes: ["EDITORIAL_DEFAULT", "MINIMAL_GRID", "WARM_CRAFT"],
    allowedFontPresets: ["GEIST", "INTER", "SYSTEM"],
    allowedLayoutPresets: ["EDITORIAL", "COMPACT_GRID", "SHOWCASE"],
    hasUnpublishedChanges: Boolean(overrides?.draft),
    resolvedAccentInkHex: accentColor,
    contrastChecks: [],
  };
}

function makeDraftRevision(
  tenantId: string,
  version: number,
  body: SaveThemeDraftRequest,
): MerchantThemeRevisionView {
  return {
    id: `draft-${tenantId}`,
    revision: 2,
    status: "DRAFT",
    presetCode: body.presetCode,
    schemaVersion: 1,
    settings: body.settings,
    version,
    createdAt: "2026-12-30T07:00:00Z",
    updatedAt: `2026-12-30T07:0${version}:00Z`,
  };
}

const EMPTY_MEDIA: MerchantThemeMediaListResponse = { items: [] };

function renderThemeEditor(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={["/storefront/theme"]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe("Phase 10B.2 — Accessible merchant theme editor", () => {
  it("loads existing theme, updates local preview, blocks unsafe colors, saves draft with If-Match, and discards edits", async () => {
    let currentState = makeThemeState();
    const saveCalls: Array<{ ifMatch?: number; body?: SaveThemeDraftRequest }> = [];

    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_KITROOM] })),
      request: vi.fn(
        async (
          path: string,
          opts?: { method?: string; ifMatchVersion?: number; body?: SaveThemeDraftRequest },
        ) => {
          if (path === "/merchant/storefront/theme" && opts?.method === "GET") {
            return currentState;
          }
          if (path === "/merchant/storefront/theme/media") {
            return EMPTY_MEDIA;
          }
          if (path === "/merchant/storefront/theme/draft" && opts?.method === "PUT") {
            saveCalls.push({ ifMatch: opts.ifMatchVersion, body: opts.body });
            const draft = makeDraftRevision(
              "tenant-kitroom",
              (currentState.draft?.version ?? 0) + 1,
              opts.body!,
            );
            currentState = { ...currentState, draft };
            return draft;
          }
          throw new Error(`Unexpected request: ${opts?.method} ${path}`);
        },
      ) as unknown as MerchantApiClient["request"],
    });

    renderThemeEditor(client);

    const brandInput = (await screen.findByLabelText(/brand name/i)) as HTMLInputElement;
    expect(brandInput.value).toBe("Kitroom Athletic");
    expect(screen.getByText(/editor sample \(not phase 10b\.4 signed preview\)/i)).toBeVisible();
    expect(screen.queryByRole("button", { name: /^publish$/i })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /open preview/i })).not.toBeInTheDocument();

    const saveBtn = screen.getByRole("button", { name: /save draft/i });
    expect(saveBtn).toBeDisabled();

    // Unsafe yellow accent blocks save with actionable icon+text feedback
    const accentInput = screen.getByRole("textbox", { name: /^accent color/i });
    fireEvent.change(accentInput, { target: { value: "#FACC15" } });
    expect(await screen.findByText(/contrast fix required/i)).toBeVisible();
    expect(screen.getAllByText(/choose a darker accent/i).length).toBeGreaterThan(0);
    expect(saveBtn).toBeDisabled();

    // Safe high-contrast dark teal updates local preview and enables save
    fireEvent.change(accentInput, { target: { value: "#1E3A8A" } });
    fireEvent.change(brandInput, { target: { value: "Kitroom Pro" } });
    expect(await screen.findByText(/required checks pass/i)).toBeVisible();
    expect(screen.getByTestId("theme-local-preview")).toHaveTextContent("Kitroom Pro");
    expect(saveBtn).toBeEnabled();

    // Save draft with If-Match: 0 and verify saved banner survives refetch
    fireEvent.click(saveBtn);
    await waitFor(() => expect(saveCalls).toHaveLength(1));
    expect(saveCalls[0]?.ifMatch).toBe(0);
    expect(saveCalls[0]?.body?.settings.brandName).toBe("Kitroom Pro");
    expect(saveCalls[0]?.body?.settings.accentColor).toBe("#1E3A8A");
    expect(await screen.findByText(/theme draft saved/i)).toBeVisible();
    expect(await screen.findByText(/draft rev 2/i)).toBeVisible();

    // Discard reverts unsaved edits through confirmation dialog
    const updatedBrand = (await screen.findByLabelText(/brand name/i)) as HTMLInputElement;
    fireEvent.change(updatedBrand, { target: { value: "Temporary Edit" } });
    fireEvent.click(screen.getByRole("button", { name: /discard changes/i }));
    const confirmDialog = await screen.findByRole("dialog");
    fireEvent.click(within(confirmDialog).getByRole("button", { name: /discard changes/i }));
    await waitFor(() => {
      expect((screen.getByLabelText(/brand name/i) as HTMLInputElement).value).toBe("Kitroom Pro");
    });
  });

  it("shows 412 conflict reload banner and preserves unsaved edits on network failure", async () => {
    const baseState = makeThemeState({
      draft: makeDraftRevision("tenant-kitroom", 1, {
        presetCode: "EDITORIAL_DEFAULT",
        settings: {
          brandName: "Kitroom Draft",
          accentColor: "#0F4C5C",
          onAccentColor: "#FFFFFF",
          fontPreset: "GEIST",
          layoutPreset: "EDITORIAL",
          navigation: [],
          footer: { tagline: "Initial", showPolicyLinks: true },
        },
      }),
    });
    let attempt = 0;

    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_KITROOM] })),
      request: vi.fn(async (path: string, opts?: { method?: string }) => {
        if (path === "/merchant/storefront/theme" && opts?.method === "GET") {
          return baseState;
        }
        if (path === "/merchant/storefront/theme/media") {
          return EMPTY_MEDIA;
        }
        if (path === "/merchant/storefront/theme/draft" && opts?.method === "PUT") {
          attempt += 1;
          if (attempt === 1) {
            throw new MerchantApiError({
              kind: "NETWORK",
              status: 0,
              code: "NETWORK",
              title: "Network error",
              detail: "Connection dropped while saving.",
            });
          }
          throw new MerchantApiError({
            kind: "PRECONDITION_FAILED",
            status: 412,
            code: "PRECONDITION_FAILED",
            title: "Version conflict",
            detail: "Draft version mismatch.",
          });
        }
        throw new Error(`Unexpected: ${opts?.method} ${path}`);
      }) as unknown as MerchantApiClient["request"],
    });

    renderThemeEditor(client);
    const brandInput = (await screen.findByLabelText(/brand name/i)) as HTMLInputElement;
    fireEvent.change(brandInput, { target: { value: "Kitroom Unsaved" } });

    fireEvent.click(screen.getByRole("button", { name: /save draft/i }));
    expect(await screen.findByText(/could not save theme draft/i)).toBeVisible();
    expect((screen.getByLabelText(/brand name/i) as HTMLInputElement).value).toBe(
      "Kitroom Unsaved",
    );

    fireEvent.click(screen.getByRole("button", { name: /save draft/i }));
    expect(await screen.findByText(/draft modified in another session/i)).toBeVisible();
    expect(screen.getByRole("button", { name: /reload latest draft/i })).toBeVisible();
  });

  it("denies users without THEME_PUBLISH permission via route guard", async () => {
    const requestSpy = vi.fn();
    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_CATALOG_ONLY] })),
      request: requestSpy as unknown as MerchantApiClient["request"],
    });

    renderThemeEditor(client);
    expect(await screen.findByText(/permission required/i)).toBeVisible();
    expect(requestSpy).not.toHaveBeenCalled();
  });

  it("isolates theme state cleanly when switching workspaces", async () => {
    let activeSwitched = false;
    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [WS_KITROOM, WS_LOOMCRAFT] })),
      request: vi.fn(async (path: string, opts?: { method?: string }) => {
        if (path === "/merchant/storefront/theme/media") {
          return EMPTY_MEDIA;
        }
        if (path === "/merchant/storefront/theme" && opts?.method === "GET") {
          return activeSwitched
            ? makeThemeState({
                tenantId: "tenant-loomcraft",
                brandName: "Loomcraft Home",
                accentColor: "#7C2D12",
              })
            : makeThemeState({
                tenantId: "tenant-kitroom",
                brandName: "Kitroom Athletic",
                accentColor: "#0F4C5C",
              });
        }
        throw new Error(`Unexpected: ${opts?.method} ${path}`);
      }) as unknown as MerchantApiClient["request"],
    });

    renderThemeEditor(client);
    const chooser = await screen.findByRole("list", { name: /authorized merchant workspaces/i });
    fireEvent.click(within(chooser).getByRole("button", { name: /kitroom athletic/i }));

    const brandInput = (await screen.findByLabelText(/brand name/i)) as HTMLInputElement;
    expect(brandInput.value).toBe("Kitroom Athletic");

    activeSwitched = true;
    const switcher = screen.getByRole("button", { name: /kitroom athletic — switch workspace/i });
    await act(async () => {
      fireEvent.click(switcher);
    });
    const menu = await screen.findByRole("menu", { name: /authorized workspaces/i });
    await act(async () => {
      fireEvent.click(within(menu).getByRole("menuitemradio", { name: /loomcraft home/i }));
    });

    await waitFor(() => {
      expect((screen.getByLabelText(/brand name/i) as HTMLInputElement).value).toBe(
        "Loomcraft Home",
      );
    });
  });
});
