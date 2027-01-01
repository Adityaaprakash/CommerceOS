import {
  BarChart3,
  Boxes,
  Download,
  FileText,
  FolderKanban,
  Globe,
  LayoutDashboard,
  Package,
  Palette,
  Receipt,
  RotateCcw,
  Ruler,
  ScrollText,
  Settings,
  ShoppingBag,
  Tag,
  Truck,
  Users,
  UsersRound,
  CreditCard,
  type LucideIcon,
} from "lucide-react";
import { MERCHANT_MODULE_ROUTES, type MerchantModuleRoute } from "../../app/routing/routes";

export const MERCHANT_ROUTE_ICONS: Readonly<Record<string, LucideIcon>> = {
  overview: LayoutDashboard,
  orders: ShoppingBag,
  products: Package,
  collections: FolderKanban,
  "size-guides": Ruler,
  inventory: Boxes,
  customers: Users,
  returns: RotateCcw,
  discounts: Tag,
  analytics: BarChart3,
  exports: Download,
  settings: Settings,
  domains: Globe,
  billing: Receipt,
  payments: CreditCard,
  shipping: Truck,
  staff: UsersRound,
  audit: ScrollText,
  "storefront-theme": Palette,
  "storefront-pages": FileText,
};

export function isMerchantRouteActive(pathname: string, routePath: string): boolean {
  if (routePath === "/") {
    return pathname === "/";
  }
  return pathname === routePath || pathname.startsWith(`${routePath}/`);
}

export function getMerchantNavRoutes(
  predicate?: (route: MerchantModuleRoute) => boolean,
): readonly MerchantModuleRoute[] {
  return predicate ? MERCHANT_MODULE_ROUTES.filter(predicate) : MERCHANT_MODULE_ROUTES;
}

export function findActiveMerchantRoute(pathname: string): MerchantModuleRoute | undefined {
  return MERCHANT_MODULE_ROUTES.find((route) => isMerchantRouteActive(pathname, route.path));
}
