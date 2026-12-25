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
  configureTestRazorpayAndCaptureOrder,
  createVerifiedShopper,
  fulfilOrderViaMerchantApi,
  placeShopperOrder,
  storefrontRequest,
  uploadReturnEvidenceViaPresignedPost,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9e");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

// Valid 1x1 PNG buffer (matches 89 50 4E 47 magic bytes + clean ClamAV scan)
const TINY_PNG = Buffer.from(
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
  "base64",
);

// Standard 68-byte EICAR payload (base64-encoded so Defender leaves the test file untouched on disk)
const EICAR_PDF = Buffer.from(
  "WDVPIVAlQEFQWzRcUFpYNTQoUF4pN0NDKTd9JEVJQ0FSLVNUQU5EQVJELUFOVElWSVJVUy1URVNULUZJTEUhJEgrSCo=",
  "base64",
);

async function runFiveTagAxe(page, label) {
  await page.evaluate(() => window.scrollTo(0, 0));
  const res = await new AxeBuilder({ page }).withTags(ALL_AXE_TAGS).analyze();
  assert(
    res.violations.length === 0,
    `Axe violations (${label}): ${JSON.stringify(
      res.violations.map((v) => ({
        id: v.id,
        impact: v.impact,
        tags: v.tags,
        count: v.nodes.length,
      })),
    )}`,
  );
  return { label, violations: res.violations.length };
}

async function checkResponsiveWidths(page, label, mobileScreenshotPath = null) {
  const overflowWidths = [];
  for (const width of widths) {
    await page.setViewportSize({ width, height: 900 });
    await page.waitForTimeout(140);
    const hasOverflow = await page.evaluate(
      () => document.documentElement.scrollWidth > window.innerWidth + 1,
    );
    if (hasOverflow) {
      overflowWidths.push(`${label}@${width}`);
    }
    if (width === 390 && mobileScreenshotPath) {
      await page.evaluate(() => window.scrollTo(0, 0));
      await page.screenshot({ path: mobileScreenshotPath, fullPage: true });
    }
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  assert(overflowWidths.length === 0, `Horizontal overflow detected: ${overflowWidths.join(", ")}`);
  return overflowWidths;
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9e2-${suffix}@commerceos.example`,
    manager: `mgr-9e2-${suffix}@commerceos.example`,
    finance: `fin-9e2-${suffix}@commerceos.example`,
    fulfilment: `ful-9e2-${suffix}@commerceos.example`,
    catalog: `cat-9e2-${suffix}@commerceos.example`,
  };

  let stack;
  let browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableOrdersStack({
      withMinio: true,
      withClamAv: true,
      withRazorpay: true,
      mutateDb: () => {
        disposable(
          `UPDATE public.tenant_settings SET cod_enabled = true;
           UPDATE public.products SET cod_allowed = true;
           UPDATE public.shipping_zones SET cod_rules = '{"enabled":true,"feePaise":4900,"allowCustomItems":true}'::jsonb;`,
        );
      },
    });
    const { origin, apiOrigin, config, mockRazorpay } = stack;
    const base64Secret = config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET;
    assert(base64Secret, "Missing COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET");

    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const kitTopVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-ATKT-M' LIMIT 1;`,
    );
    const kitShortsVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-TWMS-M' LIMIT 1;`,
    );
    const kitSockVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-EMCP-ONE' LIMIT 1;`,
    );
    const loomApronVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='loomcraft' AND pv.sku='LC-IWUA-ONE' LIMIT 1;`,
    );

    // Ensure disposable stock is plentiful across scenarios
    disposable(
      `UPDATE inventory_items SET on_hand = 200, quarantine = 0 WHERE variant_id IN ('${kitTopVar}','${kitShortsVar}','${kitSockVar}','${loomApronVar}');`,
    );

    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Store Owner");
    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Ops Manager");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Lead");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Fulfilment Staff");
    await registerMerchantUser(apiOrigin, origin, emails.catalog, password, "Catalog Editor");

    disposable(
      `UPDATE merchant_users SET verified_at = now()
       WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}','${emails.fulfilment}','${emails.catalog}');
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
       FROM merchant_users WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}','${emails.fulfilment}','${emails.catalog}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email='${emails.owner}';`,
    );

    // Shoppers in Kitroom & Loomcraft
    const asha = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Asha Returns ${suffix}`,
      email: `asha.returns.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });
    const rohan = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Rohan Cancel ${suffix}`,
      email: `rohan.cancel.${suffix}@commerceos.example`,
      password,
      phone: "9811122334",
      runSql: disposable,
    });
    const meeraLoom = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "loomcraft.commerceos.local",
      tenantSlug: "loomcraft",
      displayName: `Meera Loom ${suffix}`,
      email: `meera.loom.${suffix}@commerceos.example`,
      password,
      phone: "9844455667",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });

    // Owner configures Razorpay test mock, captures prepaid order 1, packs orders 2 & 3, and delivers orders 4, 5, 6
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password, /Kitroom/i);

    // Order 1: PREPAID captured (pre-pack merchant cancel -> RECOVERY_REQUIRED + durable obligation)
    const ordPrepaid = await placeShopperOrder(
      asha,
      [{ variantId: kitTopVar, quantity: 1 }],
      "PREPAID",
    );
    await configureTestRazorpayAndCaptureOrder({
      ownerPage: own.page,
      tenantId: kitTenant,
      shopper: asha,
      orderId: ordPrepaid.orderId,
      mockRazorpay,
    });

    // Order 2: COD packed -> shopper requests post-pack cancellation (PENDING_REVIEW) -> approve via UI
    const ordCancelApprove = await placeShopperOrder(
      rohan,
      [{ variantId: kitShortsVar, quantity: 2 }],
      "COD",
    );
    const ordCancelApproveItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordCancelApprove.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordCancelApprove.orderId,
      items: [{ orderItemId: ordCancelApproveItemId, quantity: 2 }],
      action: "pack",
    });
    const shopperCancel2 = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: rohan.origin,
      method: "POST",
      requestPath: `/api/v1/account/orders/${ordCancelApprove.orderId}/cancellation-requests`,
      cookieMap: rohan.cookieMap,
      csrfToken: rohan.csrfToken,
      extraHeaders: { "Idempotency-Key": `shopper-cxl-app-${suffix}` },
      body: { reason: "Incorrect size ordered before pickup" },
    });
    assert(
      shopperCancel2.status === 200 && shopperCancel2.json?.status === "PENDING_REVIEW",
      `Expected post-pack PENDING_REVIEW cancellation, got ${shopperCancel2.status}: ${shopperCancel2.text}`,
    );

    // Order 3: COD packed -> shopper requests post-pack cancellation -> reject via UI
    const ordCancelReject = await placeShopperOrder(
      rohan,
      [{ variantId: kitSockVar, quantity: 1 }],
      "COD",
    );
    const ordCancelRejectItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordCancelReject.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordCancelReject.orderId,
      items: [{ orderItemId: ordCancelRejectItemId, quantity: 1 }],
      action: "pack",
    });
    const shopperCancel3 = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: rohan.origin,
      method: "POST",
      requestPath: `/api/v1/account/orders/${ordCancelReject.orderId}/cancellation-requests`,
      cookieMap: rohan.cookieMap,
      csrfToken: rohan.csrfToken,
      extraHeaders: { "Idempotency-Key": `shopper-cxl-rej-${suffix}` },
      body: { reason: "Need earlier courier dispatch" },
    });
    assert(
      shopperCancel3.status === 200 && shopperCancel3.json?.status === "PENDING_REVIEW",
      `Expected second PENDING_REVIEW cancellation, got ${shopperCancel3.status}`,
    );

    // Order 4: Delivered Kitroom order -> Return 1 with APPROVED + REJECTED (ClamAV EICAR!) + PENDING_SCAN evidence
    const ordDeliver1 = await placeShopperOrder(
      asha,
      [{ variantId: kitTopVar, quantity: 2 }],
      "COD",
    );
    const ordDeliver1ItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordDeliver1.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordDeliver1.orderId,
      items: [{ orderItemId: ordDeliver1ItemId, quantity: 2 }],
      action: "deliver",
    });
    const retCreate1 = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: asha.origin,
      method: "POST",
      requestPath: `/api/v1/account/returns/orders/${ordDeliver1.orderId}`,
      cookieMap: asha.cookieMap,
      csrfToken: asha.csrfToken,
      extraHeaders: { "Idempotency-Key": `ret-create-1-${suffix}` },
      body: {
        reason: "DEFECTIVE",
        requestedResolution: "EXCHANGE",
        items: [{ orderItemId: ordDeliver1ItemId, quantity: 1 }],
      },
    });
    assert(
      retCreate1.status === 200 && retCreate1.json?.id,
      `Shopper return 1 creation failed (${retCreate1.status}): ${retCreate1.text}`,
    );
    const ret1Id = retCreate1.json.id;

    // 1. Clean PNG evidence -> real ClamAV approves -> APPROVED
    const evClean = await uploadReturnEvidenceViaPresignedPost({
      shopper: asha,
      returnRequestId: ret1Id,
      filename: "defect-clean.png",
      contentType: "image/png",
      bytes: TINY_PNG,
      complete: true,
    });
    assert(
      evClean.completeStatus === 204,
      `Expected clean evidence 204, got ${evClean.completeStatus}: ${evClean.completeText}`,
    );

    // 2. EICAR malware PDF -> real ClamAV rejects -> 409 + DB status REJECTED
    const evEicar = await uploadReturnEvidenceViaPresignedPost({
      shopper: asha,
      returnRequestId: ret1Id,
      filename: "malware-eicar.pdf",
      contentType: "application/pdf",
      bytes: EICAR_PDF,
      complete: true,
    });
    assert(
      evEicar.completeStatus === 409,
      `Expected EICAR evidence 409, got ${evEicar.completeStatus}: ${evEicar.completeText}`,
    );

    // 3. Initiated evidence without /complete -> DB status PENDING_SCAN
    const evPending = await uploadReturnEvidenceViaPresignedPost({
      shopper: asha,
      returnRequestId: ret1Id,
      filename: "pending-scan.jpg",
      contentType: "image/jpeg",
      bytes: TINY_PNG,
      complete: false,
    });

    // Order 5: Delivered Kitroom order -> Return 2 -> merchant rejects in UI
    const ordDeliver2 = await placeShopperOrder(
      rohan,
      [{ variantId: kitShortsVar, quantity: 1 }],
      "COD",
    );
    const ordDeliver2ItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordDeliver2.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordDeliver2.orderId,
      items: [{ orderItemId: ordDeliver2ItemId, quantity: 1 }],
      action: "deliver",
    });
    const retCreate2 = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: rohan.origin,
      method: "POST",
      requestPath: `/api/v1/account/returns/orders/${ordDeliver2.orderId}`,
      cookieMap: rohan.cookieMap,
      csrfToken: rohan.csrfToken,
      extraHeaders: { "Idempotency-Key": `ret-create-2-${suffix}` },
      body: {
        reason: "CHANGE_OF_MIND",
        requestedResolution: "REFUND",
        items: [{ orderItemId: ordDeliver2ItemId, quantity: 1 }],
      },
    });
    assert(
      retCreate2.status === 200 && retCreate2.json?.id,
      `Shopper return 2 failed: ${retCreate2.text}`,
    );
    const ret2Id = retCreate2.json.id;

    // Order 6: Loomcraft delivered order -> Return 3 (cross-tenant isolation)
    const ordLoom = await placeShopperOrder(
      meeraLoom,
      [{ variantId: loomApronVar, quantity: 1 }],
      "COD",
    );
    const ordLoomItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordLoom.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: loomTenant,
      orderId: ordLoom.orderId,
      items: [{ orderItemId: ordLoomItemId, quantity: 1 }],
      action: "deliver",
    });
    const retCreateLoom = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "loomcraft.commerceos.local",
      origin: meeraLoom.origin,
      method: "POST",
      requestPath: `/api/v1/account/returns/orders/${ordLoom.orderId}`,
      cookieMap: meeraLoom.cookieMap,
      csrfToken: meeraLoom.csrfToken,
      extraHeaders: { "Idempotency-Key": `ret-create-loom-${suffix}` },
      body: {
        reason: "DAMAGED",
        requestedResolution: "REFUND",
        items: [{ orderItemId: ordLoomItemId, quantity: 1 }],
      },
    });
    assert(
      retCreateLoom.status === 200 && retCreateLoom.json?.id,
      `Loom return failed: ${retCreateLoom.text}`,
    );
    const retLoomId = retCreateLoom.json.id;

    assert(
      own.consoleErrors.length === 0 && own.pageErrors.length === 0,
      `Owner console/page errors: ${own.consoleErrors.join("; ")}`,
    );

    // 1. CATALOG role: blocked at /returns & 403 on return + cancellation endpoints
    const cat = await loginMerchantBrowser(browser, origin, emails.catalog, password);
    const catNav = cat.page.getByRole("navigation", { name: /merchant workspace navigation/i });
    assert(
      (await catNav.getByRole("link", { name: "Returns" }).count()) === 0,
      "CATALOG saw Returns link",
    );
    await cat.page.goto(`${origin}/returns`);
    await cat.page.getByText("Permission required").waitFor();
    cat.setAllowHttpError(true);
    const catListRet = await apiFetchInPage(cat.page, "/merchant/returns", kitTenant);
    const catGetRet = await apiFetchInPage(cat.page, `/merchant/returns/${ret1Id}`, kitTenant);
    const catGetCxl = await apiFetchInPage(
      cat.page,
      `/merchant/orders/${ordCancelApprove.orderId}/cancellation-requests`,
      kitTenant,
    );
    cat.setAllowHttpError(false);
    assert(
      catListRet.status === 403 && catGetRet.status === 403 && catGetCxl.status === 403,
      `Expected CATALOG 403 across endpoints, got ${catListRet.status}/${catGetRet.status}/${catGetCxl.status}`,
    );
    await cat.context.close();

    // 2. FULFILMENT role: can inspect /returns & /returns/:id (ORDER_FULFILMENT_VIEW), NO approve/reject/evidence/cancellations!
    const ful = await loginMerchantBrowser(browser, origin, emails.fulfilment, password);
    const fulRequests = [];
    ful.page.on("request", (r) => fulRequests.push(r.url()));
    await ful.page.goto(`${origin}/returns/${ret1Id}`);
    await ful.page
      .getByRole("heading", { level: 1, name: new RegExp(`Return ${ret1Id.slice(0, 8)}`) })
      .waitFor();
    await ful.page.getByText(/Approved evidence is hidden from fulfilment-only roles/i).waitFor();
    assert(
      (await ful.page.getByRole("button", { name: "Approve return" }).count()) === 0,
      "FULFILMENT saw Approve return",
    );
    assert(
      (await ful.page.getByRole("button", { name: "Open signed file" }).count()) === 0,
      "FULFILMENT saw download button",
    );
    await ful.page.goto(`${origin}/orders/${ordCancelApprove.orderId}`);
    await ful.page.getByText("Cancellation records restricted").waitFor();
    assert(
      !fulRequests.some((u) => u.includes("cancellation-requests")),
      "FULFILMENT unexpectedly queried cancellation-requests",
    );
    ful.setAllowHttpError(true);
    const fulApprRet = await apiFetchInPage(
      ful.page,
      `/merchant/returns/${ret1Id}/approve`,
      kitTenant,
      {
        method: "POST",
        body: { reason: "Unauthorized attempt" },
      },
    );
    const fulDlEv = await apiFetchInPage(
      ful.page,
      `/merchant/returns/evidence/${evClean.evidenceId}/download`,
      kitTenant,
    );
    const fulApprCxl = await apiFetchInPage(
      ful.page,
      `/merchant/cancellations/${shopperCancel2.json.id}/approve`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `ful-deny-${suffix}` },
        body: { reason: "Denied" },
      },
    );
    ful.setAllowHttpError(false);
    assert(
      fulApprRet.status === 403 && fulDlEv.status === 403 && fulApprCxl.status === 403,
      `Expected FULFILMENT 403 on approve/download/cancel-approve, got ${fulApprRet.status}/${fulDlEv.status}/${fulApprCxl.status}`,
    );
    assert(
      ful.consoleErrors.length === 0 && ful.pageErrors.length === 0,
      `FULFILMENT console errors: ${ful.consoleErrors.join("; ")}`,
    );
    await ful.context.close();

    // 3. FINANCE role: reads returns + downloads approved evidence, blocked from approving return/cancellation
    const fin = await loginMerchantBrowser(browser, origin, emails.finance, password);
    await fin.page.goto(`${origin}/returns/${ret1Id}`);
    await fin.page.getByRole("button", { name: "Open signed file" }).waitFor();
    assert(
      (await fin.page.getByRole("button", { name: "Approve return" }).count()) === 0,
      "FINANCE saw Approve return",
    );
    fin.setAllowHttpError(true);
    const finApprRet = await apiFetchInPage(
      fin.page,
      `/merchant/returns/${ret1Id}/approve`,
      kitTenant,
      {
        method: "POST",
        body: { reason: "Finance cannot approve returns" },
      },
    );
    const finApprCxl = await apiFetchInPage(
      fin.page,
      `/merchant/cancellations/${shopperCancel2.json.id}/approve`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `fin-deny-${suffix}` },
        body: { reason: "Denied" },
      },
    );
    fin.setAllowHttpError(false);
    assert(
      finApprRet.status === 403 && finApprCxl.status === 403,
      `Expected FINANCE 403 on return/cancel approve, got ${finApprRet.status}/${finApprCxl.status}`,
    );
    assert(
      fin.consoleErrors.length === 0 && fin.pageErrors.length === 0,
      `FINANCE console errors: ${fin.consoleErrors.join("; ")}`,
    );
    await fin.context.close();

    // 4. MANAGER full interactive workflows: Journey B (Prepaid recovery + Post-pack approve + reject) & Journey E (Returns + ClamAV evidence + cross-tenant)
    const mgr = await loginMerchantBrowser(browser, origin, emails.manager, password);
    await mgr.page.addInitScript(() => {
      window.__openedSignedUrls = [];
      window.open = (url) => {
        window.__openedSignedUrls.push(String(url));
        return null;
      };
    });

    // 4A. Journey B1: Pre-pack merchant cancel on captured PREPAID order -> RECOVERY_REQUIRED + durable obligation
    await mgr.page.goto(`${origin}/orders/${ordPrepaid.orderId}`);
    await mgr.page.getByRole("heading", { level: 1, name: ordPrepaid.orderNumber }).waitFor();
    await mgr.page.getByRole("button", { name: "Cancel order" }).click();
    const cxlDlg = mgr.page.getByRole("dialog", {
      name: new RegExp(`Cancel order ${ordPrepaid.orderNumber}`),
    });
    await cxlDlg
      .getByLabel(/Cancellation reason/i)
      .fill("Out of stock at garment grading — prepaid refund required");
    await cxlDlg.getByRole("button", { name: "Confirm cancellation" }).click();
    await cxlDlg.waitFor({ state: "hidden", timeout: 15000 });
    await mgr.page
      .getByText(/durable refund recovery obligation created/i)
      .waitFor({ timeout: 15000 });
    const prepaidOrderDbStatus = disposable(
      `SELECT status FROM orders WHERE id='${ordPrepaid.orderId}';`,
    );
    const prepaidRefundCount = Number(
      disposable(`SELECT count(*) FROM refunds WHERE order_id='${ordPrepaid.orderId}';`),
    );
    assert(
      prepaidOrderDbStatus === "CANCELLED" && prepaidRefundCount >= 1,
      `Expected prepaid order CANCELLED + durable refunds row, got status=${prepaidOrderDbStatus}, refunds=${prepaidRefundCount}`,
    );

    // 4B. Journey B2: Post-pack PENDING_REVIEW cancellation -> Approve via UI -> APPLIED
    await mgr.page.goto(`${origin}/orders/${ordCancelApprove.orderId}`);
    await mgr.page.getByRole("heading", { level: 1, name: ordCancelApprove.orderNumber }).waitFor();
    await mgr.page.getByRole("button", { name: "Approve cancellation" }).waitFor();
    const axeCancelOrder = await runFiveTagAxe(mgr.page, "order-cancellations-1440");
    await mgr.page.evaluate(() => window.scrollTo(0, 0));
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9e2-cancellations-order-desktop.png"),
      fullPage: true,
    });
    await mgr.page.getByRole("button", { name: "Approve cancellation" }).click();
    const apprCxlDlg = mgr.page.getByRole("dialog", { name: /Approve cancellation request/i });
    await apprCxlDlg
      .getByLabel(/Decision reason/i)
      .fill("Shipment still in warehouse; approved release");
    await apprCxlDlg.getByRole("button", { name: "Confirm approval" }).click();
    await apprCxlDlg.waitFor({ state: "hidden", timeout: 15000 });
    await mgr.page
      .getByText(/Cancellation request (APPROVED|APPLIED) updated/i)
      .waitFor({ timeout: 15000 });
    const cxl2DbStatus = disposable(
      `SELECT status FROM cancellation_requests WHERE id='${shopperCancel2.json.id}';`,
    );
    const ord2DbStatus = disposable(
      `SELECT status FROM orders WHERE id='${ordCancelApprove.orderId}';`,
    );
    assert(
      cxl2DbStatus === "APPLIED" && ord2DbStatus === "CANCELLED",
      `Expected cxl2 APPLIED & ord2 CANCELLED, got ${cxl2DbStatus}/${ord2DbStatus}`,
    );

    // 4C. Journey B3: Post-pack PENDING_REVIEW cancellation -> Reject via UI -> REJECTED & order stays PROCESSING
    await mgr.page.goto(`${origin}/orders/${ordCancelReject.orderId}`);
    await mgr.page.getByRole("button", { name: "Reject cancellation" }).waitFor();
    await mgr.page.getByRole("button", { name: "Reject cancellation" }).click();
    const rejCxlDlg = mgr.page.getByRole("dialog", { name: /Reject cancellation request/i });
    await rejCxlDlg.getByLabel(/Decision reason/i).fill("Courier handover already scheduled today");
    await rejCxlDlg.getByRole("button", { name: "Confirm rejection" }).click();
    await rejCxlDlg.waitFor({ state: "hidden", timeout: 15000 });
    await mgr.page.getByText(/Cancellation request REJECTED updated/i).waitFor();
    assert(
      disposable(
        `SELECT status FROM cancellation_requests WHERE id='${shopperCancel3.json.id}';`,
      ) === "REJECTED",
      "Expected cxl3 DB status REJECTED",
    );

    // 4D. Journey E: Returns Queue (/returns) + filters + responsive + 5-tag axe
    await mgr.page.goto(`${origin}/returns`);
    await mgr.page.getByRole("heading", { level: 1, name: "Returns" }).waitFor();
    await mgr.page.getByText(/1 clean, 1 scanning, 1 rejected/i).waitFor();
    const axeReturnsQueue = await runFiveTagAxe(mgr.page, "returns-queue-1440");
    await mgr.page.evaluate(() => window.scrollTo(0, 0));
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9e2-returns-queue-desktop.png"),
      fullPage: true,
    });
    await checkResponsiveWidths(
      mgr.page,
      "returns-queue",
      path.join(evidenceDir, "9e2-returns-mobile-390.png"),
    );

    // Reject Return 2 via UI
    await mgr.page.goto(`${origin}/returns/${ret2Id}`);
    await mgr.page
      .getByRole("heading", { level: 1, name: new RegExp(`Return ${ret2Id.slice(0, 8)}`) })
      .waitFor();
    await mgr.page.getByRole("button", { name: "Reject return" }).click();
    const rejRetDlg = mgr.page.getByRole("dialog", { name: /Reject return request/i });
    await rejRetDlg
      .getByLabel(/Decision reason/i)
      .fill("Customer change of mind outside promotional seal policy");
    await rejRetDlg.getByRole("button", { name: "Confirm rejection" }).click();
    await rejRetDlg.waitFor({ state: "hidden", timeout: 15000 });
    assert(
      disposable(`SELECT status FROM return_requests WHERE id='${ret2Id}';`) === "REJECTED",
      "Return 2 not REJECTED",
    );

    // 4E. Return 1 Detail & Evidence Security (APPROVED downloadable, EICAR REJECTED + PENDING_SCAN blocked, zero quarantineKey!)
    await mgr.page.goto(`${origin}/returns/${ret1Id}`);
    await mgr.page.getByRole("button", { name: "Open signed file" }).waitFor();
    const openFileBtns = await mgr.page.getByRole("button", { name: "Open signed file" }).count();
    const previewBtns = await mgr.page.getByRole("button", { name: "Preview image" }).count();
    assert(
      openFileBtns === 1 && previewBtns === 1,
      `Expected exactly 1 clean evidence download & preview button, got ${openFileBtns}/${previewBtns}`,
    );
    await mgr.page.getByText("Security scan pending").waitFor();
    await mgr.page.getByText(/Rejected by security validation or malware scan/i).waitFor();

    const domText = await mgr.page.evaluate(() => document.body.innerText);
    assert(!domText.includes("quarantine/"), "Forbidden quarantine object key leaked into DOM!");

    // Inline preview + fresh signed MinIO URL fetch byte-exact check
    await mgr.page.getByRole("button", { name: "Preview image" }).click();
    await mgr.page
      .getByRole("img", { name: /Approved return evidence/i })
      .waitFor({ timeout: 15000 });
    await mgr.page.waitForFunction(
      () => {
        const img = document.querySelector('img[alt*="Approved return evidence"]');
        return img instanceof HTMLImageElement && img.complete && img.naturalWidth > 0;
      },
      { timeout: 15000 },
    );

    await mgr.page.getByRole("button", { name: "Open signed file" }).click();
    await mgr.page.waitForFunction(() => window.__openedSignedUrls.length === 1);
    const signedUrl = await mgr.page.evaluate(() => window.__openedSignedUrls[0]);
    const dlRes = await fetch(signedUrl);
    assert(dlRes.status === 200, `Signed evidence MinIO fetch failed (${dlRes.status})`);
    const dlBytes = Buffer.from(await dlRes.arrayBuffer());
    assert(dlBytes.equals(TINY_PNG), "Downloaded MinIO evidence bytes did not match original PNG!");

    const storageCount = await mgr.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageCount === 0, `Expected 0 Web Storage entries, got ${storageCount}`);

    const axeReturnDetail = await runFiveTagAxe(mgr.page, "return-detail-evidence-1440");
    await mgr.page.evaluate(() => window.scrollTo(0, 0));
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9e2-return-detail-evidence.png"),
      fullPage: true,
    });
    await checkResponsiveWidths(mgr.page, "return-detail");

    // Approve Return 1 + verify DB APPROVED & capture modal screenshot + 5-tag axe on modal
    await mgr.page.getByRole("button", { name: "Approve return" }).click();
    const apprRetDlg = mgr.page.getByRole("dialog", { name: /Approve return request/i });
    await apprRetDlg
      .getByLabel(/Decision reason/i)
      .fill("Verified photographic defect; return authorized");
    const axeApproveModal = await runFiveTagAxe(mgr.page, "return-approve-modal-1440");
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9e2-return-review-modal.png"),
      fullPage: false,
    });
    await apprRetDlg.getByRole("button", { name: "Confirm approval" }).click();
    await apprRetDlg.waitFor({ state: "hidden", timeout: 15000 });
    await mgr.page.getByText(/transitioned to APPROVED/i).waitFor({ timeout: 15000 });
    assert(
      disposable(`SELECT status FROM return_requests WHERE id='${ret1Id}';`) === "APPROVED",
      "Return 1 not APPROVED",
    );

    // Cross-tenant probe against Loomcraft return -> 404
    mgr.setAllowHttpError(true);
    const crossRetRes = await apiFetchInPage(mgr.page, `/merchant/returns/${retLoomId}`, kitTenant);
    assert(
      crossRetRes.status === 404,
      `Expected cross-tenant return 404, got ${crossRetRes.status}`,
    );
    await mgr.page.goto(`${origin}/returns/${retLoomId}`);
    await mgr.page.getByRole("heading", { level: 1, name: "Return not found" }).waitFor();
    mgr.setAllowHttpError(false);

    assert(
      mgr.consoleErrors.length === 0 && mgr.pageErrors.length === 0,
      `Manager console/page errors: ${mgr.consoleErrors.join("; ")} / ${mgr.pageErrors.join("; ")}`,
    );
    await mgr.context.close();

    // 5. OWNER multi-workspace switch verification: Kitroom <-> Loomcraft isolation on /returns
    await own.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Returns" })
      .click();
    await own.page.getByRole("heading", { level: 1, name: "Returns" }).waitFor();
    await own.page.getByText(ret1Id.slice(0, 8)).waitFor();
    assert(
      (await own.page.getByText(retLoomId.slice(0, 8)).count()) === 0,
      "Kitroom leaked Loomcraft return!",
    );

    await own.page.getByRole("button", { name: /Switch workspace/i }).click();
    await own.page.getByRole("menuitemradio", { name: /Loomcraft/i }).click();
    await own.page.getByText(retLoomId.slice(0, 8)).waitFor({ timeout: 15000 });
    assert(
      (await own.page.getByText(ret1Id.slice(0, 8)).count()) === 0,
      "Loomcraft retained stale Kitroom return!",
    );
    assert(
      own.consoleErrors.length === 0 && own.pageErrors.length === 0,
      `Workspace switch console errors: ${own.consoleErrors.join("; ")}`,
    );
    await own.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9E.2 live acceptance!",
    );

    const summary = {
      marker: "LIVE_9E2_CANCELLATIONS_RETURNS_EVIDENCE_OK",
      orders: {
        prepaidCanceledOrderId: ordPrepaid.orderId,
        prepaidRefundObligations: prepaidRefundCount,
        postPackApproveOrderId: ordCancelApprove.orderId,
        postPackApproveStatus: cxl2DbStatus,
        postPackRejectOrderId: ordCancelReject.orderId,
      },
      returns: {
        approvedReturnId: ret1Id,
        rejectedReturnId: ret2Id,
        loomcraftIsolatedReturnId: retLoomId,
      },
      clamavEvidence: {
        cleanEvidenceId: evClean.evidenceId,
        cleanCompleteStatus: evClean.completeStatus,
        cleanBytesVerified: dlBytes.equals(TINY_PNG),
        eicarEvidenceId: evEicar.evidenceId,
        eicarCompleteStatus: evEicar.completeStatus,
        eicarDbStatus: disposable(
          `SELECT status FROM return_evidence WHERE id='${evEicar.evidenceId}';`,
        ),
        pendingEvidenceId: evPending.evidenceId,
        pendingDbStatus: disposable(
          `SELECT status FROM return_evidence WHERE id='${evPending.evidenceId}';`,
        ),
      },
      rbac: {
        catalog: [catListRet.status, catGetRet.status, catGetCxl.status],
        fulfilment: [fulApprRet.status, fulDlEv.status, fulApprCxl.status],
        finance: [finApprRet.status, finApprCxl.status],
        crossTenantReturnStatus: crossRetRes.status,
      },
      axeChecks: [axeCancelOrder, axeReturnsQueue, axeReturnDetail, axeApproveModal],
      widthsChecked: widths,
      webStorageLength: storageCount,
      persistentBefore,
      persistentAfter,
    };

    fs.writeFileSync(
      path.join(evidenceDir, "9e2-cancellations-returns-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9E2_CANCELLATIONS_RETURNS_EVIDENCE_OK");
    console.log(JSON.stringify(summary, null, 2));
  } finally {
    if (browser) await browser.close();
    if (stack?.server) await new Promise((resolve) => stack.server.close(resolve));
    if (stack?.mockRazorpay) await stack.mockRazorpay.close();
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
