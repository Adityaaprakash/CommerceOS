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
    manager: `mgr-9d3-${suffix}@commerceos.example`,
    fulfilment: `ful-9d3-${suffix}@commerceos.example`,
    finance: `fin-9d3-${suffix}@commerceos.example`,
  };

  let stack;
  let browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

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
    const addonNameId = disposable(
      `SELECT a.id FROM addon_definitions a JOIN tenants t ON t.id=a.tenant_id WHERE t.slug='kitroom' AND a.code='print_name' LIMIT 1;`,
    );
    const addonNumId = disposable(
      `SELECT a.id FROM addon_definitions a JOIN tenants t ON t.id=a.tenant_id WHERE t.slug='kitroom' AND a.code='print_number' LIMIT 1;`,
    );
    const addonPatchRow = disposable(
      `SELECT a.id || '|' || a.component_variant_id FROM addon_definitions a JOIN tenants t ON t.id=a.tenant_id WHERE t.slug='kitroom' AND a.code='sleeve_patch' LIMIT 1;`,
    ).split("|");
    const [addonPatchId, patchVarId] = addonPatchRow;

    const readInv = (variantId) => {
      const [onHand, reserved, allocated] = disposable(
        `SELECT on_hand || '|' || reserved || '|' || allocated FROM inventory_items WHERE variant_id='${variantId}' LIMIT 1;`,
      )
        .split("|")
        .map(Number);
      return { onHand, reserved, allocated };
    };

    const stockBeforeOrder = {
      sku: readInv(kitTopVar),
      component: patchVarId ? readInv(patchVarId) : null,
    };

    const order = await placeGuestOrder({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      items: [
        {
          variantId: kitTopVar,
          quantity: 2,
          selections: [
            { addonId: addonNameId, inputValue: "ASHA" },
            { addonId: addonNumId, inputValue: "07" },
            { addonId: addonPatchId, inputValue: "SELECTED" },
          ],
        },
      ],
      paymentMethod: "COD",
      contactEmail: "asha.partial@commerceos.example",
    });

    const stockAfterOrder = {
      sku: readInv(kitTopVar),
      component: patchVarId ? readInv(patchVarId) : null,
    };
    assert(
      stockAfterOrder.sku.allocated === stockBeforeOrder.sku.allocated + 2,
      "Expected COD order to allocate 2 SKU units",
    );

    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Ops Manager");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Fulfilment Ops");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Read");

    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email IN ('${emails.manager}','${emails.fulfilment}','${emails.finance}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,
         CASE normalized_email
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           WHEN '${emails.finance}' THEN 'FINANCE'
           ELSE 'MANAGER'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email IN ('${emails.manager}','${emails.fulfilment}','${emails.finance}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email='${emails.manager}';`,
    );

    browser = await chromium.launch({ headless: true });

    // 1. MANAGER: partial shipment 1 -> pack (no deduction/invoice) -> dispatch (deduct SKU+component, invoice #1 + PDF)
    const mgr = await loginMerchantBrowser(browser, origin, emails.manager, password, /kitroom/i);
    await mgr.page.evaluate(() => {
      window.__openedSignedUrls = [];
      window.open = (url) => {
        window.__openedSignedUrls.push(String(url));
        return null;
      };
    });

    await mgr.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Orders" })
      .click();
    await mgr.page.getByRole("link", { name: order.orderNumber }).click();
    await mgr.page.getByRole("heading", { level: 1, name: order.orderNumber }).waitFor();

    // Create partial shipment 1 (qty 1 of 2)
    await mgr.page.getByRole("button", { name: /create shipment/i }).click();
    await mgr.page.getByLabel(/quantity to ship for KR-ATKT-M/i).fill("1");
    await mgr.page.getByLabel(/carrier/i).fill("Delhivery");
    await mgr.page.getByLabel(/tracking \/ awb/i).fill("AWB-PART-001");
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9d3-create-partial-shipment.png"),
      fullPage: false,
    });
    await mgr.page.getByRole("dialog").getByRole("button", { name: "Create shipment" }).click();
    await mgr.page.getByRole("button", { name: /pack shipment/i }).waitFor();
    assert(
      Number(disposable(`SELECT count(*) FROM invoices WHERE order_id='${order.orderId}';`)) === 0,
      "Expected 0 invoices after DRAFT shipment creation",
    );

    // Pack shipment 1 (no stock deduction or invoice yet)
    await mgr.page.getByRole("button", { name: /pack shipment/i }).click();
    await mgr.page.getByText(/No stock deduction or invoice yet/i).waitFor();
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9d3-pack-shipment.png"),
      fullPage: false,
    });
    await mgr.page.getByRole("button", { name: "Confirm packed" }).click();
    await mgr.page.getByRole("button", { name: /dispatch shipment/i }).waitFor();

    const stockAfterPack = {
      sku: readInv(kitTopVar),
      component: patchVarId ? readInv(patchVarId) : null,
    };
    assert(
      stockAfterPack.sku.onHand === stockAfterOrder.sku.onHand &&
        stockAfterPack.sku.allocated === stockAfterOrder.sku.allocated,
      "Packing unexpectedly deducted physical stock",
    );
    assert(
      Number(disposable(`SELECT count(*) FROM invoices WHERE order_id='${order.orderId}';`)) === 0,
      "Packing unexpectedly issued an invoice",
    );

    // Dispatch shipment 1 -> deducts SKU + component by 1, issues Invoice #1
    await mgr.page.getByRole("button", { name: /dispatch shipment/i }).click();
    await mgr.page.getByText(/Stock deduction & invoice issuance/i).waitFor();
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9d3-manual-dispatch.png"),
      fullPage: false,
    });
    await mgr.page.getByRole("button", { name: "Confirm dispatch" }).click();
    await mgr.page.getByText(/PDF: READY/i).waitFor({ timeout: 20000 });

    const stockAfterDispatch1 = {
      sku: readInv(kitTopVar),
      component: patchVarId ? readInv(patchVarId) : null,
    };
    assert(
      stockAfterDispatch1.sku.onHand === stockAfterOrder.sku.onHand - 1 &&
        stockAfterDispatch1.sku.allocated === stockAfterOrder.sku.allocated - 1,
      "Dispatch 1 did not decrement SKU onHand/allocated by 1",
    );
    if (patchVarId) {
      assert(
        stockAfterDispatch1.component.onHand === stockAfterOrder.component.onHand - 1 &&
          stockAfterDispatch1.component.allocated === stockAfterOrder.component.allocated - 1,
        "Dispatch 1 did not decrement OPTION_COMPONENT onHand/allocated by 1",
      );
    }

    // Download PDF from isolated disposable MinIO and assert %PDF- magic bytes!
    await mgr.page.getByRole("button", { name: /download pdf/i }).click();
    await mgr.page.waitForFunction(() => window.__openedSignedUrls.length === 1);
    const signedUrl1 = await mgr.page.evaluate(() => window.__openedSignedUrls[0]);
    const pdfRes = await fetch(signedUrl1);
    assert(pdfRes.status === 200, `Invoice PDF fetch failed: ${pdfRes.status}`);
    const pdfBuf = Buffer.from(await pdfRes.arrayBuffer());
    assert(pdfBuf.subarray(0, 5).toString("ascii") === "%PDF-", "Downloaded artifact is not a PDF");

    // Screenshot partial fulfilment state (1 shipped, 1 remaining eligible) + invoice
    await mgr.page.evaluate(() => window.scrollTo(0, 0));
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9d3-partial-fulfilment.png"),
      fullPage: true,
    });
    await mgr.page
      .locator("section")
      .filter({ has: mgr.page.getByRole("heading", { name: "Dispatch invoices" }) })
      .first()
      .screenshot({ path: path.join(evidenceDir, "9d3-invoice-download.png") });

    // Create, pack & dispatch partial shipment 2 (remaining qty 1)
    await mgr.page.getByRole("button", { name: /create shipment/i }).click();
    const qty2Val = await mgr.page.getByLabel(/quantity to ship for KR-ATKT-M/i).inputValue();
    assert(qty2Val === "1", `Expected remaining eligible qty to be 1, got ${qty2Val}`);
    await mgr.page.getByLabel(/carrier/i).fill("Blue Dart");
    await mgr.page.getByLabel(/tracking \/ awb/i).fill("AWB-PART-002");
    await mgr.page.getByRole("dialog").getByRole("button", { name: "Create shipment" }).click();
    await mgr.page.getByRole("button", { name: /pack shipment/i }).click();
    await mgr.page.getByRole("button", { name: "Confirm packed" }).click();
    await mgr.page.getByRole("button", { name: /dispatch shipment/i }).click();
    await mgr.page.getByRole("button", { name: "Confirm dispatch" }).click();

    await mgr.page.waitForFunction(
      () => document.body.innerText.match(/PDF: READY/g)?.length === 2,
      { timeout: 20000 },
    );

    const invoiceCount = Number(
      disposable(`SELECT count(*) FROM invoices WHERE order_id='${order.orderId}';`),
    );
    assert(invoiceCount === 2, `Expected 2 sequential invoices, got ${invoiceCount}`);

    // Over-ship rejection via direct API (409)
    mgr.setAllowHttpError(true);
    const kitOrderItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${order.orderId}' LIMIT 1;`,
    );
    const overShipRes = await apiFetchInPage(
      mgr.page,
      `/merchant/orders/${order.orderId}/shipments`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `overship-${crypto.randomUUID()}` },
        body: { items: [{ orderItemId: kitOrderItemId, quantity: 1 }] },
      },
    );
    assert(overShipRes.status === 409, `Expected over-ship 409, got ${overShipRes.status}`);

    // Cross-tenant shipment & invoice isolation (404)
    const ship1Id = disposable(
      `SELECT id FROM shipments WHERE order_id='${order.orderId}' ORDER BY created_at LIMIT 1;`,
    );
    const inv1Id = disposable(
      `SELECT id FROM invoices WHERE order_id='${order.orderId}' ORDER BY issued_at LIMIT 1;`,
    );
    const crossShipRes = await apiFetchInPage(
      mgr.page,
      `/merchant/shipments/${ship1Id}`,
      loomTenant,
    );
    const crossInvRes = await apiFetchInPage(mgr.page, `/merchant/invoices/${inv1Id}`, loomTenant);
    assert(
      crossShipRes.status === 404 && crossInvRes.status === 404,
      `Expected cross-tenant shipment/invoice 404, got ${crossShipRes.status}/${crossInvRes.status}`,
    );
    mgr.setAllowHttpError(false);

    // Deliver both shipments via UI -> order COMPLETED, COD stays DUE!
    for (let i = 0; i < 2; i++) {
      await mgr.page
        .getByRole("button", { name: /mark delivered/i })
        .first()
        .click();
      await mgr.page.getByRole("button", { name: "Confirm delivered" }).click();
      await mgr.page.waitForTimeout(400);
    }
    await mgr.page.getByText("Completed").first().waitFor();
    await mgr.page.getByText("COD due").waitFor();

    const axe = await new AxeBuilder({ page: mgr.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(axe.violations.length === 0, `9D.3 axe violations: ${JSON.stringify(axe.violations)}`);

    const storageCount = await mgr.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageCount === 0, `Expected empty web storage, got ${storageCount}`);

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
          path: path.join(evidenceDir, "9d3-mobile-fulfilment.png"),
          fullPage: true,
        });
      }
    }
    assert(overflowWidths.length === 0, `Overflow widths: ${overflowWidths.join(", ")}`);
    assert(mgr.consoleErrors.length === 0 && mgr.pageErrors.length === 0, "MANAGER errors logged");
    await mgr.context.close();

    // 2. FULFILMENT role cannot view/fetch invoices (0 requests on page load, 403 direct)
    const ful = await loginMerchantBrowser(browser, origin, emails.fulfilment, password);
    const fulInvoiceReqs = [];
    ful.page.on("request", (req) => {
      if (req.url().includes("/invoices")) fulInvoiceReqs.push(req.url());
    });
    await ful.page.goto(`${origin}/orders/${order.orderId}`);
    await ful.page.getByText("Invoices restricted").waitFor();
    assert(fulInvoiceReqs.length === 0, "FULFILMENT hit /invoices during page load");
    ful.setAllowHttpError(true);
    const fulInvApi = await apiFetchInPage(
      ful.page,
      `/merchant/orders/${order.orderId}/invoices`,
      kitTenant,
    );
    assert(fulInvApi.status === 403, `Expected FULFILMENT invoices 403, got ${fulInvApi.status}`);
    ful.setAllowHttpError(false);
    await ful.context.close();

    // 3. FINANCE role read-only on shipments (403 on create) and allowed invoices
    const fin = await loginMerchantBrowser(browser, origin, emails.finance, password);
    await fin.page.goto(`${origin}/orders/${order.orderId}`);
    await fin.page.getByRole("heading", { name: "Dispatch invoices" }).waitFor();
    await fin.page
      .getByRole("button", { name: /download pdf/i })
      .first()
      .waitFor();
    assert(
      (await fin.page.getByRole("button", { name: /create shipment/i }).count()) === 0,
      "FINANCE saw Create shipment button",
    );
    fin.setAllowHttpError(true);
    const finShipApi = await apiFetchInPage(
      fin.page,
      `/merchant/orders/${order.orderId}/shipments`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `fin-deny-${crypto.randomUUID()}` },
        body: { items: [{ orderItemId: kitOrderItemId, quantity: 1 }] },
      },
    );
    assert(
      finShipApi.status === 403,
      `Expected FINANCE create shipment 403, got ${finShipApi.status}`,
    );
    fin.setAllowHttpError(false);
    await fin.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9D.3 acceptance!",
    );

    const verification = {
      marker: "LIVE_9D3_MANUAL_FULFILMENT_INVOICING_OK",
      orderNumber: order.orderNumber,
      stockBeforeOrder,
      stockAfterOrder,
      stockAfterPack,
      stockAfterDispatch1,
      stockAfterAll: {
        sku: readInv(kitTopVar),
        component: patchVarId ? readInv(patchVarId) : null,
      },
      invoicesIssued: invoiceCount,
      pdfMagicVerified: true,
      pdfSizeBytes: pdfBuf.byteLength,
      overShipRejectedStatus: overShipRes.status,
      crossTenantStatus: { shipment: crossShipRes.status, invoice: crossInvRes.status },
      fulfilmentInvoiceRequestsOnLoad: 0,
      fulfilmentInvoicesApiStatus: fulInvApi.status,
      financeCreateShipmentStatus: finShipApi.status,
      codRemainedDueAfterDelivery: true,
      webStorageLen: storageCount,
      axeViolations: axe.violations.length,
      widthsChecked: widths,
      overflowWidths,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9d3-fulfilment-verification.json"),
      `${JSON.stringify(verification, null, 2)}\n`,
    );
    console.log("LIVE_9D3_MANUAL_FULFILMENT_INVOICING_OK");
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
