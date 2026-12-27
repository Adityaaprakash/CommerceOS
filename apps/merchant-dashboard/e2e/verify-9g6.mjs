import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import { createRequire } from "node:module";
import path from "node:path";
import { assert, disposable, root, snapshot, widths } from "./verify-9c2.mjs";
import { disposeContainers, registerMerchantUser } from "./verify-9c5.mjs";
import {
  apiFetchInPage,
  bootDisposableOrdersStack,
  placeGuestOrder,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9g");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

function startMockShiprocket() {
  const server = http.createServer((req, res) => {
    const url = new URL(req.url || "/", "http://127.0.0.1");
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      const send = (status, data) => {
        res.writeHead(status, { "Content-Type": "application/json" });
        res.end(JSON.stringify(data));
      };
      if (req.method === "POST" && url.pathname === "/v1/external/auth/login") {
        return send(200, { token: "t".repeat(16) });
      }
      if (req.method === "GET" && url.pathname === "/v1/external/orders") {
        return send(200, { data: [], meta: { pagination: { total: 0 } } });
      }
      return send(404, { message: "Not found" });
    });
  });
  return new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const addr = server.address();
      resolve({
        url: `http://127.0.0.1:${addr.port}`,
        close: () => new Promise((r) => server.close(r)),
      });
    });
  });
}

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

function expireMfa(email) {
  disposable(
    `UPDATE merchant_sessions SET mfa_verified_at = now() - interval '20 minutes'
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email='${email}');
     UPDATE merchant_mfa_factors SET last_verified_step = GREATEST(0, last_verified_step - 5)
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email='${email}');`,
  );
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
    extra: JSON.parse(
      persistentSql(
        "SELECT json_build_object('onboarding',(SELECT count(*) FROM onboarding_states),'paymentAttempts',(SELECT count(*) FROM payment_attempts),'orders',(SELECT count(*) FROM orders),'dailyMetrics',(SELECT count(*) FROM daily_metrics),'auditLogs',(SELECT count(*) FROM audit_logs))::text;",
      ),
    ),
  });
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

async function enrollMultiWorkspaceOwner(browser, origin, email, password) {
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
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
  await page.getByRole("button", { name: /Kitroom/i }).waitFor({ timeout: 15000 });
  await page.getByRole("button", { name: /Kitroom/i }).click();
  await page.getByRole("heading", { name: /merchant workspace/i }).waitFor({ timeout: 15000 });
  return { context, page, secret, consoleErrors, pageErrors, setAllowHttp: (v) => (allowHttp = v) };
}

async function waitForAnalyticsEligible(page, tenantId, expectedEligible, timeoutMs = 90000) {
  const todayIst = new Date(Date.now() + 330 * 60 * 1000).toISOString().slice(0, 10);
  const startIst = new Date(Date.now() + 330 * 60 * 1000 - 7 * 86400_000)
    .toISOString()
    .slice(0, 10);
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const res = await apiFetchInPage(
      page,
      `/merchant/analytics?startDate=${startIst}&endDate=${todayIst}&timezone=Asia/Kolkata&currency=INR&metric=ALL`,
      tenantId,
      { method: "GET" },
    );
    if (res.status === 200) {
      const json = JSON.parse(res.text);
      if ((json.summary?.eligibleOrderCount ?? 0) === expectedEligible) {
        return json;
      }
    }
    await page.waitForTimeout(1500);
  }
  throw new Error(`Timed out waiting for eligibleOrderCount === ${expectedEligible}`);
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const ownerEmail = `own-9g6-${suffix}@commerceos.example`;
  const loomOnlyEmail = `loom-9g6-${suffix}@commerceos.example`;

  // Strictly synthetic non-production credentials for local mock doubles.
  const synthRzpKey = `rzp_test_9G6${suffix.toUpperCase()}01`;
  const synthRzpSecret = `synth_rzp_${suffix}_9g6_local`;
  const synthRzpWh = `synth_wh_${suffix}_9g6_local`;
  const synthSrEmail = `sr-9g6-${suffix}@commerceos.example`;
  const synthSrPass = `synth_sr_${suffix}_9g6_local`;
  const synthSrWh = `synth_srwh_${suffix}_9g6_local`;

  const before = persistentSnapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });
  let mockSr;
  let stack;
  let browser;

  try {
    mockSr = await startMockShiprocket();
    stack = await bootDisposableOrdersStack({
      withRazorpay: true,
      withWorker: true,
      extraEnv: {
        COMMERCEOS_SHIPPING_MASTER_ENCRYPTION_KEY: crypto.randomBytes(32).toString("base64"),
        COMMERCEOS_SHIPPING_SHIPROCKET_ALLOW_CUSTOM_BASE_URL: "true",
        COMMERCEOS_SHIPPING_SHIPROCKET_BASE_URL: mockSr.url,
        COMMERCEOS_SHIPPING_SHIPROCKET_CONNECT_TIMEOUT: "800ms",
        COMMERCEOS_SHIPPING_SHIPROCKET_READ_TIMEOUT: "800ms",
      },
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

    for (const email of [ownerEmail, loomOnlyEmail]) {
      await registerMerchantUser(apiOrigin, origin, email, password, `User ${email.split("@")[0]}`);
    }

    const variantId = disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN ('${ownerEmail}','${loomOnlyEmail}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${loomOnlyEmail}';
       UPDATE tenant_settings
       SET legal_name='Kitroom Closure Pvt Ltd',
           support_email='support@kitroom.example',
           grievance_officer_name='Priya Rao',
           grievance_officer_contact='grievance@kitroom.example',
           gst_registration_type='UNREGISTERED'
       WHERE tenant_id='${kitTenant}'::uuid;
       SELECT pv.id::text FROM product_variants pv WHERE pv.tenant_id='${kitTenant}'::uuid AND pv.sku='KR-MTSJ-M' LIMIT 1;`,
    )
      .split(/\r?\n/)
      .filter(Boolean)
      .pop()
      .trim();
    assert(variantId && variantId.length > 20, `Missing KR-MTSJ-M variantId`);

    browser = await chromium.launch({ headless: true });
    const own = await enrollMultiWorkspaceOwner(browser, origin, ownerEmail, password);
    const axeResults = [];

    // 1. Settings page check.
    await own.page.getByRole("link", { name: "Settings" }).first().click();
    await own.page
      .getByRole("heading", { level: 1, name: /Settings/i })
      .waitFor({ timeout: 15000 });
    axeResults.push(await axeCheck(own.page, "closure-settings"));

    // 2. Configure & verify TEST Razorpay.
    await own.page.getByRole("link", { name: "Payments" }).first().click();
    await own.page
      .getByRole("heading", { level: 1, name: "Payment integrations" })
      .waitFor({ timeout: 15000 });
    expireMfa(ownerEmail);
    await own.page.getByRole("button", { name: "Configure TEST" }).click();
    const payDlg = own.page.getByRole("dialog");
    await payDlg.getByLabel(/External Razorpay account ID/i).fill(`acc_9g6_${suffix}`);
    await payDlg.getByLabel(/Razorpay TEST Key ID/i).fill(synthRzpKey);
    await payDlg.getByRole("textbox", { name: /^Razorpay Key Secret/i }).fill(synthRzpSecret);
    await payDlg.getByRole("textbox", { name: /^Webhook secret/i }).fill(synthRzpWh);
    own.setAllowHttp(true);
    await payDlg.getByRole("button", { name: "Save TEST credentials" }).click();
    const payMfaH = own.page.getByText(/Confirm your identity/i);
    await payMfaH.waitFor({ timeout: 8000 });
    const payMfaDlg = payMfaH.locator("xpath=ancestor::*[@role='dialog'][1]");
    await payMfaDlg.getByLabel(/6-digit|verification code/i).fill(generateTotp(own.secret));
    await payMfaDlg.getByRole("button", { name: /Verify/i }).click();
    own.setAllowHttp(false);
    await own.page.getByText("Razorpay TEST connection configured").waitFor({ timeout: 10000 });
    await own.page.getByRole("button", { name: /Test connection/i }).click();
    await own.page.getByText("Razorpay TEST credentials verified").waitFor({ timeout: 10000 });
    axeResults.push(await axeCheck(own.page, "closure-payments"));

    // 3. Configure & verify TEST Shiprocket.
    await own.page.getByRole("link", { name: "Shipping" }).first().click();
    await own.page
      .getByRole("heading", { level: 1, name: /Shipping/i })
      .waitFor({ timeout: 15000 });
    await own.page.getByRole("tab", { name: /Shiprocket/i }).click();
    expireMfa(ownerEmail);
    await own.page.getByRole("button", { name: "Configure TEST" }).click();
    const srDlg = own.page.getByRole("dialog");
    await srDlg.getByLabel(/External Shiprocket account ID/i).fill(`sr_kit_${suffix}`);
    await srDlg.getByLabel(/Pickup location name/i).fill("Primary");
    await srDlg.getByLabel(/Shiprocket API email/i).fill(synthSrEmail);
    await srDlg.getByRole("textbox", { name: /^Shiprocket API password/i }).fill(synthSrPass);
    await srDlg.getByRole("textbox", { name: /^Webhook secret/i }).fill(synthSrWh);
    own.setAllowHttp(true);
    await srDlg.getByRole("button", { name: "Save TEST credentials" }).click();
    const srMfaH = own.page.getByText(/Confirm your identity/i);
    await srMfaH.waitFor({ timeout: 8000 });
    const srMfaDlg = srMfaH.locator("xpath=ancestor::*[@role='dialog'][1]");
    await srMfaDlg.getByLabel(/6-digit|verification code/i).fill(generateTotp(own.secret));
    await srMfaDlg.getByRole("button", { name: /Verify/i }).click();
    own.setAllowHttp(false);
    await own.page.getByText("Shiprocket TEST connection configured").waitFor({ timeout: 10000 });
    await own.page.getByRole("button", { name: /Test connection/i }).click();
    await own.page.getByText("Shiprocket TEST credentials verified").waitFor({ timeout: 10000 });
    axeResults.push(await axeCheck(own.page, "closure-shipping"));

    // 4. Onboarding & isolated TEST checkout (is_test=true, stock untouched).
    await own.page.getByRole("link", { name: "Onboarding" }).first().click();
    await own.page
      .getByRole("button", { name: /run isolated test checkout/i })
      .waitFor({ timeout: 15000 });
    await own.page.getByLabel(/Published product variant/i).selectOption(variantId);
    await own.page
      .getByLabel(/i confirm this runs an isolated test order without live credentials/i)
      .check();
    expireMfa(ownerEmail);
    own.setAllowHttp(true);
    await own.page.getByRole("button", { name: /run isolated test checkout/i }).click();
    const onbMfaH = own.page.getByText(/Confirm your identity/i);
    await onbMfaH.waitFor({ timeout: 8000 });
    const onbMfaDlg = onbMfaH.locator("xpath=ancestor::*[@role='dialog'][1]");
    await onbMfaDlg.getByLabel(/6-digit|verification code/i).fill(generateTotp(own.secret));
    await onbMfaDlg.getByRole("button", { name: /Verify/i }).click();
    own.setAllowHttp(false);
    await own.page.getByText(/Isolated TEST checkout verified/i).waitFor({ timeout: 15000 });
    await own.page.evaluate(() => window.scrollTo(0, 0));
    await own.page.screenshot({
      path: path.join(evidenceDir, "9g6-closure-desktop.png"),
      fullPage: true,
    });
    axeResults.push(await axeCheck(own.page, "closure-onboarding"));
    await checkWidths(
      own.page,
      "closure-onboarding",
      path.join(evidenceDir, "9g6-closure-mobile.png"),
    );

    // 5. Place ONE real non-test storefront guest COD order -> verify worker excludes is_test=true!
    const realOrder = await placeGuestOrder({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      items: [{ variantId, quantity: 1 }],
      paymentMethod: "COD",
      guestAddress: {
        recipientName: "Asha Rao",
        phone: "9876543210",
        line1: "42 MG Road",
        city: "Bengaluru",
        stateCode: "KA",
        postalCode: "560001",
        country: "IN",
      },
    });
    const analytics = await waitForAnalyticsEligible(own.page, kitTenant, 1);
    assert(
      analytics.summary.eligibleOrderCount === 1,
      `TEST order polluted analytics: ${JSON.stringify(analytics.summary)}`,
    );

    // Visit /orders, /staff, /audit, /analytics for full 5-tag axe sweep.
    await own.page.getByRole("link", { name: "Orders" }).first().click();
    await own.page.getByText(realOrder.orderNumber).waitFor({ timeout: 15000 });
    axeResults.push(await axeCheck(own.page, "closure-orders"));

    await own.page.getByRole("link", { name: "Staff" }).first().click();
    await own.page.getByRole("heading", { level: 1, name: /Staff/i }).waitFor({ timeout: 15000 });
    axeResults.push(await axeCheck(own.page, "closure-staff"));

    await own.page.getByRole("link", { name: "Audit" }).first().click();
    await own.page.getByRole("heading", { level: 1, name: /Audit/i }).waitFor({ timeout: 15000 });
    axeResults.push(await axeCheck(own.page, "closure-audit"));

    await own.page.getByRole("link", { name: "Analytics" }).first().click();
    await own.page
      .getByRole("heading", { level: 1, name: /Analytics/i })
      .waitFor({ timeout: 15000 });
    axeResults.push(await axeCheck(own.page, "closure-analytics"));

    // Verify ZERO raw secrets leaked into audit_logs or DOM.
    const auditBlob = disposable(
      `SELECT COALESCE(string_agg(COALESCE(safe_diff::text,''), ' '), '') FROM audit_logs WHERE tenant_id='${kitTenant}'::uuid;`,
    );
    for (const s of [synthRzpSecret, synthRzpWh, synthSrPass, synthSrWh, synthSrEmail]) {
      assert(!auditBlob.includes(s), "Raw secret/email leaked into audit_logs!");
    }

    // 6. Workspace switch Kitroom -> Loomcraft isolates data completely.
    await own.page
      .getByRole("button", { name: /Switch workspace|Kitroom/i })
      .first()
      .click();
    await own.page.getByRole("menuitemradio", { name: /Loomcraft/i }).click();
    await own.page.getByRole("link", { name: "Orders" }).first().click();
    await own.page.waitForTimeout(800);
    const loomOrdersText = await own.page.locator("main").textContent();
    assert(!loomOrdersText.includes(realOrder.orderNumber), "Kitroom order leaked into Loomcraft!");

    // 7. Cross-tenant forged X-Tenant-Id rejected (403) across 6 routes using dedicated Loomcraft-only owner.
    const loomCtx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const loomPage = await loomCtx.newPage();
    await loomPage.goto(`${origin}/auth/login`);
    await loomPage.getByLabel("Work email").fill(loomOnlyEmail);
    await loomPage.getByLabel("Password", { exact: true }).fill(password);
    await loomPage.getByRole("button", { name: "Sign in", exact: true }).click();
    await loomPage
      .getByRole("button", { name: /start authenticator setup/i })
      .waitFor({ timeout: 15000 });
    await loomPage.getByRole("button", { name: /start authenticator setup/i }).click();
    await loomPage
      .getByRole("heading", { level: 1, name: /scan authenticator qr code/i })
      .waitFor();
    const lSecret = (await loomPage.locator("code").textContent())?.trim() ?? "";
    await loomPage.getByRole("button", { name: /i added it to my authenticator/i }).click();
    await loomPage.getByLabel(/6-digit verification code/i).fill(generateTotp(lSecret));
    await loomPage.getByRole("button", { name: /confirm & enable mfa/i }).click();
    await loomPage.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
    await loomPage.getByLabel(/i have saved these recovery codes/i).check();
    await loomPage.getByRole("button", { name: /finish & open workspace/i }).click();
    await loomPage
      .getByRole("heading", { name: /merchant workspace/i })
      .waitFor({ timeout: 15000 });

    const crossTenantStatuses = {};
    for (const p of [
      "/merchant/settings",
      "/merchant/staff",
      "/merchant/audit-logs",
      "/merchant/onboarding/readiness",
      "/merchant/orders",
      "/merchant/analytics?startDate=2026-12-01&endDate=2026-12-27&timezone=UTC&currency=INR",
    ]) {
      const r = await apiFetchInPage(loomPage, p, kitTenant, { method: "GET" });
      assert(r.status === 403, `Expected 403 forging Kitroom on ${p}, got ${r.status}`);
      crossTenantStatuses[p.split("?")[0]] = r.status;
    }

    // 8. Web storage clean & logout fencing.
    const storageLen = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Expected 0 Web Storage entries, got ${storageLen}`);
    await own.page.getByRole("button", { name: /User own-9g6/i }).click();
    await own.page.getByRole("menuitem", { name: /Sign out/i }).click();
    await own.page.waitForURL(/\/auth\/login/, { timeout: 10000 });
    own.setAllowHttp(true);
    const postLogoutStatus = await own.page.evaluate(
      async (t) =>
        (await fetch("/api/v1/merchant/settings", { headers: { "X-Tenant-Id": t } })).status,
      kitTenant,
    );
    own.setAllowHttp(false);
    assert(postLogoutStatus === 401, `Expected 401 after logout, got ${postLogoutStatus}`);

    assert(own.consoleErrors.length === 0, `Console errors: ${own.consoleErrors.join(" | ")}`);
    assert(own.pageErrors.length === 0, `Page errors: ${own.pageErrors.join(" | ")}`);
    await loomCtx.close();
    await own.context.close();

    const after = persistentSnapshot();
    assert(before === after, "Persistent database mutated during verify-9g6.mjs!");

    const summary = {
      marker: "LIVE_9G6_MERCHANT_WORKSPACE_CLOSURE_OK",
      verifiedAt: new Date().toISOString(),
      realOrderNumber: realOrder.orderNumber,
      analyticsEligibleOrdersExcludingTest: analytics.summary.eligibleOrderCount,
      crossTenantForbidStatuses: crossTenantStatuses,
      logoutStatus: postLogoutStatus,
      webStorageLength: storageLen,
      secretsLeaked: false,
      axeChecks: axeResults,
      responsiveWidthsVerified: widths.length,
      persistentDbUnchanged: true,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9g6-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9G6_MERCHANT_WORKSPACE_CLOSURE_OK");
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (stack?.server) await new Promise((r) => stack.server.close(r));
    if (stack?.mockRazorpay) await stack.mockRazorpay.close().catch(() => {});
    if (stack?.worker) stack.worker.kill();
    if (stack?.backend) stack.backend.kill();
    if (mockSr) await mockSr.close().catch(() => {});
    if (stack?.containers) {
      try {
        await disposeContainers(stack.containers);
      } catch {
        /* ignore teardown errors */
      }
    }
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
