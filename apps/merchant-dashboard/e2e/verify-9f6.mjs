import { execFileSync } from "node:child_process";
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
const evidenceDir = path.join(root, "docs/evidence/phase-9f");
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
  for (let i = 0; i + 8 <= bits.length; i += 8)
    bytes.push(Number.parseInt(bits.slice(i, i + 8), 2));
  return Buffer.from(bytes);
}

function generateTotp(secret, nowMs = Date.now()) {
  const buf = Buffer.alloc(8);
  buf.writeBigUInt64BE(BigInt(Math.floor(nowMs / 1000 / 30)));
  const h = crypto.createHmac("sha1", decodeBase32(secret)).update(buf).digest();
  const o = h[h.length - 1] & 0x0f;
  const code =
    (((h[o] & 0x7f) << 24) |
      ((h[o + 1] & 0xff) << 16) |
      ((h[o + 2] & 0xff) << 8) |
      (h[o + 3] & 0xff)) %
    1_000_000;
  return String(code).padStart(6, "0");
}

function parseCsv(text) {
  const rows = [];
  let row = [];
  let cell = "";
  let q = false;
  for (let i = 0; i < text.length; i += 1) {
    const c = text[i];
    if (q) {
      if (c === '"' && text[i + 1] === '"') {
        cell += '"';
        i += 1;
      } else if (c === '"') {
        q = false;
      } else {
        cell += c;
      }
    } else if (c === '"') q = true;
    else if (c === ",") {
      row.push(cell);
      cell = "";
    } else if (c === "\r" || c === "\n") {
      if (c === "\r" && text[i + 1] === "\n") i += 1;
      row.push(cell);
      rows.push(row);
      row = [];
      cell = "";
    } else cell += c;
  }
  if (cell.length > 0 || row.length > 0) {
    row.push(cell);
    rows.push(row);
  }
  assert(!q, "Malformed RFC 4180 CSV");
  return rows;
}

function persistentSql(sql) {
  return execFileSync(
    "docker",
    [
      "compose",
      "exec",
      "-T",
      "postgres",
      "psql",
      "-U",
      "commerceos_admin",
      "-d",
      "commerceos",
      "-t",
      "-A",
      "-c",
      sql,
    ],
    { cwd: root, encoding: "utf8" },
  ).trim();
}

function persistentSnapshot() {
  return JSON.stringify({
    base: JSON.parse(snapshot()),
    analytics: JSON.parse(
      persistentSql(
        "SELECT json_build_object('commerceEvents',(SELECT count(*) FROM commerce_events),'dailyMetrics',(SELECT count(*) FROM daily_metrics),'watermarks',(SELECT count(*) FROM analytics_bucket_watermarks),'exportJobs',(SELECT count(*) FROM export_jobs))::text;",
      ),
    ),
  });
}

function expireMfa(email) {
  disposable(
    `UPDATE merchant_sessions SET mfa_verified_at = now() - interval '20 minutes'
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email='${email}');
     UPDATE merchant_mfa_factors SET last_verified_step = GREATEST(0, last_verified_step - 5)
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email='${email}');`,
  );
}

async function axeCheck(page, label) {
  await page.evaluate(() => window.scrollTo(0, 0));
  const res = await new AxeBuilder({ page }).withTags(ALL_AXE_TAGS).analyze();
  assert(
    res.violations.length === 0,
    `Axe (${label}): ${JSON.stringify(res.violations.map((v) => ({ id: v.id, impact: v.impact, count: v.nodes.length })))}`,
  );
  return { label, violations: 0 };
}

async function checkWidths(page, label, mobileShot = null) {
  const overflow = [];
  for (const w of widths) {
    await page.setViewportSize({ width: w, height: 900 });
    await page.waitForTimeout(120);
    if (await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth + 1)) {
      overflow.push(`${label}@${w}`);
    }
    if (w === 390 && mobileShot) {
      await page.evaluate(() => window.scrollTo(0, 0));
      await page.screenshot({ path: mobileShot, fullPage: true });
    }
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  assert(overflow.length === 0, `Horizontal overflow: ${overflow.join(", ")}`);
}

async function enrollAndSelectKitroom(browser, origin, email, password) {
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    acceptDownloads: true,
    reducedMotion: "reduce",
  });
  const page = await context.newPage();
  const consoleErrors = [];
  const pageErrors = [];
  let allowHttp = false;
  page.on("console", (m) => {
    if (m.type() === "error" && !allowHttp) consoleErrors.push(m.text());
  });
  page.on("pageerror", (e) => pageErrors.push(e.message));
  await page.goto(`${origin}/auth/login`);
  await page.getByLabel("Work email").fill(email);
  await page.getByLabel("Password", { exact: true }).fill(password);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  await page
    .getByRole("button", { name: /start authenticator setup/i })
    .waitFor({ timeout: 15000 });
  await page.getByRole("button", { name: /start authenticator setup/i }).click();
  await page.getByRole("heading", { level: 1, name: /scan authenticator qr code/i }).waitFor();
  const secret = (await page.locator("code").textContent())?.trim() ?? "";
  await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
  await page.getByLabel(/6-digit verification code/i).fill(generateTotp(secret));
  await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
  await page.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
  await page.getByLabel(/i have saved these recovery codes/i).check();
  await page.getByRole("button", { name: /finish & open workspace/i }).click();
  await page.getByRole("button", { name: /Kitroom/i }).click();
  await page.getByRole("heading", { name: /merchant workspace/i }).waitFor({ timeout: 15000 });
  return { context, page, secret, consoleErrors, pageErrors, setAllowHttp: (v) => (allowHttp = v) };
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const ownerEmail = `own-9f6-${suffix}@commerceos.example`;
  const catalogEmail = `cat-9f6-${suffix}@commerceos.example`;
  const loomEmail = `loom-9f6-${suffix}@commerceos.example`;
  const promoCode = `F6PR${suffix.slice(0, 4).toUpperCase()}`;
  const before = persistentSnapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });
  let stack;
  let browser;

  try {
    stack = await bootDisposableOrdersStack({
      withMinio: true,
      withRazorpay: true,
      withWorker: true,
      mutateDb: () => {
        disposable(
          `UPDATE public.tenant_settings SET cod_enabled = true;
           UPDATE public.products SET cod_allowed = true;
           UPDATE public.shipping_zones SET cod_rules = '{"enabled":true,"feePaise":4900,"allowCustomItems":true}'::jsonb;`,
        );
      },
    });
    const { origin, apiOrigin, config } = stack;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const kitVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-MTSJ-M' LIMIT 1;`,
    );
    disposable(
      `UPDATE inventory_items SET on_hand = 40, quarantine = 0 WHERE variant_id='${kitVar}';`,
    );

    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Closure Owner");
    await registerMerchantUser(apiOrigin, origin, catalogEmail, password, "Catalog Only");
    await registerMerchantUser(apiOrigin, origin, loomEmail, password, "Loomcraft Only");
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN ('${ownerEmail}','${catalogEmail}','${loomEmail}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'CATALOG','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${catalogEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${loomEmail}';`,
    );

    const shopper = await createVerifiedShopper({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Ananya Closure ${suffix}`,
      email: `ananya.9f6.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });
    const own = await enrollAndSelectKitroom(browser, origin, ownerEmail, password);

    // 1. Seed prepaid discounted + refunded order, confirmed COD order, pending order (excl.), is_test order (excl.)
    const cpn = await apiFetchInPage(own.page, "/merchant/coupons", kitTenant, {
      method: "POST",
      body: {
        code: promoCode,
        name: "Closure ₹200 Off",
        discountType: "FIXED",
        discountAmountPaise: 20000,
        minSubtotalPaise: 100000,
        currency: "INR",
        validFrom: "2026-01-01T00:00:00Z",
        appliesToAll: true,
        status: "ACTIVE",
        rules: [],
      },
    });
    assert(cpn.status === 201, `Coupon failed: ${cpn.text}`);
    const add = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/cart/items",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: { variantId: kitVar, quantity: 1, selections: [] },
    });
    const cup = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "PUT",
      requestPath: "/api/v1/cart/coupon",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: { couponCode: promoCode },
    });
    assert(
      add.status < 300 && cup.status === 200 && cup.json?.coupon?.eligible,
      "Coupon cart failed",
    );
    const quo = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/checkout/quote",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: {
        cartVersion: cup.json.version,
        addressId: shopper.addressId,
        paymentMethod: "PREPAID",
      },
    });
    const ordDisc = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/checkout/orders",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      extraHeaders: { "Idempotency-Key": `ord-9f6-${suffix}` },
      body: { quoteId: quo.json.quoteId },
    });
    assert(ordDisc.status === 201, `Prepaid order failed: ${ordDisc.text}`);
    await configureTestRazorpayAndCaptureOrder({
      ownerPage: own.page,
      tenantId: kitTenant,
      shopper,
      orderId: ordDisc.json.orderId,
      mockRazorpay: stack.mockRazorpay,
      configureConnection: true,
    });
    const oi = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordDisc.json.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordDisc.json.orderId,
      items: [{ orderItemId: oi, quantity: 1 }],
      action: "deliver",
    });
    const ref = await apiFetchInPage(
      own.page,
      `/merchant/orders/${ordDisc.json.orderId}/refunds`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `ref-9f6-${suffix}` },
        body: {
          refundChannel: "GATEWAY",
          amountPaise: 50000,
          reasonCode: "SERVICE_ADJUSTMENT",
          reason: "9F.6 closure refund",
        },
      },
    );
    assert(ref.status === 200, `Refund failed: ${ref.text}`);
    await placeShopperOrder(shopper, [{ variantId: kitVar, quantity: 1 }], "COD");
    await placeShopperOrder(shopper, [{ variantId: kitVar, quantity: 1 }], "PREPAID");
    const testOrd = await placeShopperOrder(shopper, [{ variantId: kitVar, quantity: 1 }], "COD");
    disposable(`UPDATE orders SET is_test = true WHERE id = '${testOrd.orderId}';`);

    // 2. Wait for real worker analytics aggregation
    const deadline = Date.now() + 90_000;
    while (Date.now() < deadline) {
      const [e, r, d] = disposable(
        `SELECT COALESCE(sum(eligible_order_count),0)||'|'||COALESCE(sum(refund_count),0)||'|'||
                (SELECT count(*) FROM analytics_bucket_watermarks WHERE dirty_seq>aggregated_seq)
         FROM daily_metrics WHERE timezone='Asia/Kolkata';`,
      )
        .split("|")
        .map(Number);
      if (e === 2 && r >= 1 && d === 0) break;
      await new Promise((res) => setTimeout(res, 1000));
    }

    const todayIst = new Date(Date.now() + 330 * 60 * 1000).toISOString().slice(0, 10);
    const apiData = JSON.parse(
      (
        await apiFetchInPage(
          own.page,
          `/merchant/analytics?startDate=${todayIst}&endDate=${todayIst}&timezone=Asia/Kolkata&currency=INR&metric=ALL`,
          kitTenant,
        )
      ).text,
    );
    assert(apiData.summary.eligibleOrderCount === 2, "Expected 2 eligible orders");
    assert(
      apiData.summary.netSalesPaise === 590750,
      `Expected 590750, got ${apiData.summary.netSalesPaise}`,
    );

    // 3. Analytics UI: KPIs, timezone switch, chart/table parity, contextual SALES CSV w/ MFA
    await own.page.getByRole("link", { name: "Analytics", exact: true }).first().click();
    await own.page.getByTestId("kpi-netSales").waitFor({ timeout: 15000 });
    assert(
      (await own.page.getByTestId("kpi-netSales").textContent())?.trim() === "₹5,907.50",
      "Net sales KPI mismatch",
    );
    const axeAnalytics = await axeCheck(own.page, "9f6-analytics-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f6-closure-analytics.png"),
      fullPage: true,
    });
    await own.page.getByLabel("Reporting timezone").selectOption("UTC");
    await own.page
      .getByText(/\(UTC\)/i)
      .first()
      .waitFor({ timeout: 10000 });
    await own.page.getByLabel("Reporting timezone").selectOption("Asia/Kolkata");
    await own.page.getByRole("button", { name: "Today" }).click();
    await own.page.getByText("Window: 1 day", { exact: true }).waitFor({ timeout: 10000 });
    await own.page.getByRole("button", { name: "Table" }).click();
    assert(
      (await own.page.locator("table tbody tr").first().innerText()).includes("₹5,907.50"),
      "Table parity mismatch",
    );

    // Expire MFA -> open contextual SALES CSV dialog -> verify 0 jobs before submit -> complete TOTP!
    expireMfa(ownerEmail);
    await own.page.getByRole("button", { name: /Export SALES CSV/i }).click();
    const dlg = own.page.getByRole("dialog", { name: "Request CSV export" });
    await dlg.waitFor({ timeout: 10000 });
    assert(
      (await dlg.getByLabel(/Start date/i).inputValue()) === todayIst,
      "Context start date lost",
    );
    assert(Number(disposable("SELECT count(*) FROM export_jobs;")) === 0, "Auto-submit forbidden!");
    const axeDlg = await axeCheck(own.page, "9f6-contextual-export-1440");
    own.setAllowHttp(true);
    await dlg.getByRole("button", { name: "Queue export" }).click();
    const mfaCreate = own.page.getByRole("dialog", { name: /Verify your identity/i });
    await mfaCreate.waitFor({ timeout: 10000 });
    await mfaCreate.getByLabel(/6-digit authenticator code/i).fill(generateTotp(own.secret));
    await mfaCreate.getByRole("button", { name: /Verify & continue/i }).click();
    own.setAllowHttp(false);
    await dlg.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByText("Export job queued", { exact: true }).waitFor({ timeout: 15000 });

    // Queue INVENTORY & TAX (reusing fresh MFA window)
    const invQ = await apiFetchInPage(own.page, "/merchant/exports", kitTenant, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `c9f6-inv-${suffix}` },
      body: { type: "INVENTORY", timezone: "Asia/Kolkata" },
    });
    const taxQ = await apiFetchInPage(own.page, "/merchant/exports", kitTenant, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `c9f6-tax-${suffix}` },
      body: { type: "TAX", startDate: todayIst, endDate: todayIst, timezone: "Asia/Kolkata" },
    });
    assert(invQ.status === 202 && taxQ.status === 202, "Failed queueing INVENTORY/TAX");
    const invJobId = JSON.parse(invQ.text).id;
    const taxJobId = JSON.parse(taxQ.text).id;
    const salesJobId = disposable(`SELECT id FROM export_jobs WHERE type='SALES' LIMIT 1;`);

    // 4. Open /exports, wait for real worker to transition all 3 to READY, and stop polling!
    await own.page.getByRole("link", { name: "Exports", exact: true }).first().click();
    const readyDeadline = Date.now() + 90_000;
    while (Date.now() < readyDeadline) {
      const r = Number(disposable("SELECT count(*) FROM export_jobs WHERE status='READY';"));
      if (r === 3) break;
      await new Promise((res) => setTimeout(res, 1000));
    }
    await own.page.getByRole("button", { name: "Refresh" }).click();
    await own.page.waitForFunction(
      () => document.querySelectorAll('button[aria-label^="Download CSV"]').length === 3,
      {
        timeout: 15000,
      },
    );
    assert(
      (await own.page.getByText("Auto-refresh active").count()) === 0,
      "Polling did not stop at READY",
    );
    const axeExports = await axeCheck(own.page, "9f6-exports-ready-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f6-closure-exports.png"),
      fullPage: true,
    });
    await checkWidths(own.page, "exports-9f6", path.join(evidenceDir, "9f6-closure-mobile.png"));

    // 5. Expire MFA -> real browser download of TAX (TOTP step-up!), INVENTORY, and SALES (detail dialog)
    expireMfa(ownerEmail);
    own.setAllowHttp(true);
    const taxDlP = own.page.waitForEvent("download", { timeout: 15000 });
    await own.page
      .getByRole("button", {
        name: new RegExp(`Download CSV for Tax export ${taxJobId.slice(0, 8)}`, "i"),
      })
      .click();
    const mfaDl = own.page.getByRole("dialog", { name: /Verify your identity/i });
    await mfaDl.waitFor({ timeout: 10000 });
    const axeMfa = await axeCheck(own.page, "9f6-download-mfa-1440");
    await mfaDl.getByLabel(/6-digit authenticator code/i).fill(generateTotp(own.secret));
    await mfaDl.getByRole("button", { name: /Verify & continue/i }).click();
    own.setAllowHttp(false);
    const taxCsv = parseCsv(fs.readFileSync(await (await taxDlP).path(), "utf8"));

    const invDlP = own.page.waitForEvent("download", { timeout: 15000 });
    await own.page
      .getByRole("button", {
        name: new RegExp(`Download CSV for Inventory export ${invJobId.slice(0, 8)}`, "i"),
      })
      .click();
    const invCsv = parseCsv(fs.readFileSync(await (await invDlP).path(), "utf8"));

    await own.page
      .getByRole("button", {
        name: new RegExp(`Details for Sales export ${salesJobId.slice(0, 8)}`, "i"),
      })
      .click();
    const detDlg = own.page.getByRole("dialog", {
      name: new RegExp(`Export job ${salesJobId.slice(0, 8)}`, "i"),
    });
    const salesDlP = own.page.waitForEvent("download", { timeout: 15000 });
    await detDlg.getByRole("button", { name: /Download CSV/i }).click();
    const salesCsv = parseCsv(fs.readFileSync(await (await salesDlP).path(), "utf8"));
    await detDlg.getByRole("button", { name: "Close", exact: true }).first().click();

    assert(
      salesCsv[0].length === 38 && invCsv[0].length === 18 && taxCsv[0].length === 36,
      "CSV column count mismatch",
    );
    const sNet = Number(salesCsv[1][salesCsv[0].indexOf("net_sales_paise")]);
    assert(sNet === 590750, `SALES CSV net mismatch: ${sNet}`);
    const iOnHand = invCsv
      .slice(1)
      .reduce((a, r) => a + Number(r[invCsv[0].indexOf("on_hand")]), 0);
    const dbOnHand = Number(
      disposable(`SELECT sum(on_hand) FROM inventory_items WHERE tenant_id='${kitTenant}';`),
    );
    assert(iOnHand === dbOnHand, `INVENTORY on_hand ${iOnHand} != ${dbOnHand}`);
    const hasNegCn = taxCsv
      .slice(1)
      .some(
        (r) =>
          r[taxCsv[0].indexOf("document_type")] === "CREDIT_NOTE" &&
          Number(r[taxCsv[0].indexOf("signed_total_paise")]) < 0,
      );
    assert(hasNegCn, "TAX CSV missing negative CREDIT_NOTE");

    // 6. Expiry denial (409) + UI hides Download button
    disposable(
      `UPDATE export_jobs SET expires_at = now() - interval '2 minutes' WHERE id='${salesJobId}';`,
    );
    await own.page.getByRole("button", { name: "Refresh" }).click();
    await own.page.getByText("Expired (no download)").first().waitFor({ timeout: 10000 });
    own.setAllowHttp(true);
    const expStatus = (
      await apiFetchInPage(own.page, `/merchant/exports/${salesJobId}/download`, kitTenant)
    ).status;
    own.setAllowHttp(false);
    assert(expStatus === 409, `Expired download expected 409, got ${expStatus}`);

    // 7. Workspace switch -> Loomcraft isolation (zero prior-tenant leakage!)
    await own.page
      .getByRole("button", { name: /Kitroom/i })
      .first()
      .click();
    await own.page.getByRole("menuitemradio", { name: /Loomcraft/i }).click();
    await own.page.getByText("No exports requested yet").waitFor({ timeout: 15000 });
    const storageLen = await own.page.evaluate(() => localStorage.length + sessionStorage.length);
    assert(storageLen === 0, `Web Storage not empty: ${storageLen}`);
    assert(
      own.consoleErrors.length === 0 && own.pageErrors.length === 0,
      `Errors: ${own.consoleErrors.join("; ")}`,
    );

    // 8. Sign out -> protected route redirects to /auth/login cleanly
    await own.page.getByRole("button", { name: /Closure Owner/i }).click();
    await own.page.getByRole("menuitem", { name: /Sign out/i }).click();
    await own.page.waitForURL(/\/auth\/login/, { timeout: 15000 });
    await own.context.close();

    // 9. Loomcraft-only OWNER direct cross-tenant denials (404/404/403)
    const loom = await loginMerchantBrowser(browser, origin, loomEmail, password);
    loom.setAllowHttpError(true);
    const crossJob = (await apiFetchInPage(loom.page, `/merchant/exports/${taxJobId}`, loomTenant))
      .status;
    const crossDl = (
      await apiFetchInPage(loom.page, `/merchant/exports/${taxJobId}/download`, loomTenant)
    ).status;
    const forgedIdor = (
      await apiFetchInPage(loom.page, `/merchant/exports/${taxJobId}/download`, kitTenant)
    ).status;
    loom.setAllowHttpError(false);
    await loom.context.close();
    assert(
      crossJob === 404 && crossDl === 404 && forgedIdor === 403,
      `Cross-tenant mismatch: ${crossJob}/${crossDl}/${forgedIdor}`,
    );

    // 10. CATALOG RBAC denial
    const cat = await loginMerchantBrowser(browser, origin, catalogEmail, password);
    await cat.page.goto(`${origin}/exports`);
    await cat.page.getByText("Permission required").waitFor({ timeout: 15000 });
    cat.setAllowHttpError(true);
    const catStatus = (await apiFetchInPage(cat.page, "/merchant/exports", kitTenant)).status;
    cat.setAllowHttpError(false);
    await cat.context.close();
    assert(catStatus === 403, `CATALOG expected 403, got ${catStatus}`);

    const after = persistentSnapshot();
    assert(before === after, "Persistent Compose PG mutated during 9F.6 closure!");

    const summary = {
      marker: "LIVE_9F6_REPORTING_AND_EXPORTS_CLOSURE_OK",
      reconciled: {
        eligibleOrders: 2,
        netSalesPaise: 590750,
        salesCols: 38,
        invCols: 18,
        invOnHand: iOnHand,
        taxCols: 36,
        hasNegCn,
      },
      expiredApiStatus: expStatus,
      crossTenant: { crossJob, crossDl, forgedIdor },
      catalogStatus: catStatus,
      axeChecks: [axeAnalytics, axeDlg, axeExports, axeMfa],
      widthsChecked: widths,
      webStorageLength: storageLen,
      signOutRedirected: true,
      persistentBefore: before,
      persistentAfter: after,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9f6-closure-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9F6_REPORTING_AND_EXPORTS_CLOSURE_OK");
    console.log(JSON.stringify(summary, null, 2));
  } finally {
    if (browser) await browser.close();
    if (stack?.server) await new Promise((r) => stack.server.close(r));
    if (stack?.mockRazorpay) await stack.mockRazorpay.close();
    if (stack?.worker) stack.worker.kill();
    if (stack?.backend) stack.backend.kill();
    if (stack?.containers) disposeContainers(stack.containers);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((e) => {
    console.error(e);
    process.exit(1);
  });
}
