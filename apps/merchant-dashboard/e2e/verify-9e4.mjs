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
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9e");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

function decodeBase32(input) {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  const cleaned = input.replace(/=+$/g, "").replace(/\s+/g, "").toUpperCase();
  let bits = "";
  for (const ch of cleaned) {
    const idx = alphabet.indexOf(ch);
    if (idx < 0) throw new Error(`Invalid base32 char: ${ch}`);
    bits += idx.toString(2).padStart(5, "0");
  }
  const bytes = [];
  for (let i = 0; i + 8 <= bits.length; i += 8) {
    bytes.push(Number.parseInt(bits.slice(i, i + 8), 2));
  }
  return Buffer.from(bytes);
}

function generateTotp(base32Secret, timestampMs = Date.now()) {
  const key = decodeBase32(base32Secret);
  const counter = Math.floor(timestampMs / 1000 / 30);
  const buf = Buffer.alloc(8);
  buf.writeBigUInt64BE(BigInt(counter), 0);
  const hmac = crypto.createHmac("sha1", key).update(buf).digest();
  const offset = hmac[hmac.length - 1] & 0x0f;
  const code =
    (((hmac[offset] & 0x7f) << 24) |
      ((hmac[offset + 1] & 0xff) << 16) |
      ((hmac[offset + 2] & 0xff) << 8) |
      (hmac[offset + 3] & 0xff)) %
    1_000_000;
  return String(code).padStart(6, "0");
}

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
    if (hasOverflow) overflowWidths.push(`${label}@${width}`);
    if (width === 390 && mobileScreenshotPath) {
      await page.evaluate(() => window.scrollTo(0, 0));
      await page.screenshot({ path: mobileScreenshotPath, fullPage: true });
    }
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  assert(overflowWidths.length === 0, `Horizontal overflow detected: ${overflowWidths.join(", ")}`);
  return overflowWidths;
}

function readVariantInv(variantId) {
  const row = disposable(
    `SELECT COALESCE(sum(on_hand),0) || '|' || COALESCE(sum(reserved),0) || '|' || COALESCE(sum(allocated),0) || '|' || COALESCE(sum(quarantine),0)
     FROM inventory_items WHERE variant_id='${variantId}';`,
  );
  const [onHand, reserved, allocated, quarantine] = row.split("|").map(Number);
  return { onHand, reserved, allocated, quarantine };
}

async function loginMerchantAndCaptureMfaSecret(browser, origin, email, password) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await context.newPage();
  const consoleErrors = [];
  const pageErrors = [];
  let allowHttpError = false;
  page.on("console", (msg) => {
    if (msg.type() === "error" && !allowHttpError) consoleErrors.push(msg.text());
  });
  page.on("pageerror", (err) => pageErrors.push(err.message));
  const setAllowHttpError = (v) => {
    allowHttpError = v;
  };

  await page.goto(`${origin}/auth/login`);
  await page.getByLabel("Work email").fill(email);
  await page.getByLabel("Password", { exact: true }).fill(password);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  await page
    .getByRole("button", { name: /start authenticator setup/i })
    .waitFor({ timeout: 15000 });
  await page.getByRole("button", { name: /start authenticator setup/i }).click();
  await page.getByRole("heading", { level: 1, name: /scan authenticator qr code/i }).waitFor();
  const secretInMemory = (await page.locator("code").textContent())?.trim() ?? "";
  assert(secretInMemory.length >= 16, "Missing TOTP setup key");
  await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
  await page.getByLabel(/6-digit verification code/i).fill(generateTotp(secretInMemory));
  await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
  await page.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
  await page.getByLabel(/i have saved these recovery codes/i).check();
  await page.getByRole("button", { name: /finish & open workspace/i }).click();
  await page.getByRole("heading", { name: /merchant workspace/i }).waitFor({ timeout: 15000 });
  return { context, page, consoleErrors, pageErrors, setAllowHttpError, mfaSecret: secretInMemory };
}

function expireMfaWindow(email) {
  disposable(
    `UPDATE merchant_sessions SET mfa_verified_at = now() - interval '20 minutes'
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${email}');
     UPDATE merchant_mfa_factors SET last_verified_step = GREATEST(0, last_verified_step - 5)
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${email}');`,
  );
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9e4-${suffix}@commerceos.example`,
    finance: `fin-9e4-${suffix}@commerceos.example`,
    fulfilment: `ful-9e4-${suffix}@commerceos.example`,
    loomOwner: `loom-9e4-${suffix}@commerceos.example`,
  };

  let stack;
  let browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableOrdersStack({
      withMinio: true,
      withRazorpay: true,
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
    assert(base64Secret, "Missing COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET");

    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const shellInfo = disposable(
      `SELECT pv.id || '|' || pv.product_id || '|' || pv.price_paise
       FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id
       WHERE t.slug='kitroom' AND pv.sku='KR-MTSJ-M' LIMIT 1;`,
    );
    const [kitShellMVar, shellProdId, shellPriceRaw] = shellInfo.split("|");
    const shellPricePaise = Number(shellPriceRaw);
    const sibInfo = disposable(
      `SELECT pv.id || '|' || pv.version FROM product_variants pv
       WHERE pv.product_id='${shellProdId}' AND pv.sku='KR-MTSJ-L' LIMIT 1;`,
    );
    const [kitShellLVar, kitShellLVer] = sibInfo.split("|");
    const kitLocId = disposable(
      `SELECT id FROM stock_locations WHERE tenant_id='${kitTenant}' AND active=true LIMIT 1;`,
    );

    disposable(
      `UPDATE inventory_items SET on_hand = 100, quarantine = 0 WHERE variant_id IN ('${kitShellMVar}','${kitShellLVar}');`,
    );

    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Store Owner");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Ops");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Fulfilment Ops");
    await registerMerchantUser(apiOrigin, origin, emails.loomOwner, password, "Loom Owner");

    disposable(
      `UPDATE merchant_users SET verified_at = now()
       WHERE normalized_email IN ('${emails.owner}','${emails.finance}','${emails.fulfilment}','${emails.loomOwner}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),
         CASE normalized_email WHEN '${emails.loomOwner}' THEN '${loomTenant}'::uuid ELSE '${kitTenant}'::uuid END,
         id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.loomOwner}' THEN 'OWNER'
           WHEN '${emails.finance}' THEN 'FINANCE'
           ELSE 'FULFILMENT'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users
       WHERE normalized_email IN ('${emails.owner}','${emails.finance}','${emails.fulfilment}','${emails.loomOwner}');`,
    );

    const asha = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Asha Refunds ${suffix}`,
      email: `asha.ref.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });

    // Setup owner browser: configure test Razorpay, align KR-MTSJ-L price for fallback exchange, create 4 orders
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password);
    const patchRes = await apiFetchInPage(
      own.page,
      `/merchant/products/${shellProdId}/variants/${kitShellLVar}`,
      kitTenant,
      {
        method: "PATCH",
        extraHeaders: { "If-Match": `"${kitShellLVer}"` },
        body: { pricePaise: shellPricePaise },
      },
    );
    assert(patchRes.status === 200, `Price align KR-MTSJ-L failed: ${patchRes.text}`);

    // Order A: Prepaid high-value (qty 2 x 329900 + shipping >= 659800 paise) -> Journeys I, K (₹5,000 MFA), J (concurrency), Credit Note PDF
    const ordA = await placeShopperOrder(
      asha,
      [{ variantId: kitShellMVar, quantity: 2 }],
      "PREPAID",
    );
    await configureTestRazorpayAndCaptureOrder({
      ownerPage: own.page,
      tenantId: kitTenant,
      shopper: asha,
      orderId: ordA.orderId,
      mockRazorpay: stack.mockRazorpay,
      configureConnection: true,
    });
    const ordAItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordA.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordA.orderId,
      items: [{ orderItemId: ordAItemId, quantity: 2 }],
      action: "deliver",
    });

    // Order B: Prepaid Return -> Approve -> Receipt -> Inspect -> Refund Obligation (Journey H)
    const ordB = await placeShopperOrder(
      asha,
      [{ variantId: kitShellMVar, quantity: 1 }],
      "PREPAID",
    );
    await configureTestRazorpayAndCaptureOrder({
      ownerPage: own.page,
      tenantId: kitTenant,
      shopper: asha,
      orderId: ordB.orderId,
      mockRazorpay: stack.mockRazorpay,
      configureConnection: false,
    });
    const ordBItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordB.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordB.orderId,
      items: [{ orderItemId: ordBItemId, quantity: 1 }],
      action: "deliver",
    });
    const retBRes = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: asha.origin,
      method: "POST",
      requestPath: `/api/v1/account/returns/orders/${ordB.orderId}`,
      cookieMap: asha.cookieMap,
      csrfToken: asha.csrfToken,
      extraHeaders: { "Idempotency-Key": `ret-b-${suffix}` },
      body: {
        reason: "DEFECTIVE",
        requestedResolution: "REFUND",
        items: [{ orderItemId: ordBItemId, quantity: 1 }],
      },
    });
    assert(retBRes.status === 200 && retBRes.json?.id, `retB failed: ${retBRes.text}`);
    const retBId = retBRes.json.id;
    const retBItemId = retBRes.json.items[0].id;
    await apiFetchInPage(own.page, `/merchant/returns/${retBId}/approve`, kitTenant, {
      method: "POST",
      body: { reason: "Approved for inspection" },
    });
    await apiFetchInPage(own.page, `/merchant/returns/${retBId}/receive`, kitTenant, {
      method: "POST",
      body: {
        returnItemId: retBItemId,
        stockLocationId: kitLocId,
        quantity: 1,
        operationKey: `recv-b-${suffix}`,
      },
    });
    await apiFetchInPage(own.page, `/merchant/returns/${retBId}/inspect`, kitTenant, {
      method: "POST",
      body: {
        returnItemId: retBItemId,
        stockLocationId: kitLocId,
        restockQuantity: 1,
        quarantineQuantity: 0,
        reason: "Restockable defect return for refund test",
        operationKey: `insp-b-${suffix}`,
      },
    });

    // Order C: Prepaid Exchange Fallback (Journey M)
    const ordC = await placeShopperOrder(
      asha,
      [{ variantId: kitShellMVar, quantity: 1 }],
      "PREPAID",
    );
    await configureTestRazorpayAndCaptureOrder({
      ownerPage: own.page,
      tenantId: kitTenant,
      shopper: asha,
      orderId: ordC.orderId,
      mockRazorpay: stack.mockRazorpay,
      configureConnection: false,
    });
    const ordCItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordC.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordC.orderId,
      items: [{ orderItemId: ordCItemId, quantity: 1 }],
      action: "deliver",
    });
    const retCRes = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: asha.origin,
      method: "POST",
      requestPath: `/api/v1/account/returns/orders/${ordC.orderId}`,
      cookieMap: asha.cookieMap,
      csrfToken: asha.csrfToken,
      extraHeaders: { "Idempotency-Key": `ret-c-${suffix}` },
      body: {
        reason: "INCORRECT_ITEM",
        requestedResolution: "EXCHANGE",
        items: [{ orderItemId: ordCItemId, quantity: 1 }],
      },
    });
    assert(retCRes.status === 200 && retCRes.json?.id, `retC failed: ${retCRes.text}`);
    const retCId = retCRes.json.id;
    const retCItemId = retCRes.json.items[0].id;
    await apiFetchInPage(own.page, `/merchant/returns/${retCId}/approve`, kitTenant, {
      method: "POST",
      body: { reason: "Approved exchange" },
    });
    await apiFetchInPage(own.page, `/merchant/returns/${retCId}/receive`, kitTenant, {
      method: "POST",
      body: {
        returnItemId: retCItemId,
        stockLocationId: kitLocId,
        quantity: 1,
        operationKey: `recv-c-${suffix}`,
      },
    });
    await apiFetchInPage(own.page, `/merchant/returns/${retCId}/inspect`, kitTenant, {
      method: "POST",
      body: {
        returnItemId: retCItemId,
        stockLocationId: kitLocId,
        restockQuantity: 1,
        quarantineQuantity: 0,
        reason: "Inspected before fallback exchange",
        operationKey: `insp-c-${suffix}`,
      },
    });
    disposable(
      `UPDATE inventory_items SET on_hand = reserved + allocated WHERE variant_id = '${kitShellLVar}';`,
    );
    const exchFallbackRes = await apiFetchInPage(
      own.page,
      `/merchant/returns/${retCId}/exchange`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `exch-c-${suffix}` },
        body: {
          returnItemId: retCItemId,
          targetVariantId: kitShellLVar,
          quantity: 1,
        },
      },
    );
    assert(
      exchFallbackRes.status === 200 &&
        JSON.parse(exchFallbackRes.text).status === "STOCK_UNAVAILABLE_REFUND_FALLBACK",
      `Expected fallback exchange, got ${exchFallbackRes.status} ${exchFallbackRes.text}`,
    );

    // Order D: COD Order (Journey L: blocked while DUE -> cash collect -> offline BANK_TRANSFER refund)
    const ordD = await placeShopperOrder(asha, [{ variantId: kitShellMVar, quantity: 1 }], "COD");
    const ordDItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordD.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordD.orderId,
      items: [{ orderItemId: ordDItemId, quantity: 1 }],
      action: "deliver",
    });

    await own.context.close();

    // 1. FINANCE user with REAL enrolled TOTP MFA!
    const fin = await loginMerchantAndCaptureMfaSecret(browser, origin, emails.finance, password);
    const finSecret = fin.mfaSecret;

    // Navigate to Order A (Prepaid high-value)
    await fin.page.goto(`${origin}/orders/${ordA.orderId}`);
    const issueBtn = await fin.page.getByRole("button", { name: "Issue refund" });
    await issueBtn.waitFor({ timeout: 15000 });

    // Read funding ceiling from API
    const sumInitRes = await apiFetchInPage(
      fin.page,
      `/merchant/orders/${ordA.orderId}/refunds`,
      kitTenant,
    );
    const sumInit = JSON.parse(sumInitRes.text);
    const fundingCeiling = sumInit.fundingCeilingPaise;
    assert(fundingCeiling >= 600_000, `Expected Order A funding >= 600000, got ${fundingCeiling}`);

    // Journey I step 1: ₹1,000.00 partial refund BELOW ₹5,000 threshold succeeds even with expired MFA!
    expireMfaWindow(emails.finance);
    await fin.page.reload();
    await issueBtn.waitFor({ timeout: 15000 });
    await issueBtn.click();
    const dlg1 = fin.page.getByRole("dialog", { name: /Issue prepaid gateway refund/i });
    await dlg1.getByLabel(/Refund amount \(INR\)/i).fill("1000.00");
    await dlg1
      .getByLabel(/Audit reason note/i)
      .fill("Initial partial refund below 5k MFA threshold");
    const axeRefundDlg = await runFiveTagAxe(fin.page, "refund-dialog-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9e4-refund-dialog.png"),
      fullPage: false,
    });
    await dlg1.getByRole("button", { name: "Submit refund" }).click();
    await dlg1.waitFor({ state: "hidden", timeout: 15000 });
    await fin.page.getByText(/recorded cleanly/i).waitFor({ timeout: 15000 });

    // Journey K: Exact ₹5,000.00 boundary with expired MFA -> direct API returns 403 MFA_STEP_UP_REQUIRED; UI opens TOTP step-up!
    expireMfaWindow(emails.finance);
    await fin.page.reload();
    await issueBtn.waitFor({ timeout: 15000 });
    fin.setAllowHttpError(true);
    const mfaProbe = await apiFetchInPage(
      fin.page,
      `/merchant/orders/${ordA.orderId}/refunds`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `mfa-probe-${suffix}` },
        body: {
          refundChannel: "GATEWAY",
          amountPaise: 500000,
          reasonCode: "SERVICE_ADJUSTMENT",
          reason: "Should require step-up MFA",
        },
      },
    );
    fin.setAllowHttpError(false);
    assert(
      mfaProbe.status === 403 && JSON.parse(mfaProbe.text).code === "MFA_STEP_UP_REQUIRED",
      `Expected 403 MFA_STEP_UP_REQUIRED for ₹5,000.00, got ${mfaProbe.status} ${mfaProbe.text}`,
    );

    await issueBtn.click();
    const dlg2 = fin.page.getByRole("dialog", { name: /Issue prepaid gateway refund/i });
    await dlg2.getByLabel(/Refund amount \(INR\)/i).fill("5000.00");
    await dlg2.getByLabel(/Audit reason note/i).fill("Exact 5000 MFA step-up refund");
    await dlg2.getByRole("button", { name: /Verify MFA & submit refund/i }).click();
    const mfaDlg = fin.page.getByRole("dialog", { name: /Verify your identity/i });
    await mfaDlg.waitFor({ timeout: 10000 });
    const axeMfaDlg = await runFiveTagAxe(fin.page, "mfa-step-up-dialog-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9e4-refund-step-up-mfa.png"),
      fullPage: false,
    });
    const freshTotp = generateTotp(finSecret);
    await mfaDlg.getByLabel(/6-digit authenticator code/i).fill(freshTotp);
    await mfaDlg.getByRole("button", { name: /Verify & continue/i }).click();
    await dlg2.waitFor({ state: "hidden", timeout: 15000 });
    await fin.page.getByText(/₹5,000\.00 recorded cleanly/i).waitFor({ timeout: 15000 });

    // Journey J: Concurrent refund-cap protection — two competing requests each asking full remaining balance!
    const remAfterTwo = fundingCeiling - 600_000;
    assert(
      remAfterTwo > 0,
      `Expected positive remainder after ₹6,000 refunded, got ${remAfterTwo}`,
    );
    fin.setAllowHttpError(true);
    const [race1, race2] = await fin.page.evaluate(
      async ({ oId, tenant, amt, sfx }) => {
        const s = await (await fetch("/api/v1/auth/session", { credentials: "include" })).json();
        const send = (k) =>
          fetch(`/api/v1/merchant/orders/${oId}/refunds`, {
            method: "POST",
            credentials: "include",
            headers: {
              "Content-Type": "application/json",
              "X-Tenant-Id": tenant,
              "X-CSRF-Token": s.csrfToken,
              "Idempotency-Key": k,
            },
            body: JSON.stringify({
              refundChannel: "GATEWAY",
              amountPaise: amt,
              reasonCode: "SERVICE_ADJUSTMENT",
              reason: "Competing refund race",
            }),
          }).then(async (r) => ({ status: r.status, text: await r.text() }));
        return Promise.all([send(`race-1-${sfx}`), send(`race-2-${sfx}`)]);
      },
      { oId: ordA.orderId, tenant: kitTenant, amt: remAfterTwo, sfx: suffix },
    );
    fin.setAllowHttpError(false);
    const raceStatuses = [race1.status, race2.status].sort((a, b) => a - b);
    assert(
      raceStatuses[0] === 200 && raceStatuses[1] >= 400,
      `Expected one 200 and one rejection in refund race, got ${JSON.stringify(raceStatuses)}`,
    );

    const sumFinal = JSON.parse(
      (await apiFetchInPage(fin.page, `/merchant/orders/${ordA.orderId}/refunds`, kitTenant)).text,
    );
    assert(
      sumFinal.committedRefundPaise === fundingCeiling && sumFinal.remainingRefundablePaise === 0,
      `Cumulative refund mismatch after race: committed=${sumFinal.committedRefundPaise} ceiling=${fundingCeiling} rem=${sumFinal.remainingRefundablePaise}`,
    );

    // Reload Order A and capture cumulative breakdown + credit notes + verify real PDF bytes!
    await fin.page.reload();
    await fin.page.getByText("Credit notes & invoice reconciliation").waitFor({ timeout: 15000 });
    const cnList = JSON.parse(
      (await apiFetchInPage(fin.page, `/merchant/orders/${ordA.orderId}/credit-notes`, kitTenant))
        .text,
    );
    assert(
      cnList.creditNotes?.length >= 2,
      `Expected >= 2 credit notes on Order A, got ${cnList.creditNotes?.length}`,
    );
    assert(
      cnList.totalCreditedPaise === fundingCeiling && cnList.remainingCreditablePaise === 0,
      `Credit note total mismatch: credited=${cnList.totalCreditedPaise} ceiling=${fundingCeiling}`,
    );
    const firstCnId = cnList.creditNotes[0].id;
    const cnDownloadMeta = JSON.parse(
      (await apiFetchInPage(fin.page, `/merchant/credit-notes/${firstCnId}`, kitTenant)).text,
    );
    assert(cnDownloadMeta.downloadUrl, "Missing signed downloadUrl for credit note");
    const pdfRes = await fetch(cnDownloadMeta.downloadUrl);
    assert(pdfRes.status === 200, `Expected credit note PDF 200, got ${pdfRes.status}`);
    const pdfBytes = Buffer.from(await pdfRes.arrayBuffer());
    assert(
      pdfBytes.subarray(0, 5).toString("utf8") === "%PDF-",
      "Credit note download is not a valid PDF",
    );

    const refundsRegion = fin.page.getByRole("region", { name: "Refunds and balance capacity" });
    await refundsRegion.scrollIntoViewIfNeeded();
    const axeOrderRefunds = await runFiveTagAxe(fin.page, "order-refunds-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9e4-cumulative-refund-breakdown.png"),
      fullPage: true,
    });
    await checkResponsiveWidths(
      fin.page,
      "order-refunds-9e4",
      path.join(evidenceDir, "9e4-refund-mobile.png"),
    );

    // Journey H: Return-linked refund on Order B — verify inventory UNCHANGED by refund!
    const invBBefore = readVariantInv(kitShellMVar);
    await fin.page.goto(`${origin}/orders/${ordB.orderId}#refunds`);
    await issueBtn.waitFor({ timeout: 15000 });
    await issueBtn.click();
    const dlgB = fin.page.getByRole("dialog", { name: /Issue prepaid gateway refund/i });
    await dlgB.getByLabel(/Audit reason note/i).fill("Refund after QC restock inspection");
    await dlgB.getByRole("button", { name: "Submit refund" }).click();
    await dlgB.waitFor({ state: "hidden", timeout: 15000 });
    await fin.page.getByText(/recorded cleanly/i).waitFor({ timeout: 15000 });
    const invBAfter = readVariantInv(kitShellMVar);
    assert(
      invBAfter.onHand === invBBefore.onHand && invBAfter.quarantine === invBBefore.quarantine,
      `Refund mutated inventory! before=${JSON.stringify(invBBefore)} after=${JSON.stringify(invBAfter)}`,
    );

    // Journey M: Exchange fallback refund on Order C!
    await fin.page.goto(`${origin}/orders/${ordC.orderId}#refunds`);
    await issueBtn.waitFor({ timeout: 15000 });
    await issueBtn.click();
    const dlgC = fin.page.getByRole("dialog", { name: /Issue prepaid gateway refund/i });
    await dlgC.getByLabel(/Audit reason note/i).fill("Resolve STOCK_UNAVAILABLE_REFUND_FALLBACK");
    await dlgC.getByRole("button", { name: "Submit refund" }).click();
    await dlgC.waitFor({ state: "hidden", timeout: 15000 });
    await fin.page.getByText(/recorded cleanly/i).waitFor({ timeout: 15000 });

    // Journey L: COD Order D — blocked while DUE -> cash collect -> offline BANK_TRANSFER refund -> COD remains COLLECTED!
    await fin.page.goto(`${origin}/orders/${ordD.orderId}#refunds`);
    await fin.page
      .getByText(/COD refunds require COLLECTED or RECONCILED/i)
      .waitFor({ timeout: 15000 });
    assert(await issueBtn.isDisabled(), "Expected Issue refund disabled while COD is DUE");
    const codSumRes = JSON.parse(
      (await apiFetchInPage(fin.page, `/merchant/orders/${ordD.orderId}/cod-collection`, kitTenant))
        .text,
    );
    const collectRes = await apiFetchInPage(
      fin.page,
      `/merchant/orders/${ordD.orderId}/cod-collect`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `cod-col-${suffix}` },
        body: {
          collectedAmountPaise: codSumRes.expectedAmountPaise,
          currency: "INR",
          collectionSource: "COURIER",
          collectionEvidence: "Manifest 9E4-COD",
        },
      },
    );
    assert(collectRes.status === 200, `COD collect failed: ${collectRes.text}`);
    await fin.page.reload();
    await fin.page.getByRole("button", { name: "Issue refund" }).waitFor({ timeout: 15000 });
    assert(!(await issueBtn.isDisabled()), "Expected Issue refund enabled after COD COLLECTED");
    await issueBtn.click();
    const dlgD = fin.page.getByRole("dialog", { name: /Issue offline COD refund/i });
    await dlgD.getByLabel(/Refund source mode/i).selectOption("ORDER_ADJUSTMENT");
    await dlgD.getByLabel(/Refund amount \(INR\)/i).fill("500.00");
    await dlgD.getByLabel(/Payout ref \(UTR \/ UPI\)/i).fill(`UTR-9E4-COD-${suffix}`);
    await dlgD.getByLabel(/Audit reason note/i).fill("Offline partial COD refund");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9e4-cod-refund.png"),
      fullPage: false,
    });
    await dlgD.getByRole("button", { name: "Submit refund" }).click();
    await dlgD.waitFor({ state: "hidden", timeout: 15000 });
    await fin.page.getByText(/₹500\.00 recorded cleanly/i).waitFor({ timeout: 15000 });
    const codAfterStatus = disposable(
      `SELECT status FROM cod_collections WHERE order_id='${ordD.orderId}' LIMIT 1;`,
    );
    assert(
      codAfterStatus === "COLLECTED",
      `Expected COD status to stay COLLECTED independently, got ${codAfterStatus}`,
    );

    const storageLen = await fin.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Expected empty Web Storage, got ${storageLen}`);
    assert(
      fin.consoleErrors.length === 0 && fin.pageErrors.length === 0,
      `Finance console/page errors: ${fin.consoleErrors.join("; ")} / ${fin.pageErrors.join("; ")}`,
    );
    await fin.context.close();

    // 2. FULFILMENT RBAC check: ZERO refund/credit-note calls + 403 direct API denials
    const ful = await loginMerchantBrowser(browser, origin, emails.fulfilment, password);
    const fulRequests = [];
    ful.page.on("request", (req) => fulRequests.push(req.url()));
    await ful.page.goto(`${origin}/orders/${ordA.orderId}`);
    await ful.page.getByText("Refunds restricted").waitFor({ timeout: 15000 });
    assert(
      !fulRequests.some((u) => u.includes("/refunds") || u.includes("/credit-notes")),
      "FULFILMENT unexpectedly hit /refunds or /credit-notes",
    );
    ful.setAllowHttpError(true);
    const fulRefGet = await apiFetchInPage(
      ful.page,
      `/merchant/orders/${ordA.orderId}/refunds`,
      kitTenant,
    );
    const fulRefPost = await apiFetchInPage(
      ful.page,
      `/merchant/orders/${ordA.orderId}/refunds`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `ful-deny-${suffix}` },
        body: {
          refundChannel: "GATEWAY",
          amountPaise: 100,
          reasonCode: "OTHER",
          reason: "Should fail 403",
        },
      },
    );
    const fulCnGet = await apiFetchInPage(
      ful.page,
      `/merchant/credit-notes/${firstCnId}`,
      kitTenant,
    );
    ful.setAllowHttpError(false);
    assert(
      fulRefGet.status === 403 && fulRefPost.status === 403 && fulCnGet.status === 403,
      `Expected FULFILMENT 403 matrix, got ${fulRefGet.status}/${fulRefPost.status}/${fulCnGet.status}`,
    );
    await ful.context.close();

    // 3. Cross-tenant Loomcraft isolation: 404 on Kitroom refund summary & credit note PDF
    const loom = await loginMerchantBrowser(browser, origin, emails.loomOwner, password);
    loom.setAllowHttpError(true);
    const crossRef = await apiFetchInPage(
      loom.page,
      `/merchant/orders/${ordA.orderId}/refunds`,
      loomTenant,
    );
    const crossCn = await apiFetchInPage(
      loom.page,
      `/merchant/credit-notes/${firstCnId}`,
      loomTenant,
    );
    loom.setAllowHttpError(false);
    assert(
      crossRef.status === 404 && crossCn.status === 404,
      `Expected Loomcraft 404 cross-tenant isolation, got ${crossRef.status}/${crossCn.status}`,
    );
    await loom.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9E.4 acceptance!",
    );

    const summary = {
      marker: "LIVE_9E4_REFUNDS_CREDIT_NOTES_MFA_OK",
      orderA: {
        fundingCeiling,
        finalCommitted: sumFinal.committedRefundPaise,
        finalRemaining: sumFinal.remainingRefundablePaise,
        raceStatuses,
        creditNoteCount: cnList.creditNotes.length,
        totalCreditedPaise: cnList.totalCreditedPaise,
        pdfHeader: pdfBytes.subarray(0, 5).toString("utf8"),
      },
      orderBInventoryUnchanged: { before: invBBefore, after: invBAfter },
      orderDFinalCodStatus: codAfterStatus,
      mfaProbeStatus: mfaProbe.status,
      rbac: {
        fulfilmentStatuses: [fulRefGet.status, fulRefPost.status, fulCnGet.status],
        crossTenantStatuses: [crossRef.status, crossCn.status],
      },
      axeChecks: [axeRefundDlg, axeMfaDlg, axeOrderRefunds],
      widthsChecked: widths,
      webStorageLength: storageLen,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9e4-refunds-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9E4_REFUNDS_CREDIT_NOTES_MFA_OK");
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
