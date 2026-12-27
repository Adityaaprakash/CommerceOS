import { execFileSync } from "node:child_process";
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
  createVerifiedShopper,
  storefrontRequest,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9g");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

function startMockShiprocketDouble() {
  let failAuth = false;
  const server = http.createServer((req, res) => {
    const urlObj = new URL(req.url || "/", "http://127.0.0.1");
    req.resume();
    req.on("end", () => {
      const send = (status, data) => {
        const body = JSON.stringify(data);
        res.writeHead(status, {
          "Content-Type": "application/json",
          "Content-Length": Buffer.byteLength(body),
        });
        res.end(body);
      };
      if (urlObj.pathname === "/v1/external/auth/login") {
        if (failAuth) {
          send(503, { message: "Simulated courier outage" });
          return;
        }
        send(200, { token: "mock_sr_token_9g3" });
        return;
      }
      if (urlObj.pathname === "/v1/external/orders") {
        send(200, { data: [] });
        return;
      }
      if (urlObj.pathname === "/v1/external/courier/serviceability/") {
        send(200, { data: { available_courier_companies: [] } });
        return;
      }
      send(404, { message: "Not found" });
    });
  });
  return new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const addr = server.address();
      resolve({
        url: `http://127.0.0.1:${addr.port}`,
        setFailAuth: (v) => {
          failAuth = v;
        },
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
    shipping: JSON.parse(
      persistentSql(
        "SELECT json_build_object('shippingZones',(SELECT count(*) FROM shipping_zones),'shippingConnections',(SELECT count(*) FROM shipping_connections),'paymentConnections',(SELECT count(*) FROM payment_connections),'taxRules',(SELECT count(*) FROM tax_rules))::text;",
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

async function enrollAndOpen(browser, origin, email, password, workspaceLabel = /Kitroom/i) {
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
  const pickerBtn = page.getByRole("button", { name: workspaceLabel });
  const heading = page.getByRole("heading", { name: /merchant workspace/i });
  await Promise.race([
    pickerBtn.waitFor({ timeout: 15000 }).catch(() => {}),
    heading.waitFor({ timeout: 15000 }).catch(() => {}),
  ]);
  if (await pickerBtn.isVisible().catch(() => false)) await pickerBtn.click();
  await heading.waitFor({ timeout: 15000 });
  return { context, page, secret, consoleErrors, pageErrors, setAllowHttp: (v) => (allowHttp = v) };
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const ownerEmail = `own-9g3-${suffix}@commerceos.example`;
  const fulfilEmail = `ful-9g3-${suffix}@commerceos.example`;
  const managerEmail = `mgr-9g3-${suffix}@commerceos.example`;
  const loomOwnerEmail = `loom-9g3-${suffix}@commerceos.example`;
  const srEmail = `sr-api-${suffix}@commerceos.example`;
  const srPass = `mock_sr_pass_${suffix}_local`;
  const srWh = `mock_sr_wh_${suffix}_local_only`;
  const srRotPass = `mock_sr_rot_${suffix}_local`;

  const before = persistentSnapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });
  let mockSr;
  let stack;
  let browser;

  try {
    mockSr = await startMockShiprocketDouble();
    stack = await bootDisposableOrdersStack({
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
    const kitVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-MTSJ-M' LIMIT 1;`,
    );
    disposable(
      `UPDATE inventory_items SET on_hand = 40, quarantine = 0 WHERE variant_id='${kitVar}';`,
    );

    const emails = [ownerEmail, fulfilEmail, managerEmail, loomOwnerEmail];
    for (const email of emails) {
      await registerMerchantUser(apiOrigin, origin, email, password, `User ${email.split("@")[0]}`);
    }
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN (${emails.map((e) => `'${e}'`).join(",")});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'FULFILMENT','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${fulfilEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${managerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${loomOwnerEmail}';`,
    );

    // Baseline historical Order #1 on seeded zone.
    const shopper = await createVerifiedShopper({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Priya Ship ${suffix}`,
      email: `shop-9g3-${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });
    const add1 = await storefrontRequest({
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
    const q1 = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/checkout/quote",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: { cartVersion: add1.json.version, addressId: shopper.addressId, paymentMethod: "COD" },
    });
    assert(q1.status === 200, `Quote 1 failed: ${q1.status} ${q1.text}`);
    const ord1 = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/checkout/orders",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      extraHeaders: { "Idempotency-Key": `ord-9g3-${suffix}` },
      body: { quoteId: q1.json.quoteId },
    });
    assert(ord1.status === 201, `Order 1 failed: ${ord1.status} ${ord1.text}`);
    const order1ShippingBefore = Number(
      disposable(`SELECT shipping_paise FROM orders WHERE id='${ord1.json.orderId}';`),
    );

    browser = await chromium.launch({ headless: true });
    const own = await enrollAndOpen(browser, origin, ownerEmail, password, /Kitroom/i);

    await own.page.getByRole("link", { name: "Shipping" }).first().click();
    await own.page
      .getByRole("heading", { level: 1, name: /Shipping & courier integrations/i })
      .waitFor({ timeout: 15000 });
    await own.page.getByRole("button", { name: /New shipping zone/i }).waitFor({ timeout: 10000 });

    const axeResults = [];
    axeResults.push(await axeCheck(own.page, "shipping-zones-owner"));

    // Journey G: Create new zone covering 400099 with flat ₹149.50 & COD ₹39.00.
    await own.page.getByRole("button", { name: /New shipping zone/i }).click();
    const zdlg = own.page.getByRole("dialog");
    await zdlg.waitFor({ timeout: 5000 });
    axeResults.push(await axeCheck(own.page, "shipping-zone-create-dialog"));
    await zdlg.getByLabel(/Zone name/i).fill(`Express 9G3 ${suffix}`);
    await zdlg.getByLabel(/Serviceable Indian PIN codes/i).fill("400099, 400098");
    await zdlg.getByLabel(/Flat shipping charge/i).fill("149.50");
    await zdlg.getByLabel(/COD fee \(INR\)/i).fill("39.00");
    await zdlg.getByRole("button", { name: "Create zone" }).click();
    await own.page.getByText("Shipping zone created").waitFor({ timeout: 10000 });

    const createdZoneId = disposable(
      `SELECT id FROM shipping_zones WHERE tenant_id='${kitTenant}'::uuid AND name='Express 9G3 ${suffix}' LIMIT 1;`,
    );
    assert(createdZoneId.length > 0, "Created shipping zone missing from disposable DB");

    await own.page.screenshot({
      path: path.join(evidenceDir, "9g3-shipping-zones-desktop.png"),
      fullPage: true,
    });
    await checkWidths(
      own.page,
      "shipping-zones-owner",
      path.join(evidenceDir, "9g3-shipping-zones-mobile.png"),
    );

    // Check active PIN overlap 409 conflict cleanly.
    await own.page.getByRole("button", { name: /New shipping zone/i }).click();
    const ovDlg = own.page.getByRole("dialog");
    await ovDlg.getByLabel(/Zone name/i).fill(`Overlap ${suffix}`);
    await ovDlg.getByLabel(/Serviceable Indian PIN codes/i).fill("400099");
    own.setAllowHttp(true);
    await ovDlg.getByRole("button", { name: "Create zone" }).click();
    await ovDlg.getByText(/cannot share a postal code/i).waitFor({ timeout: 8000 });
    own.setAllowHttp(false);
    await ovDlg.getByRole("button", { name: "Cancel" }).click();

    // Verify checkout serviceability reflects 400099 zone and rejects 899999 unsupported PIN.
    const add2 = await storefrontRequest({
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
    const addrRes = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/account/addresses",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: {
        recipientName: "Priya Ship",
        phone: "9876543210",
        line1: "42 Marine Drive",
        city: "Mumbai",
        stateCode: "MH",
        postalCode: "400099",
        country: "IN",
        defaultFlag: false,
      },
    });
    assert(
      addrRes.status === 201 || addrRes.status === 200,
      `Address 400099 failed: ${addrRes.status} ${addrRes.text}`,
    );
    const q2 = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/checkout/quote",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: { cartVersion: add2.json.version, addressId: addrRes.json.id, paymentMethod: "COD" },
    });
    assert(q2.status === 200, `Quote 2 (400099) failed: ${q2.status} ${q2.text}`);
    assert(
      Number(q2.json?.shippingPayable?.amountMinor) === 14950,
      `Expected shippingPayable 14950, got ${JSON.stringify(q2.json?.shippingPayable)}`,
    );
    assert(
      Number(q2.json?.codFee?.amountMinor) === 3900,
      `Expected codFee 3900, got ${JSON.stringify(q2.json?.codFee)}`,
    );

    const unsupSvc = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "GET",
      requestPath: "/api/v1/storefront/serviceability?postalCode=899999",
    });
    assert(
      unsupSvc.status === 200 && unsupSvc.json?.serviceable === false,
      `Expected 899999 unserviceable, got ${unsupSvc.status} ${unsupSvc.text}`,
    );

    const order1ShippingAfter = Number(
      disposable(`SELECT shipping_paise FROM orders WHERE id='${ord1.json.orderId}';`),
    );
    assert(order1ShippingAfter === order1ShippingBefore, "Historical Order #1 shipping changed!");

    // Journey H: Shiprocket connection management (TEST, MFA, outage, 412 rotate, disable).
    await own.page.getByRole("tab", { name: /Shiprocket integration/i }).click();
    await own.page.getByRole("button", { name: "Configure TEST" }).waitFor({ timeout: 10000 });
    axeResults.push(await axeCheck(own.page, "shiprocket-empty-owner"));

    expireMfa(ownerEmail);
    await own.page.getByRole("button", { name: "Configure TEST" }).click();
    const sdlg = own.page.getByRole("dialog");
    await sdlg.waitFor({ timeout: 5000 });
    axeResults.push(await axeCheck(own.page, "shiprocket-configure-dialog"));
    await sdlg.getByLabel(/External Shiprocket account ID/i).fill(`sr_kit_${suffix}`);
    await sdlg.getByLabel(/Pickup location name/i).fill("Primary");
    await sdlg.getByLabel(/Shiprocket API email/i).fill(srEmail);
    await sdlg.getByRole("textbox", { name: /^Shiprocket API password/i }).fill(srPass);
    await sdlg.getByRole("textbox", { name: /^Webhook secret/i }).fill(srWh);
    own.setAllowHttp(true);
    await sdlg.getByRole("button", { name: "Save TEST credentials" }).click();
    const mfaHeading = own.page.getByText(/Confirm your identity/i);
    await mfaHeading.waitFor({ timeout: 8000 });
    const mfaDlg = mfaHeading.locator("xpath=ancestor::*[@role='dialog'][1]");
    await mfaDlg.getByLabel(/6-digit|verification code/i).fill(generateTotp(own.secret));
    await mfaDlg.getByRole("button", { name: /Verify/i }).click();
    own.setAllowHttp(false);
    await own.page.getByText("Shiprocket TEST connection configured").waitFor({ timeout: 10000 });

    const domText = await own.page.textContent("body");
    assert(!domText.includes(srPass), "Shiprocket password leaked in DOM!");
    assert(!domText.includes(srWh), "Shiprocket webhook secret leaked in DOM!");
    assert(!domText.includes(srEmail), "Full Shiprocket email leaked in DOM!");

    // Verify Test connection -> VERIFIED.
    await own.page.getByRole("button", { name: /Test connection/i }).click();
    await own.page.getByText("Shiprocket TEST credentials verified").waitFor({ timeout: 10000 });

    await own.page.screenshot({
      path: path.join(evidenceDir, "9g3-shiprocket-desktop.png"),
      fullPage: true,
    });
    axeResults.push(await axeCheck(own.page, "shiprocket-verified-owner"));
    await checkWidths(
      own.page,
      "shiprocket-verified-owner",
      path.join(evidenceDir, "9g3-shiprocket-mobile.png"),
    );

    // Provider outage test (503) -> error surfaced cleanly without removing connection.
    mockSr.setFailAuth(true);
    own.setAllowHttp(true);
    await own.page.getByRole("button", { name: /Test connection/i }).click();
    await own.page
      .getByText(/Shiprocket TEST validation failed|Could not test/i)
      .waitFor({ timeout: 10000 });
    own.setAllowHttp(false);
    mockSr.setFailAuth(false);

    // 412 conflict rotation recovery.
    const sConnId = disposable(
      `SELECT id FROM shipping_connections WHERE tenant_id='${kitTenant}'::uuid AND mode='TEST' AND status='ACTIVE' LIMIT 1;`,
    );
    await own.page.getByRole("button", { name: /Rotate credentials/i }).click();
    const rdlg = own.page.getByRole("dialog");
    await rdlg.getByLabel(/Shiprocket API email/i).fill(srEmail);
    await rdlg.getByRole("textbox", { name: /^Shiprocket API password/i }).fill(srRotPass);
    disposable(
      `UPDATE shipping_connections SET version = version + 1 WHERE id='${sConnId}'::uuid;`,
    );
    own.setAllowHttp(true);
    await rdlg.getByRole("button", { name: "Rotate credentials" }).click();
    await rdlg.getByText("Connection version conflict").waitFor({ timeout: 8000 });
    own.setAllowHttp(false);
    await rdlg.getByRole("button", { name: /Reload latest/i }).click();
    await rdlg
      .getByText("Connection version conflict")
      .waitFor({ state: "detached", timeout: 8000 });
    await rdlg.getByLabel(/Shiprocket API email/i).fill(srEmail);
    await rdlg.getByRole("textbox", { name: /^Shiprocket API password/i }).fill(srRotPass);
    await rdlg.getByRole("button", { name: "Rotate credentials" }).click();
    await own.page.getByText("Shiprocket TEST credentials rotated").waitFor({ timeout: 10000 });

    // Confirm zero plaintext secrets in audit_logs.
    const leakCount = Number(
      disposable(
        `SELECT count(*) FROM audit_logs WHERE tenant_id='${kitTenant}'::uuid AND (safe_diff::text LIKE '%${srPass}%' OR safe_diff::text LIKE '%${srWh}%' OR safe_diff::text LIKE '%${srRotPass}%' OR safe_diff::text LIKE '%${srEmail}%');`,
      ),
    );
    assert(leakCount === 0, "Plaintext Shiprocket credential leaked into audit_logs!");

    // Disable connection cleanly.
    await own.page.getByRole("button", { name: "Disable" }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Disable connection" }).click();
    await own.page.getByText("Shiprocket TEST connection disabled").waitFor({ timeout: 10000 });

    const storageLen = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, "Browser storage not empty!");
    assert(own.consoleErrors.length === 0, `Owner console errors: ${own.consoleErrors.join("; ")}`);
    assert(own.pageErrors.length === 0, `Owner page errors: ${own.pageErrors.join("; ")}`);

    // Journey I: RBAC & cross-tenant isolation.
    const fulSess = await loginMerchantBrowser(browser, origin, fulfilEmail, password, /Kitroom/i);
    const fulZones = await apiFetchInPage(fulSess.page, "/merchant/shipping-zones", kitTenant);
    const fulConn = await apiFetchInPage(
      fulSess.page,
      "/merchant/integrations/shipping",
      kitTenant,
    );
    assert(
      fulZones.status === 403 && fulConn.status === 403,
      `FULFILMENT must be 403: ${fulZones.status}/${fulConn.status}`,
    );
    await fulSess.context.close();

    const mgrSess = await loginMerchantBrowser(browser, origin, managerEmail, password, /Kitroom/i);
    const mgrConn = await apiFetchInPage(
      mgrSess.page,
      "/merchant/integrations/shipping",
      kitTenant,
    );
    assert(
      mgrConn.status === 403,
      `MANAGER shipping credentials must be 403, got ${mgrConn.status}`,
    );
    await mgrSess.context.close();

    const loom = await enrollAndOpen(browser, origin, loomOwnerEmail, password, /Loomcraft/i);
    const forgedZones = await apiFetchInPage(loom.page, "/merchant/shipping-zones", kitTenant);
    const forgedConns = await apiFetchInPage(
      loom.page,
      "/merchant/integrations/shipping",
      kitTenant,
    );
    assert(
      forgedZones.status === 403 && forgedConns.status === 403,
      "Forged X-Tenant-Id must be 403",
    );
    const crossZone = await apiFetchInPage(
      loom.page,
      `/merchant/shipping-zones/${createdZoneId}`,
      loomTenant,
    );
    const crossConn = await apiFetchInPage(
      loom.page,
      `/merchant/integrations/shipping/${sConnId}`,
      loomTenant,
    );
    assert(
      crossZone.status === 404 && crossConn.status === 404,
      `Cross-tenant must be 404: ${crossZone.status}/${crossConn.status}`,
    );
    await loom.context.close();
    await own.context.close();

    const after = persistentSnapshot();
    assert(before === after, "Persistent PostgreSQL state changed during 9G.3 verification!");

    const summary = {
      checkpoint: "9G.3",
      marker: "LIVE_9G3_SHIPPING_CONFIGURATION_AND_INTEGRATION_OK",
      syntheticProviderOnly: true,
      realShiprocketGate: "REAL_SHIPROCKET_VERIFICATION_PENDING",
      quoteShippingPaise: 14950,
      quoteCodFeePaise: 3900,
      unsupportedPinServiceable: false,
      order1ShippingBefore,
      order1ShippingAfter,
      overlapConflict409Verified: true,
      stepUpMfaVerified: true,
      outage503HandledCleanly: true,
      rotationConflict412Recovered: true,
      disableVerified: true,
      secretsLeakedInDomOrAudit: 0,
      fulfilmentZonesStatus: fulZones.status,
      fulfilmentConnStatus: fulConn.status,
      managerConnStatus: mgrConn.status,
      crossTenantForgedStatus: 403,
      crossTenantZoneStatus: crossZone.status,
      crossTenantConnStatus: crossConn.status,
      axeChecks: axeResults,
      responsiveWidthsChecked: widths.length,
      browserStorageLength: storageLen,
      persistentDbUnchanged: true,
      consoleErrors: 0,
      pageErrors: 0,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9g3-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9G3_SHIPPING_CONFIGURATION_AND_INTEGRATION_OK");
    console.log(JSON.stringify(summary, null, 2));
  } catch (err) {
    console.error("VERIFY_9G3_INNER_ERROR:", err);
    throw err;
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (stack?.server) await new Promise((r) => stack.server.close(r));
    if (stack?.mockRazorpay) await stack.mockRazorpay.close().catch(() => {});
    if (stack?.worker) stack.worker.kill();
    if (stack?.backend) stack.backend.kill();
    if (stack?.containers) disposeContainers(stack.containers);
    if (mockSr) await mockSr.close().catch(() => {});
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((err) => {
    console.error("VERIFY_9G3_FAILED:", err);
    process.exit(1);
  });
}
