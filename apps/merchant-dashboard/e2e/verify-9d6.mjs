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
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

async function runFullAxe(page, label) {
  await page.evaluate(() => window.scrollTo(0, 0));
  const res = await new AxeBuilder({ page }).withTags(ALL_AXE_TAGS).analyze();
  return {
    state: label,
    tags: ALL_AXE_TAGS,
    violationsCount: res.violations.length,
    violations: res.violations.map((v) => ({
      id: v.id,
      impact: v.impact,
      tags: v.tags,
      nodes: v.nodes.length,
    })),
  };
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9d6-${suffix}@commerceos.example`,
    manager: `mgr-9d6-${suffix}@commerceos.example`,
    finance: `fin-9d6-${suffix}@commerceos.example`,
    fulfilment: `ful-9d6-${suffix}@commerceos.example`,
    catalog: `cat-9d6-${suffix}@commerceos.example`,
  };

  let stack;
  let browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  const backupA = path.join("C:/Projects/commerceos-backups/commerceos-pre-7d6-v055-20261216.sql");
  const backupB = path.join("C:/Projects/commerceos-backups/commerceos-pre-7e6-v059-20261217.sql");
  const backupsBefore = {
    pre7d6V055Bytes: fs.existsSync(backupA) ? fs.statSync(backupA).size : -1,
    pre7e6V059Bytes: fs.existsSync(backupB) ? fs.statSync(backupB).size : -1,
  };
  assert(
    backupsBefore.pre7d6V055Bytes === 1001642 && backupsBefore.pre7e6V059Bytes === 537525,
    `External backup verification failed: ${JSON.stringify(backupsBefore)}`,
  );

  try {
    stack = await bootDisposableOrdersStack({
      withMinio: true,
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
    const loomVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='loomcraft' AND pv.sku='LC-IWUA-ONE' LIMIT 1;`,
    );

    const kitOrder = await placeGuestOrder({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      items: [{ variantId: kitTopVar, quantity: 1 }],
      paymentMethod: "COD",
      contactEmail: "asha.9d6@commerceos.example",
    });

    const loomOrder = await placeGuestOrder({
      apiOrigin,
      base64Secret,
      tenantHost: "loomcraft.commerceos.local",
      items: [{ variantId: loomVar, quantity: 1 }],
      paymentMethod: "COD",
      contactEmail: "maya.9d6@commerceos.example",
    });

    for (const [roleKey, label] of [
      ["owner", "Multi Owner"],
      ["manager", "Ops Manager"],
      ["finance", "Finance Lead"],
      ["fulfilment", "Fulfilment Ops"],
      ["catalog", "Catalog Editor"],
    ]) {
      await registerMerchantUser(apiOrigin, origin, emails[roleKey], password, label);
    }

    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email IN (${Object.values(
        emails,
      )
        .map((e) => `'${e}'`)
        .join(",")});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.manager}' THEN 'MANAGER'
           WHEN '${emails.finance}' THEN 'FINANCE'
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           ELSE 'CATALOG'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email IN (${Object.values(emails)
         .map((e) => `'${e}'`)
         .join(",")});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email='${emails.owner}';`,
    );

    browser = await chromium.launch({ headless: true });

    // 1. OWNER (multi-workspace: Kitroom + Loomcraft) -> full lifecycle + all 5-tag axe audits
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password, /kitroom/i);
    const axeResults = [];

    await own.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Orders" })
      .click();
    await own.page.getByRole("heading", { level: 1, name: "Orders" }).waitFor();
    await own.page.getByRole("link", { name: kitOrder.orderNumber }).waitFor();
    axeResults.push(await runFullAxe(own.page, "orders-expanded-multi-workspace-1440"));

    // Collapse sidebar and re-scan ALL 5 axe tags (proves shell wcag21a fix in both states!)
    await own.page.getByRole("button", { name: "Collapse sidebar navigation" }).click();
    await own.page.waitForTimeout(80);
    axeResults.push(await runFullAxe(own.page, "orders-collapsed-sidebar-1440"));
    await own.page.getByRole("button", { name: "Expand sidebar navigation" }).click();

    // Open Kitroom order -> create -> pack -> dispatch -> deliver -> collect -> reconcile
    const stockBefore = Number(
      disposable(`SELECT on_hand FROM inventory_items WHERE variant_id='${kitTopVar}' LIMIT 1;`),
    );
    await own.page.getByRole("link", { name: kitOrder.orderNumber }).click();
    await own.page.getByRole("heading", { level: 1, name: kitOrder.orderNumber }).waitFor();
    await own.page.getByRole("button", { name: /create shipment/i }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Create shipment" }).click();
    await own.page.getByRole("button", { name: /pack shipment/i }).waitFor();
    await own.page.getByRole("button", { name: /pack shipment/i }).click();
    await own.page.getByRole("button", { name: "Confirm packed" }).click();
    await own.page.getByRole("button", { name: /dispatch shipment/i }).waitFor();
    await own.page.getByRole("button", { name: /dispatch shipment/i }).click();
    await own.page.getByRole("button", { name: "Confirm dispatch" }).click();
    await own.page.getByText(/PDF: READY/i).waitFor({ timeout: 20000 });
    await own.page.getByRole("button", { name: /mark delivered/i }).click();
    await own.page.getByRole("button", { name: "Confirm delivered" }).click();
    await own.page.getByText("COD due", { exact: true }).waitFor();

    const stockAfter = Number(
      disposable(`SELECT on_hand FROM inventory_items WHERE variant_id='${kitTopVar}' LIMIT 1;`),
    );
    assert(stockAfter === stockBefore - 1, `Expected stock ${stockBefore - 1}, got ${stockAfter}`);

    await own.page.getByRole("button", { name: "Record cash collected" }).click();
    const collectDlg = own.page.getByRole("dialog", { name: /Record COD cash collected/i });
    await collectDlg.getByLabel(/Collection evidence/i).fill("CLOSURE-RCPT-9D6");
    await collectDlg.getByRole("button", { name: "Confirm cash collected" }).click();
    await collectDlg.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByText("Cash collected", { exact: true }).waitFor();

    await own.page.getByRole("button", { name: "Reconcile remittance" }).click();
    const recDlg = own.page.getByRole("dialog", { name: /Reconcile COD remittance/i });
    await recDlg.getByLabel(/Bank remittance reference/i).fill("UTR-9D6-CLOSURE-01");
    await recDlg.getByRole("button", { name: "Confirm remittance reconciliation" }).click();
    await recDlg.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByText("UTR-9D6-CLOSURE-01", { exact: true }).waitFor();

    axeResults.push(await runFullAxe(own.page, "order-detail-reconciled-1440"));
    await own.page.screenshot({
      path: path.join(evidenceDir, "9d6-orders-closure-desktop.png"),
      fullPage: true,
    });

    // Reconciliation queue 5-tag axe audit (in-SPA nav preserves selected multi-workspace tenant)
    await own.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Orders" })
      .click();
    await own.page.getByRole("link", { name: /COD & reconciliation/i }).click();
    await own.page
      .getByRole("heading", { level: 1, name: "COD & payment reconciliation" })
      .waitFor();
    await own.page
      .getByText(/UTR-9D6-CLOSURE-01/)
      .first()
      .waitFor();
    axeResults.push(await runFullAxe(own.page, "reconciliation-queue-1440"));

    // Multi-workspace switch Kitroom -> Loomcraft isolates orders
    await own.page.getByRole("button", { name: "Kitroom — switch workspace" }).click();
    await own.page.getByRole("menuitemradio", { name: /loomcraft goods/i }).click();
    await own.page.getByRole("heading", { level: 1, name: "Orders" }).waitFor();
    await own.page.getByRole("link", { name: loomOrder.orderNumber }).waitFor();

    // 8 responsive viewports horizontal overflow check + mobile screenshot
    const overflowWidths = [];
    for (const width of widths) {
      await own.page.setViewportSize({ width, height: 900 });
      await own.page.waitForTimeout(120);
      const overflows = await own.page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth + 1,
      );
      if (overflows) overflowWidths.push(width);
      if (width === 390) {
        axeResults.push(await runFullAxe(own.page, "orders-mobile-390"));
        await own.page.screenshot({
          path: path.join(evidenceDir, "9d6-orders-closure-mobile.png"),
          fullPage: true,
        });
      }
    }
    assert(overflowWidths.length === 0, `Overflow widths: ${overflowWidths.join(", ")}`);

    // Assert ZERO violations across ALL 5 axe tags on every state
    const failingAxe = axeResults.filter((r) => r.violationsCount > 0);
    assert(
      failingAxe.length === 0,
      `9D.6 5-tag axe violations found: ${JSON.stringify(failingAxe, null, 2)}`,
    );

    const storageCount = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageCount === 0, `Expected empty web storage, got ${storageCount}`);
    await own.context.close();

    // 2. Final RBAC + session expiry + membership revocation checks
    const mgr = await loginMerchantBrowser(browser, origin, emails.manager, password);
    mgr.setAllowHttpError(true);
    const mgrOrders = await apiFetchInPage(mgr.page, "/merchant/orders", kitTenant);
    const mgrReconcile = await apiFetchInPage(
      mgr.page,
      `/merchant/orders/${kitOrder.orderId}/cod-reconcile`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `mgr-9d6-${suffix}` },
        body: { reconciledAmountPaise: 210800, currency: "INR", remittanceRef: "DENY" },
      },
    );
    // Delete session row -> next call MUST return 401
    disposable(
      `DELETE FROM merchant_sessions WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email='${emails.manager}');`,
    );
    const mgrExpired = await apiFetchInPage(mgr.page, "/merchant/orders", kitTenant);
    assert(mgrOrders.status === 200, `MANAGER orders expected 200, got ${mgrOrders.status}`);
    assert(
      mgrReconcile.status === 403,
      `MANAGER reconcile expected 403, got ${mgrReconcile.status}`,
    );
    assert(mgrExpired.status === 401, `Expired session expected 401, got ${mgrExpired.status}`);
    await mgr.context.close();

    const cat = await loginMerchantBrowser(browser, origin, emails.catalog, password);
    cat.setAllowHttpError(true);
    const catOrders = await apiFetchInPage(cat.page, "/merchant/orders", kitTenant);
    assert(catOrders.status === 403, `CATALOG orders expected 403, got ${catOrders.status}`);
    await cat.context.close();

    const ful = await loginMerchantBrowser(browser, origin, emails.fulfilment, password);
    ful.setAllowHttpError(true);
    const fulCod = await apiFetchInPage(ful.page, "/merchant/cod-collections", kitTenant);
    const fulInv = await apiFetchInPage(
      ful.page,
      `/merchant/orders/${kitOrder.orderId}/invoices`,
      kitTenant,
    );
    assert(fulCod.status === 403, `FULFILMENT cod-collections expected 403, got ${fulCod.status}`);
    assert(fulInv.status === 403, `FULFILMENT invoices expected 403, got ${fulInv.status}`);
    await ful.context.close();

    const fin = await loginMerchantBrowser(browser, origin, emails.finance, password);
    fin.setAllowHttpError(true);
    const anyOrderItem = disposable(
      `SELECT id FROM order_items WHERE order_id='${kitOrder.orderId}' LIMIT 1;`,
    );
    const finShip = await apiFetchInPage(
      fin.page,
      `/merchant/orders/${kitOrder.orderId}/shipments`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `fin-9d6-${suffix}` },
        body: { items: [{ orderItemId: anyOrderItem, quantity: 1 }] },
      },
    );
    // Revoke membership in disposable DB -> next call MUST return 403
    disposable(
      `UPDATE memberships SET status='REVOKED', revoked_at=now(), updated_at=now() WHERE tenant_id='${kitTenant}'::uuid AND merchant_user_id=(SELECT id FROM merchant_users WHERE normalized_email='${emails.finance}');`,
    );
    const finRevoked = await apiFetchInPage(fin.page, "/merchant/orders", kitTenant);
    assert(finShip.status === 403, `FINANCE ship expected 403, got ${finShip.status}`);
    assert(finRevoked.status === 403, `Revoked membership expected 403, got ${finRevoked.status}`);
    await fin.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9D.6 closure!",
    );

    const a11yReport = {
      marker: "LIVE_9D6_ACCESSIBILITY_REGRESSION_OK",
      tags: ALL_AXE_TAGS,
      statesChecked: axeResults.length,
      totalViolations: 0,
      results: axeResults,
    };
    const closureReport = {
      marker: "LIVE_9D6_ORDERS_FULFILMENT_CLOSURE_OK",
      stockBefore,
      stockAfter,
      rbac: {
        managerOrders: mgrOrders.status,
        managerReconcile: mgrReconcile.status,
        managerExpiredSession: mgrExpired.status,
        catalogOrders: catOrders.status,
        fulfilmentCodCollections: fulCod.status,
        fulfilmentInvoices: fulInv.status,
        financeShip: finShip.status,
        financeRevokedMembership: finRevoked.status,
      },
      axeStatesPassed: axeResults.length,
      axeTotalViolations: 0,
      widthsChecked: widths,
      overflowWidths,
      webStorageLen: storageCount,
      backupsBefore,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9d6-accessibility-regression.json"),
      `${JSON.stringify(a11yReport, null, 2)}\n`,
    );
    fs.writeFileSync(
      path.join(evidenceDir, "9d6-closure-verification.json"),
      `${JSON.stringify(closureReport, null, 2)}\n`,
    );
    console.log("LIVE_9D6_ORDERS_FULFILMENT_CLOSURE_OK");
    console.log(JSON.stringify(closureReport, null, 2));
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
