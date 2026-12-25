import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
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

function startMockShiprocketServer() {
  let tokenSeq = 0;
  let orderSeq = 7000;
  let shipSeq = 8000;
  let awbSeq = 100;
  let createCalls = 0;
  let armTimeoutOnce = false;
  let failLookupOnce = false;
  const storedOrders = new Map();

  const sendJson = (res, status, data) => {
    const body = JSON.stringify(data);
    res.writeHead(status, {
      "Content-Type": "application/json",
      "Content-Length": Buffer.byteLength(body),
    });
    res.end(body);
  };

  const server = http.createServer((req, res) => {
    const urlObj = new URL(req.url || "/", "http://127.0.0.1");
    const pathname = urlObj.pathname;
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      const raw = Buffer.concat(chunks).toString("utf8");
      if (pathname === "/v1/external/auth/login") {
        tokenSeq += 1;
        sendJson(res, 200, { token: `sr_mock_tok_${tokenSeq}` });
        return;
      }
      if (pathname === "/v1/external/courier/serviceability/") {
        sendJson(res, 200, {
          data: {
            available_courier_companies: [
              {
                courier_company_id: 29,
                courier_name: "Delhivery Air",
                freight_charge: 72.5,
                cod_charges: 25.0,
                estimated_delivery_days: "3",
              },
            ],
          },
        });
        return;
      }
      if (pathname === "/v1/external/orders/create/adhoc") {
        createCalls += 1;
        const parsed = raw ? JSON.parse(raw) : {};
        const channelOrderId = String(parsed.order_id || "");
        if (armTimeoutOnce) {
          armTimeoutOnce = false;
          // Persist remotely then stall past 800ms read timeout to force TIMEOUT_AMBIGUOUS
          if (!storedOrders.has(channelOrderId)) {
            orderSeq += 1;
            shipSeq += 1;
            storedOrders.set(channelOrderId, { orderId: orderSeq, shipmentId: shipSeq });
          }
          setTimeout(() => {
            if (!res.writableEnded) res.end();
          }, 1400);
          return;
        }
        if (!storedOrders.has(channelOrderId)) {
          orderSeq += 1;
          shipSeq += 1;
          storedOrders.set(channelOrderId, { orderId: orderSeq, shipmentId: shipSeq });
        }
        const ids = storedOrders.get(channelOrderId);
        sendJson(res, 200, { order_id: ids.orderId, shipment_id: ids.shipmentId, status: "NEW" });
        return;
      }
      if (pathname === "/v1/external/orders") {
        const query = urlObj.search;
        if (query.includes("per_page=1")) {
          sendJson(res, 200, { data: [] });
          return;
        }
        if (failLookupOnce) {
          failLookupOnce = false;
          sendJson(res, 503, { message: "Temporary lookup outage after create timeout" });
          return;
        }
        for (const [key, ids] of storedOrders.entries()) {
          if (query.includes(key)) {
            sendJson(res, 200, {
              data: [
                {
                  id: ids.orderId,
                  channel_order_id: key,
                  status: "NEW",
                  shipments: [{ id: ids.shipmentId, awb: "", courier: "" }],
                },
              ],
            });
            return;
          }
        }
        sendJson(res, 200, { data: [] });
        return;
      }
      if (pathname === "/v1/external/courier/assign/awb") {
        awbSeq += 1;
        sendJson(res, 200, {
          awb_assign_status: 1,
          response: {
            data: {
              awb_code: `SR-AWB-${awbSeq}`,
              courier_company_id: 29,
              courier_name: "Delhivery Air",
            },
          },
        });
        return;
      }
      if (pathname === "/v1/external/courier/generate/pickup") {
        sendJson(res, 200, {
          pickup_status: 1,
          response: {
            pickup_scheduled_date: "2026-12-26 10:00:00",
            pickup_token_number: "PKP-9901",
          },
        });
        return;
      }
      sendJson(res, 404, { message: "Unknown mock path" });
    });
  });

  return new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const addr = server.address();
      resolve({
        url: `http://127.0.0.1:${addr.port}`,
        armTimeout: () => {
          armTimeoutOnce = true;
          failLookupOnce = true;
        },
        getCreateCalls: () => createCalls,
        close: () => new Promise((r) => server.close(r)),
      });
    });
  });
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9d4-${suffix}@commerceos.example`,
    manager: `mgr-9d4-${suffix}@commerceos.example`,
    finance: `fin-9d4-${suffix}@commerceos.example`,
  };

  let mockSr;
  let stack;
  let browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    mockSr = await startMockShiprocketServer();
    stack = await bootDisposableOrdersStack({
      withMinio: true,
      extraEnv: {
        COMMERCEOS_SHIPPING_MASTER_ENCRYPTION_KEY: crypto.randomBytes(32).toString("base64"),
        COMMERCEOS_SHIPPING_SHIPROCKET_ALLOW_CUSTOM_BASE_URL: "true",
        COMMERCEOS_SHIPPING_SHIPROCKET_BASE_URL: mockSr.url,
        COMMERCEOS_SHIPPING_SHIPROCKET_CONNECT_TIMEOUT: "800ms",
        COMMERCEOS_SHIPPING_SHIPROCKET_READ_TIMEOUT: "800ms",
        COMMERCEOS_SHIPPING_SHIPROCKET_OPERATION_LEASE_DURATION: "30s",
      },
      mutateDb: () => {
        disposable(
          `UPDATE public.tenant_settings SET cod_enabled = true;
           UPDATE public.products SET cod_allowed = true;
           UPDATE public.shipping_zones SET cod_rules = '{"enabled":true,"feePaise":4900,"allowCustomItems":true}'::jsonb;
           UPDATE public.stock_locations SET postal_code = '560001' WHERE postal_code IS NULL OR btrim(postal_code) = '';`,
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
    const kitSockVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-EMCP-ONE' LIMIT 1;`,
    );

    const orderA = await placeGuestOrder({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      items: [{ variantId: kitTopVar, quantity: 1 }],
      paymentMethod: "COD",
      contactEmail: "asha.sr@commerceos.example",
    });

    const orderB = await placeGuestOrder({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      items: [{ variantId: kitSockVar, quantity: 1 }],
      paymentMethod: "COD",
      contactEmail: "asha.fallback@commerceos.example",
    });

    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Kitroom Owner");
    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Ops Manager");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Read");

    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.finance}' THEN 'FINANCE'
           ELSE 'MANAGER'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}');`,
    );

    browser = await chromium.launch({ headless: true });

    // 1. OWNER: configure mock Shiprocket LIVE connection (MFA already fresh from enrollment)
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password);
    const connRes = await apiFetchInPage(own.page, "/merchant/integrations/shipping", kitTenant, {
      method: "PUT",
      body: {
        provider: "SHIPROCKET",
        mode: "LIVE",
        externalAccountId: "SR-MOCK-ACC-1",
        pickupLocationName: "Bengaluru Main",
        apiEmail: "mock-ship@commerceos.example",
        apiPassword: "MockPassword#9D4",
        webhookSecret: "MockWebhookSecret#9D4",
      },
    });
    assert(
      connRes.status === 200,
      `Configure shipping connection failed: ${connRes.status} ${connRes.text}`,
    );

    // Navigate to Order A -> Create DRAFT shipment
    await own.page.goto(`${origin}/orders/${orderA.orderId}`);
    await own.page.getByRole("heading", { level: 1, name: orderA.orderNumber }).waitFor();
    await own.page.getByText("Pickup: Bengaluru Main").waitFor();

    // Verify zero secrets rendered in DOM
    const domText = await own.page.evaluate(() => document.body.innerText);
    assert(
      !domText.includes("MockPassword#9D4") &&
        !domText.includes("MockWebhookSecret#9D4") &&
        !domText.includes("encryptionKeyId"),
      "Provider secret or encryption metadata leaked into DOM",
    );

    await own.page.getByRole("button", { name: /create shipment/i }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Create shipment" }).click();
    await own.page.getByRole("button", { name: /shiprocket actions/i }).waitFor();

    // Check courier serviceability + trigger timeout ambiguity
    mockSr.armTimeout();
    await own.page.getByRole("button", { name: /shiprocket actions/i }).click();
    const srDlg = own.page.getByRole("dialog");
    await srDlg.getByRole("button", { name: /check courier serviceability/i }).click();
    await srDlg.getByText("Delhivery Air").waitFor();
    await srDlg.screenshot({
      path: path.join(evidenceDir, "9d4-shiprocket-operation.png"),
    });

    own.setAllowHttpError(true);
    await srDlg.getByRole("button", { name: "Create in Shiprocket" }).click();
    await srDlg.getByText(/Provider outcome ambiguous/i).waitFor({ timeout: 15000 });
    await srDlg.screenshot({
      path: path.join(evidenceDir, "9d4-provider-ambiguity.png"),
    });

    // Verify manual fallback is BLOCKED by backend while operation is TIMEOUT_AMBIGUOUS
    const shipAId = disposable(
      `SELECT id FROM shipments WHERE order_id='${orderA.orderId}' LIMIT 1;`,
    );
    const blockedFb = await apiFetchInPage(
      own.page,
      `/merchant/shipments/${shipAId}/manual-fallback`,
      kitTenant,
      { method: "POST", body: { reason: "Attempt unsafe bypass during timeout" } },
    );
    assert(
      blockedFb.status === 409,
      `Expected ambiguous manual-fallback 409, got ${blockedFb.status}: ${blockedFb.text}`,
    );
    own.setAllowHttpError(false);

    // Reconcile provider status -> resolves external shipment WITHOUT duplicate create!
    await srDlg.getByRole("button", { name: "Reconcile provider status" }).click();
    await own.page.getByText(/SR ID:/).waitFor({ timeout: 15000 });
    assert(
      mockSr.getCreateCalls() === 1,
      `Expected exactly 1 remote create call (no duplicate), got ${mockSr.getCreateCalls()}`,
    );

    // Assign AWB + Schedule Pickup
    await own.page.getByRole("button", { name: /shiprocket actions/i }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Assign AWB" }).click();
    await own.page.locator("span.font-mono", { hasText: /^SR-AWB-/ }).waitFor({ timeout: 15000 });

    await own.page.getByRole("button", { name: /shiprocket actions/i }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Schedule pickup" }).click();
    await own.page.locator("span.font-mono", { hasText: /^PKP-9901$/ }).waitFor({ timeout: 15000 });

    // Pack & Dispatch Order A -> stock deducted by 1, invoice issued
    const stockBeforeDispatch = Number(
      disposable(`SELECT on_hand FROM inventory_items WHERE variant_id='${kitTopVar}' LIMIT 1;`),
    );
    await own.page.getByRole("button", { name: /pack shipment/i }).click();
    await own.page.getByRole("button", { name: "Confirm packed" }).click();
    await own.page.getByRole("button", { name: /dispatch shipment/i }).waitFor();
    await own.page.getByRole("button", { name: /dispatch shipment/i }).click();
    await own.page.getByRole("button", { name: "Confirm dispatch" }).click();
    await own.page.getByText(/PDF: READY/i).waitFor({ timeout: 20000 });

    const stockAfterDispatch = Number(
      disposable(`SELECT on_hand FROM inventory_items WHERE variant_id='${kitTopVar}' LIMIT 1;`),
    );
    assert(stockAfterDispatch === stockBeforeDispatch - 1, "Dispatch did not deduct stock by 1");

    // Delivery exception -> capture screenshot
    await own.page.getByRole("button", { name: /record exception/i }).click();
    const excDlg = own.page.getByRole("dialog");
    await excDlg.getByRole("button", { name: "Save exception" }).click();
    await excDlg.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByText(/Delivery exception recorded/i).waitFor({ timeout: 15000 });
    await own.page.evaluate(() => window.scrollTo(0, 0));
    await own.page.screenshot({
      path: path.join(evidenceDir, "9d4-tracking-exception.png"),
      fullPage: true,
    });

    // Initiate RTO -> Confirm physical RTO receipt (Phase 7C handoff, zero blind restock / auto refund / COD change)
    await own.page.getByRole("button", { name: /initiate rto/i }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Mark RTO" }).click();
    await own.page.getByRole("button", { name: /confirm rto receipt/i }).waitFor();
    await own.page.getByRole("button", { name: /confirm rto receipt/i }).click();
    await own.page
      .getByRole("dialog")
      .getByRole("button", { name: "Confirm physical receipt" })
      .click();
    await own.page
      .getByText(/Physical RTO received — handed off for Phase 7C return inspection/i)
      .waitFor();
    await own.page.getByText("COD due").waitFor();

    const stockAfterRto = Number(
      disposable(`SELECT on_hand FROM inventory_items WHERE variant_id='${kitTopVar}' LIMIT 1;`),
    );
    const refundCountAfterRto = Number(
      disposable(`SELECT count(*) FROM refunds WHERE order_id='${orderA.orderId}';`),
    );
    assert(stockAfterRto === stockAfterDispatch, "RTO blindly restocked inventory!");
    assert(refundCountAfterRto === 0, "RTO unexpectedly created an automatic refund!");

    await own.page.evaluate(() => window.scrollTo(0, 0));
    await own.page.screenshot({
      path: path.join(evidenceDir, "9d4-rto-status.png"),
      fullPage: true,
    });

    // Order B: clean Manual Fallback when no unresolved operation exists
    await own.page.goto(`${origin}/orders/${orderB.orderId}`);
    await own.page.getByRole("heading", { level: 1, name: orderB.orderNumber }).waitFor();
    await own.page.getByRole("button", { name: /create shipment/i }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Create shipment" }).click();
    await own.page.getByRole("button", { name: /manual fallback/i }).waitFor();
    await own.page.getByRole("button", { name: /manual fallback/i }).click();
    const fbDlg = own.page.getByRole("dialog");
    await fbDlg.getByLabel(/fallback reason/i).fill("Shiprocket outage — local courier");
    await fbDlg.getByLabel(/manual carrier/i).fill("Local Runner");
    await fbDlg.screenshot({ path: path.join(evidenceDir, "9d4-manual-fallback.png") });
    await fbDlg.getByRole("button", { name: "Enable manual fallback" }).click();
    await fbDlg.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByText(/Shipment switched to manual fallback/i).waitFor({ timeout: 15000 });
    assert(
      (await own.page.getByRole("button", { name: /shiprocket actions/i }).count()) === 0,
      "Shiprocket actions stayed visible after enabling manual fallback",
    );

    const axe = await new AxeBuilder({ page: own.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(axe.violations.length === 0, `9D.4 axe violations: ${JSON.stringify(axe.violations)}`);

    const overflowWidths = [];
    for (const width of widths) {
      await own.page.setViewportSize({ width, height: 900 });
      await own.page.waitForTimeout(150);
      const overflows = await own.page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth + 1,
      );
      if (overflows) overflowWidths.push(width);
      if (width === 390) {
        await own.page.screenshot({
          path: path.join(evidenceDir, "9d4-shipping-mobile.png"),
          fullPage: true,
        });
      }
    }
    assert(overflowWidths.length === 0, `Overflow widths: ${overflowWidths.join(", ")}`);

    // Cross-tenant serviceability probe (Loomcraft against Kitroom shipment -> 404)
    own.setAllowHttpError(true);
    const crossSvc = await apiFetchInPage(
      own.page,
      `/merchant/shipments/${shipAId}/shiprocket/serviceability`,
      loomTenant,
    );
    assert(
      crossSvc.status === 404 || crossSvc.status === 403,
      `Unexpected cross-tenant status: ${crossSvc.status}`,
    );
    own.setAllowHttpError(false);

    const storageCount = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageCount === 0, `Expected empty web storage, got ${storageCount}`);
    await own.context.close();

    // 2. MANAGER (no INTEGRATIONS_MANAGE) fires 0 /integrations/shipping calls
    const mgr = await loginMerchantBrowser(browser, origin, emails.manager, password);
    const mgrIntReqs = [];
    mgr.page.on("request", (req) => {
      if (req.url().includes("/integrations/shipping")) mgrIntReqs.push(req.url());
    });
    await mgr.page.goto(`${origin}/orders/${orderB.orderId}`);
    await mgr.page.getByRole("heading", { level: 1, name: orderB.orderNumber }).waitFor();
    assert(mgrIntReqs.length === 0, "MANAGER unexpectedly hit /integrations/shipping");
    await mgr.context.close();

    // 3. FINANCE rejected on shipping mutations (403)
    const fin = await loginMerchantBrowser(browser, origin, emails.finance, password);
    await fin.page.goto(`${origin}/orders/${orderB.orderId}`);
    await fin.page.getByRole("heading", { level: 1, name: orderB.orderNumber }).waitFor();
    fin.setAllowHttpError(true);
    const finSrRes = await apiFetchInPage(
      fin.page,
      `/merchant/shipments/${shipAId}/shiprocket/create`,
      kitTenant,
      { method: "POST", body: {} },
    );
    assert(
      finSrRes.status === 403,
      `Expected FINANCE shiprocket/create 403, got ${finSrRes.status}`,
    );
    fin.setAllowHttpError(false);
    await fin.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9D.4 acceptance!",
    );

    const verification = {
      marker: "LIVE_9D4_SHIPPING_TRACKING_RTO_OK",
      remoteCreateCalls: mockSr.getCreateCalls(),
      ambiguousManualFallbackBlockedStatus: blockedFb.status,
      stockBeforeDispatch,
      stockAfterDispatch,
      stockAfterRto,
      refundCountAfterRto,
      codRemainedDueAfterRto: true,
      manualFallbackEnabledOnOrderB: true,
      managerIntegrationRequests: 0,
      financeShiprocketCreateStatus: finSrRes.status,
      crossTenantServiceabilityStatus: crossSvc.status,
      webStorageLen: storageCount,
      axeViolations: axe.violations.length,
      widthsChecked: widths,
      overflowWidths,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9d4-shipping-verification.json"),
      `${JSON.stringify(verification, null, 2)}\n`,
    );
    console.log("LIVE_9D4_SHIPPING_TRACKING_RTO_OK");
    console.log(JSON.stringify(verification, null, 2));
  } finally {
    if (browser) await browser.close();
    if (stack?.server) await new Promise((resolve) => stack.server.close(resolve));
    if (stack?.backend) stack.backend.kill();
    if (stack?.containers) disposeContainers(stack.containers);
    if (mockSr) await mockSr.close();
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    console.error(error);
    process.exit(1);
  });
}
