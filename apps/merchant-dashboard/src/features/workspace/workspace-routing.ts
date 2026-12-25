import type { MerchantWorkspaceSummary } from "@commerceos/api-client";

const RESOURCE_DETAIL_PREFIXES: readonly { readonly prefix: string; readonly fallback: string }[] =
  [
    { prefix: "/orders/", fallback: "/orders" },
    { prefix: "/products/", fallback: "/products" },
    { prefix: "/collections/", fallback: "/collections" },
    { prefix: "/inventory/", fallback: "/inventory" },
    { prefix: "/customers/", fallback: "/customers" },
    { prefix: "/returns/", fallback: "/returns" },
    { prefix: "/discounts/", fallback: "/discounts" },
    { prefix: "/exports/", fallback: "/exports" },
    { prefix: "/staff/", fallback: "/staff" },
  ];

/**
 * Computes a safe destination when switching workspaces so a resource identifier or pagination
 * cursor from the previous tenant is never requested under the newly selected workspace.
 */
export function resolveSafeWorkspaceRoute(pathname: string, search = ""): string {
  for (const rule of RESOURCE_DETAIL_PREFIXES) {
    if (pathname.startsWith(rule.prefix) && pathname.length > rule.prefix.length) {
      return rule.fallback;
    }
  }
  if (!search) {
    return pathname;
  }
  const params = new URLSearchParams(search);
  params.delete("cursor");
  params.delete("after");
  params.delete("before");
  params.delete("variantId");
  params.delete("locationId");
  params.delete("productId");
  params.delete("orderId");
  params.delete("shipmentId");
  params.delete("invoiceId");
  params.delete("q");
  const nextSearch = params.toString();
  return nextSearch ? `${pathname}?${nextSearch}` : pathname;
}

/**
 * Validates any optional remembered tenant hint strictly against the live authorized memberships
 * returned by the backend. Never trusts unvalidated browser-stored tenant IDs.
 */
export function validateRememberedTenantId(
  hint: string | null | undefined,
  workspaces: readonly MerchantWorkspaceSummary[],
): string | null {
  if (!hint) {
    return null;
  }
  const trimmed = hint.trim();
  if (!trimmed) {
    return null;
  }
  return workspaces.some((ws) => ws.tenantId === trimmed) ? trimmed : null;
}

export function formatWorkspaceDisplayName(
  workspace: Pick<MerchantWorkspaceSummary, "name" | "slug"> | null | undefined,
): string {
  if (!workspace) {
    return "Select workspace";
  }
  const name = workspace.name?.trim();
  if (name) {
    return name;
  }
  const slug = workspace.slug?.trim();
  return slug || "Merchant workspace";
}
