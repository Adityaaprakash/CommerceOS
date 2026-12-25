import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  assert,
  disposable,
  envFile,
  evidenceDir,
  pgPort,
  root,
  snapshot,
  widths,
} from "./verify-9c2.mjs";
import {
  bootDisposableStack,
  disposeContainers,
  loginMerchantBrowser,
  registerMerchantUser,
} from "./verify-9c5.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");

async function apiCall(page, apiPath, tenantId, opts = {}) {
  return page.evaluate(
    async ({ path: reqPath, tenant, method, body, extraHeaders }) => {
      const s = await (await fetch("/api/v1/auth/session", { credentials: "include" })).json();
      const headers = { "X-Tenant-Id": tenant, ...extraHeaders };
      if (method && method !== "GET") {
        headers["Content-Type"] = "application/json";
        headers["X-CSRF-Token"] = s.csrfToken;
      }
      const res = await fetch(`/api/v1${reqPath}`, {
        method: method ?? "GET",
        credentials: "include",
        headers,
        body: body ? JSON.stringify(body) : undefined,
      });
      return { status: res.status, text: await res.text() };
    },
    { path: apiPath, tenant: tenantId, ...opts },
  );
}

async function main() {
  const backupV055 = "C:\\Projects\\commerceos-backups\\commerceos-pre-7d6-v055-20261216.sql";
  const backupV059 = "C:\\Projects\\commerceos-backups\\commerceos-pre-7e6-v059-20261217.sql";
  assert(fs.existsSync(backupV055), `Missing external backup: ${backupV055}`);
  assert(fs.existsSync(backupV059), `Missing external backup: ${backupV059}`);
  const backupSizes = {
    v055Bytes: fs.statSync(backupV055).size,
    v059Bytes: fs.statSync(backupV059).size,
  };

  const persistentBefore = snapshot();
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    manager: `mgr-9c6-${suffix}@commerceos.example`,
    fulfilment: `fulfil-9c6-${suffix}@commerceos.example`,
    catalog: `cat-9c6-${suffix}@commerceos.example`,
  };

  let stack;
  let browser;
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableStack();
    const { origin, apiOrigin } = stack;
    const config = envFile();

    const kitRow = disposable(
      "SELECT t.id || '|' || i.id || '|' || i.variant_id || '|' || i.location_id || '|' || p.id || '|' || v.sku FROM tenants t JOIN inventory_items i ON i.tenant_id=t.id JOIN product_variants v ON v.id=i.variant_id AND v.tenant_id=t.id JOIN products p ON p.id=v.product_id AND p.tenant_id=t.id WHERE t.slug='kitroom' AND v.active AND p.status='PUBLISHED' AND i.on_hand-i.reserved-i.allocated>=6 ORDER BY i.id LIMIT 1;",
    ).split("|");
    const [kitTenant, kitInvId, kitVarId, kitLocId, kitProdId, targetSku] = kitRow;

    const loomRow = disposable(
      "SELECT t.id || '|' || i.id FROM tenants t JOIN inventory_items i ON i.tenant_id=t.id WHERE t.slug='loomcraft' ORDER BY i.id LIMIT 1;",
    ).split("|");
    const [loomTenant, loomInvId] = loomRow;

    // Seed real active backend cart reservation (reserved += 2) via Live9c3ReservationFixture
    execFileSync(
      "cmd.exe",
      [
        "/c",
        "apps\\backend\\mvnw.cmd -f apps\\backend\\pom.xml -B -ntp -Dtest=Live9c3ReservationFixture test",
      ],
      {
        cwd: root,
        env: {
          ...process.env,
          ...config,
          COMMERCEOS_DB_URL: `jdbc:postgresql://127.0.0.1:${pgPort}/commerceos`,
          COMMERCEOS_9C3_DISPOSABLE_FIXTURE: "true",
          COMMERCEOS_9C3_TENANT: kitTenant,
          COMMERCEOS_9C3_VARIANT: kitVarId,
          COMMERCEOS_9C3_LOCATION: kitLocId,
        },
        stdio: "pipe",
      },
    );

    const readItem = () =>
      JSON.parse(
        disposable(
          `SELECT json_build_object('onHand',i.on_hand,'reserved',i.reserved,'allocated',i.allocated,'quarantine',i.quarantine,'available',i.on_hand-i.reserved-i.allocated,'threshold',i.threshold,'lowStockAlertActive',i.low_stock_alert_active,'version',i.version,'movements',(SELECT count(*) FROM stock_movements m WHERE m.inventory_id=i.id),'adjustments',(SELECT count(*) FROM inventory_adjustments a WHERE a.inventory_id=i.id),'movementDeltaSum',(SELECT coalesce(sum(delta_on_hand),0) FROM stock_movements m WHERE m.inventory_id=i.id))::text FROM inventory_items i WHERE i.id='${kitInvId}';`,
        ),
      );

    const beforeWorkflow = readItem();
    assert(
      beforeWorkflow.reserved >= 2,
      `Expected live reservation >= 2, got ${beforeWorkflow.reserved}`,
    );
    assert(
      beforeWorkflow.onHand === beforeWorkflow.movementDeltaSum,
      "Initial ledger parity mismatch",
    );

    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Closure Manager");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Closure Fulfil");
    await registerMerchantUser(apiOrigin, origin, emails.catalog, password, "Closure Catalog");

    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email IN ('${emails.manager}','${emails.fulfilment}','${emails.catalog}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,
         CASE normalized_email
           WHEN '${emails.manager}' THEN 'MANAGER'
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           ELSE 'CATALOG'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email IN ('${emails.manager}','${emails.fulfilment}','${emails.catalog}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email='${emails.manager}';`,
    );

    browser = await chromium.launch({ headless: true });

    // 1. Manager end-to-end Catalog -> Inventory -> Adjustment -> Threshold -> Low-stock -> Workspace Switch
    const m = await loginMerchantBrowser(browser, origin, emails.manager, password, /kitroom/i);
    await m.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Products" })
      .click();
    await m.page.locator(`main a[href="/products/${kitProdId}"]`).first().click();
    await m.page.getByRole("tab", { name: "Variants & SKUs" }).click();
    await m.page.locator(`main a[href="/inventory?variantId=${kitVarId}"]`).first().click();
    await m.page.getByText("Filtered to a specific SKU variant").waitFor();
    await m.page.locator(`a[href="/inventory/${kitInvId}"]`).click();
    await m.page.getByRole("heading", { name: "Current balance" }).waitFor();

    // RESTOCK +4 via dialog
    await m.page.getByRole("button", { name: "Adjust stock" }).click();
    const adjDialog = m.page.getByRole("dialog", { name: "Adjust stock" });
    await adjDialog.getByLabel(/^Adjustment reason/i).waitFor();
    await m.page.waitForFunction(() => !document.querySelector('[role="dialog"] button[disabled]'));
    await adjDialog.getByLabel(/^Adjustment reason/i).selectOption("RESTOCK");
    await adjDialog.getByLabel(/^Quantity change/i).fill("4");
    await adjDialog.getByLabel(/^Reason details/i).fill("Phase 9C.6 closure restock");
    await adjDialog.getByRole("button", { name: "Save adjustment" }).click();
    await m.page.getByText("Stock adjusted", { exact: true }).waitFor();

    const afterRestock = readItem();
    assert(afterRestock.onHand === beforeWorkflow.onHand + 4, "Restock onHand mismatch");
    assert(afterRestock.onHand === afterRestock.movementDeltaSum, "Restock ledger delta mismatch");

    // Threshold update to exact available boundary via dialog (If-Match, zero fake movement)
    await m.page.getByRole("button", { name: "Edit threshold" }).click();
    const thDialog = m.page.getByRole("dialog", { name: "Edit low-stock threshold" });
    await thDialog.waitFor();
    const thInput = thDialog.getByLabel(/Low-stock threshold/i);
    await thInput.fill("");
    await thInput.fill(String(afterRestock.available));
    await thDialog.getByRole("button", { name: "Save threshold" }).click();
    await m.page.getByText("Threshold updated", { exact: true }).waitFor();
    await m.page.getByText(/Active low-stock episode/i).waitFor();

    const afterThreshold = readItem();
    assert(afterThreshold.threshold === afterRestock.available, "Threshold update mismatch");
    assert(
      afterThreshold.movements === afterRestock.movements,
      "Threshold created unexpected movement",
    );

    await m.page.screenshot({
      path: path.join(evidenceDir, "9c6-inventory-closure-desktop.png"),
      fullPage: true,
    });
    const detailAxe = await new AxeBuilder({ page: m.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      detailAxe.violations.filter((v) => v.impact === "critical" || v.impact === "serious")
        .length === 0,
      "Closure detail axe violations detected",
    );

    // Low-stock list view, responsive checks & mobile capture (client navigation preserves workspace context)
    await m.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Inventory" })
      .click();
    await m.page.getByLabel("Stock status").selectOption("true");
    await m.page.locator(`a[href="/inventory/${kitInvId}"]`).waitFor();

    for (const width of widths) {
      await m.page.setViewportSize({ width, height: 860 });
      const overflow = await m.page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth,
      );
      assert(!overflow, `Closure horizontal overflow at width ${width}`);
    }
    await m.page.setViewportSize({ width: 360, height: 800 });
    await m.page.screenshot({
      path: path.join(evidenceDir, "9c6-inventory-closure-mobile.png"),
      fullPage: true,
    });
    await m.page.setViewportSize({ width: 1440, height: 900 });
    const listAxe = await new AxeBuilder({ page: m.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      listAxe.violations.filter((v) => v.impact === "critical" || v.impact === "serious").length ===
        0,
      "Closure list axe violations detected",
    );

    const webStorageLen = await m.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(webStorageLen === 0, "Unexpected browser Web Storage persistence detected");

    // Commitment floor check (409 STOCK_UNAVAILABLE) + cross-tenant 404 check
    m.setAllowHttpError(true);
    const overReserve = await apiCall(m.page, "/merchant/inventory/adjustments", kitTenant, {
      method: "POST",
      body: {
        inventoryId: kitInvId,
        reasonCode: "DAMAGE_WRITE_OFF",
        quantityDelta: -(afterThreshold.available + 1),
        reason: "Exceed commitment floor",
        operationKey: crypto.randomUUID(),
      },
    });
    const crossTenantDetail = await apiCall(m.page, `/merchant/inventory/${loomInvId}`, kitTenant);
    m.setAllowHttpError(false);
    assert(
      overReserve.status === 409,
      `Expected 409 commitment floor rejection, got ${overReserve.status}`,
    );
    assert(
      crossTenantDetail.status === 404,
      `Expected 404 cross-tenant read, got ${crossTenantDetail.status}`,
    );

    // Switch workspace to Loomcraft Goods -> Kitroom items absent
    await m.page.getByRole("button", { name: /switch workspace/i }).click();
    await m.page.getByRole("menuitemradio", { name: /loomcraft goods/i }).click();
    await m.page.locator(`a[href="/inventory/${loomInvId}"]`).waitFor();
    assert(
      (await m.page.locator(`a[href="/inventory/${kitInvId}"]`).count()) === 0,
      "Kitroom item leaked into Loomcraft list on closure switch",
    );
    assert(
      m.consoleErrors.length === 0 && m.pageErrors.length === 0,
      "Manager closure errors logged",
    );
    await m.context.close();

    // 2. FULFILMENT & CATALOG RBAC verification
    const ful = await loginMerchantBrowser(browser, origin, emails.fulfilment, password);
    await ful.page.goto(`${origin}/inventory/${kitInvId}`);
    await ful.page.getByRole("heading", { name: "Current balance" }).waitFor();
    await ful.page.getByRole("button", { name: "Adjust stock" }).click();
    const fDialog = ful.page.getByRole("dialog", { name: "Adjust stock" });
    await fDialog.getByLabel(/^Adjustment reason/i).waitFor();
    await fDialog.getByLabel(/^Adjustment reason/i).selectOption("DAMAGE_WRITE_OFF");
    await fDialog.getByLabel(/^Quantity change/i).fill("-1");
    await fDialog.getByLabel(/^Reason details/i).fill("Phase 9C.6 damage check");
    await fDialog.getByRole("button", { name: "Save adjustment" }).click();
    await ful.page.getByText("Stock adjusted", { exact: true }).waitFor();

    ful.setAllowHttpError(true);
    const fulRestock = await apiCall(ful.page, "/merchant/inventory/adjustments", kitTenant, {
      method: "POST",
      body: {
        inventoryId: kitInvId,
        reasonCode: "RESTOCK",
        quantityDelta: 1,
        reason: "Denied restock",
        operationKey: crypto.randomUUID(),
      },
    });
    const fulThresh = await apiCall(
      ful.page,
      `/merchant/inventory/${kitInvId}/threshold`,
      kitTenant,
      {
        method: "PATCH",
        body: { threshold: 1 },
        extraHeaders: { "If-Match": `"${afterThreshold.version}"` },
      },
    );
    ful.setAllowHttpError(false);
    assert(
      fulRestock.status === 403 && fulThresh.status === 403,
      "FULFILMENT forbidden actions must return 403",
    );
    await ful.context.close();

    const cat = await loginMerchantBrowser(browser, origin, emails.catalog, password);
    await cat.page.goto(`${origin}/inventory`);
    await cat.page.getByText("Permission required").waitFor();
    cat.setAllowHttpError(true);
    const catInv = await apiCall(cat.page, "/merchant/inventory", kitTenant);
    cat.setAllowHttpError(false);
    assert(catInv.status === 403, `CATALOG inventory GET must 403, got ${catInv.status}`);
    await cat.context.close();

    // 3. Global disposable DB ledger reconciliation across ALL rows
    const afterAll = readItem();
    assert(afterAll.onHand === afterThreshold.onHand - 1, "Final damage write-off onHand mismatch");
    assert(
      afterAll.onHand === afterAll.movementDeltaSum,
      "Final ledger delta reconciliation failed",
    );

    const globalParity = JSON.parse(
      disposable(
        "SELECT json_build_object('invalidBalances',(SELECT count(*) FROM inventory_items WHERE on_hand<0 OR reserved<0 OR allocated<0 OR quarantine<0 OR (on_hand-reserved-allocated)<0),'ledgerMismatches',(SELECT count(*) FROM inventory_items i WHERE i.on_hand <> COALESCE((SELECT sum(m.delta_on_hand) FROM stock_movements m WHERE m.inventory_id=i.id),0)),'quarantineMismatches',(SELECT count(*) FROM inventory_items i WHERE i.quarantine <> COALESCE((SELECT sum(m.delta_quarantine) FROM stock_movements m WHERE m.inventory_id=i.id),0)))::text;",
      ),
    );
    assert(
      globalParity.invalidBalances === 0 &&
        globalParity.ledgerMismatches === 0 &&
        globalParity.quarantineMismatches === 0,
      `Global ledger parity mismatch: ${JSON.stringify(globalParity)}`,
    );

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9C.6 closure!",
    );

    const verification = {
      marker: "LIVE_9C6_INVENTORY_CLOSURE_OK",
      targetSku,
      beforeWorkflow,
      afterRestock,
      afterThreshold,
      afterAll,
      overReserveStatus: overReserve.status,
      crossTenantStatus: crossTenantDetail.status,
      fulfilmentForbiddenStatuses: { restock: fulRestock.status, threshold: fulThresh.status },
      catalogForbiddenStatus: catInv.status,
      globalParity,
      webStorageLen,
      widthsChecked: widths,
      detailAxeCriticalSerious: 0,
      listAxeCriticalSerious: 0,
      backupSizes,
      persistentBefore,
      persistentAfter,
    };

    fs.writeFileSync(
      path.join(evidenceDir, "9c6-closure-verification.json"),
      `${JSON.stringify(verification, null, 2)}\n`,
    );
    console.log("LIVE_9C6_INVENTORY_CLOSURE_OK");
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
