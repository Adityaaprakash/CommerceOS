import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { assert, disposable, root, snapshot, widths } from "./verify-9c2.mjs";
import { disposeContainers, loginMerchantBrowser, registerMerchantUser } from "./verify-9c5.mjs";
import {
  apiFetchInPage,
  bootDisposableOrdersStack,
  placeGuestOrder,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9d");

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    manager: `mgr-9d2-${suffix}@commerceos.example`,
    fulfilment: `ful-9d2-${suffix}@commerceos.example`,
    finance: `fin-9d2-${suffix}@commerceos.example`,
    catalog: `cat-9d2-${suffix}@commerceos.example`,
  };

  let stack;
  let browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableOrdersStack({
      mutateDb: () => {
        disposable(
          `UPDATE public.tenant_settings SET cod_enabled = true;
           UPDATE public.products SET cod_allowed = true;
           UPDATE public.shipping_zones SET cod_rules = '{"enabled":true,"feePaise":4900,"allowCustomItems":true}'::jsonb;`,
        );
      },
    });
    const { origin, apiOrigin, config } = stack;
    const base64Secret = config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET;

    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const kitTopVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-ATKT-M' LIMIT 1;`,
    );
    const addonNameId = disposable(
      `SELECT a.id FROM addon_definitions a JOIN tenants t ON t.id=a.tenant_id WHERE t.slug='kitroom' AND a.code='print_name' LIMIT 1;`,
    );
    const addonNumId = disposable(
      `SELECT a.id FROM addon_definitions a JOIN tenants t ON t.id=a.tenant_id WHERE t.slug='kitroom' AND a.code='print_number' LIMIT 1;`,
    );
    const addonPatchId = disposable(
      `SELECT a.id FROM addon_definitions a JOIN tenants t ON t.id=a.tenant_id WHERE t.slug='kitroom' AND a.code='sleeve_patch' LIMIT 1;`,
    );
    const loomApronVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='loomcraft' AND pv.sku='LC-IWUA-ONE' LIMIT 1;`,
    );

    const customSelections = [];
    if (addonNameId) customSelections.push({ addonId: addonNameId, inputValue: "ASHA" });
    if (addonNumId) customSelections.push({ addonId: addonNumId, inputValue: "07" });
    if (addonPatchId) customSelections.push({ addonId: addonPatchId, inputValue: "SELECTED" });

    const kitCustomCod = await placeGuestOrder({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      items: [{ variantId: kitTopVar, quantity: 2, selections: customSelections }],
      paymentMethod: "COD",
      contactEmail: "asha.custom@commerceos.example",
    });

    await placeGuestOrder({
      apiOrigin,
      base64Secret,
      tenantHost: "loomcraft.commerceos.local",
      items: [{ variantId: loomApronVar, quantity: 1 }],
      paymentMethod: "COD",
      contactEmail: "loom.buyer@commerceos.example",
    });

    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Ops Manager");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Fulfilment Ops");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Read");
    await registerMerchantUser(apiOrigin, origin, emails.catalog, password, "Catalog Only");

    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email IN ('${emails.manager}','${emails.fulfilment}','${emails.finance}','${emails.catalog}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,
         CASE normalized_email
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           WHEN '${emails.finance}' THEN 'FINANCE'
           WHEN '${emails.catalog}' THEN 'CATALOG'
           ELSE 'MANAGER'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email IN ('${emails.manager}','${emails.fulfilment}','${emails.finance}','${emails.catalog}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email='${emails.manager}';`,
    );

    browser = await chromium.launch({ headless: true });

    // 1. MANAGER inspects customized COD order detail, leading zero "07", OPTION_COMPONENT, GST & timelines
    const mgr = await loginMerchantBrowser(browser, origin, emails.manager, password, /kitroom/i);
    await mgr.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Orders" })
      .click();
    await mgr.page.getByRole("link", { name: kitCustomCod.orderNumber }).click();
    await mgr.page.getByRole("heading", { level: 1, name: kitCustomCod.orderNumber }).waitFor();
    await mgr.page.getByText("COD due").waitFor();
    if (addonNumId) {
      await mgr.page.getByText("07", { exact: true }).waitFor();
    }
    if (addonPatchId) {
      await mgr.page.getByText(/Component units\/item:/).waitFor();
    }

    await mgr.page.evaluate(() => window.scrollTo(0, 0));
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9d2-order-detail.png"),
      fullPage: true,
    });

    await mgr.page
      .locator("section")
      .filter({ has: mgr.page.getByRole("heading", { name: "Financial breakdown" }) })
      .first()
      .screenshot({ path: path.join(evidenceDir, "9d2-financial-breakdown.png") });

    await mgr.page
      .locator("div.grid")
      .filter({ has: mgr.page.getByRole("heading", { name: "Order status timeline" }) })
      .first()
      .screenshot({ path: path.join(evidenceDir, "9d2-independent-lifecycles.png") });

    const axe = await new AxeBuilder({ page: mgr.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      axe.violations.length === 0,
      `Order detail axe violations: ${JSON.stringify(axe.violations)}`,
    );

    const storageCount = await mgr.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageCount === 0, `Expected empty web storage, got ${storageCount}`);

    // Verify 8/8 responsive widths with zero horizontal overflow
    const overflowWidths = [];
    for (const width of widths) {
      await mgr.page.setViewportSize({ width, height: 900 });
      await mgr.page.waitForTimeout(150);
      const overflows = await mgr.page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth + 1,
      );
      if (overflows) overflowWidths.push(width);
      if (width === 390) {
        await mgr.page.screenshot({
          path: path.join(evidenceDir, "9d2-order-mobile.png"),
          fullPage: true,
        });
      }
    }
    assert(overflowWidths.length === 0, `Overflow widths: ${overflowWidths.join(", ")}`);
    await mgr.page.setViewportSize({ width: 1440, height: 900 });

    // Cross-tenant isolation: API 404 from Loomcraft + WorkspaceSwitcher returns to /orders
    mgr.setAllowHttpError(true);
    const crossTenantRes = await apiFetchInPage(
      mgr.page,
      `/merchant/orders/${kitCustomCod.orderId}`,
      loomTenant,
    );
    assert(
      crossTenantRes.status === 404,
      `Expected cross-tenant order detail 404, got ${crossTenantRes.status}`,
    );
    mgr.setAllowHttpError(false);

    await mgr.page.getByRole("button", { name: /switch workspace/i }).click();
    await mgr.page.getByRole("menuitemradio", { name: /loomcraft goods/i }).click();
    await mgr.page.getByRole("heading", { level: 1, name: "Orders" }).waitFor();
    assert(
      !mgr.page.url().includes(kitCustomCod.orderId),
      "Kitroom orderId survived workspace switch",
    );
    assert(mgr.consoleErrors.length === 0 && mgr.pageErrors.length === 0, "MANAGER errors logged");
    await mgr.context.close();

    // 2. FULFILMENT role sees restricted notes and makes ZERO /payments/ or /cod-collection requests
    const ful = await loginMerchantBrowser(browser, origin, emails.fulfilment, password);
    const fulFinancialRequests = [];
    ful.page.on("request", (req) => {
      const u = req.url();
      if (u.includes("/payments/") || u.includes("/cod-collection") || u.includes("/invoices")) {
        fulFinancialRequests.push(u);
      }
    });
    await ful.page.goto(`${origin}/orders/${kitCustomCod.orderId}`);
    await ful.page.getByRole("heading", { level: 1, name: kitCustomCod.orderNumber }).waitFor();
    await ful.page.getByText("Financial details restricted").waitFor();
    await ful.page.getByText("Payment details restricted").waitFor();
    await ful.page.getByText("COD ledger restricted").waitFor();
    assert(
      fulFinancialRequests.length === 0,
      `FULFILMENT unexpectedly hit financial endpoints: ${fulFinancialRequests.join(", ")}`,
    );
    const fulPageFinancialRequests = fulFinancialRequests.length;
    ful.setAllowHttpError(true);
    const fulPayApi = await apiFetchInPage(
      ful.page,
      `/merchant/payments/orders/${kitCustomCod.orderId}`,
      kitTenant,
    );
    const fulCodApi = await apiFetchInPage(
      ful.page,
      `/merchant/orders/${kitCustomCod.orderId}/cod-collection`,
      kitTenant,
    );
    assert(
      fulPayApi.status === 403 && fulCodApi.status === 403,
      "Expected FULFILMENT 403 on financial APIs",
    );
    ful.setAllowHttpError(false);
    assert(
      ful.consoleErrors.length === 0 && ful.pageErrors.length === 0,
      "FULFILMENT errors logged",
    );
    await ful.context.close();

    // 3. CATALOG role blocked from /orders/:orderId and API 403
    const cat = await loginMerchantBrowser(browser, origin, emails.catalog, password);
    await cat.page.goto(`${origin}/orders/${kitCustomCod.orderId}`);
    await cat.page.getByText("Permission required").waitFor();
    cat.setAllowHttpError(true);
    const catDetailApi = await apiFetchInPage(
      cat.page,
      `/merchant/orders/${kitCustomCod.orderId}`,
      kitTenant,
    );
    assert(catDetailApi.status === 403, `Expected CATALOG detail 403, got ${catDetailApi.status}`);
    cat.setAllowHttpError(false);
    await cat.context.close();

    // 4. FINANCE read-only access
    const fin = await loginMerchantBrowser(browser, origin, emails.finance, password);
    await fin.page.goto(`${origin}/orders/${kitCustomCod.orderId}`);
    await fin.page.getByRole("heading", { level: 1, name: kitCustomCod.orderNumber }).waitFor();
    await fin.page.getByText("COD due").waitFor();
    assert(fin.consoleErrors.length === 0 && fin.pageErrors.length === 0, "FINANCE errors logged");
    await fin.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9D.2 acceptance!",
    );

    const verification = {
      marker: "LIVE_9D2_ORDER_DETAIL_LIFECYCLES_OK",
      orderNumber: kitCustomCod.orderNumber,
      leadingZeroAddonVerified: Boolean(addonNumId),
      optionComponentAddonVerified: Boolean(addonPatchId),
      crossTenantDetailStatus: crossTenantRes.status,
      fulfilmentFinancialRequests: fulPageFinancialRequests,
      fulfilmentApiStatus: { payments: fulPayApi.status, codCollection: fulCodApi.status },
      catalogDetailStatus: catDetailApi.status,
      financeReadAllowed: true,
      webStorageLen: storageCount,
      axeViolations: axe.violations.length,
      widthsChecked: widths,
      overflowWidths,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9d2-order-detail-verification.json"),
      `${JSON.stringify(verification, null, 2)}\n`,
    );
    console.log("LIVE_9D2_ORDER_DETAIL_LIFECYCLES_OK");
    console.log(JSON.stringify(verification, null, 2));
  } finally {
    if (browser) await browser.close();
    if (stack?.server) await new Promise((resolve) => stack.server.close(resolve));
    if (stack?.backend) stack.backend.kill();
    if (stack?.containers) disposeContainers(stack.containers);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    console.error(error);
    process.exit(1);
  });
}
