import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import { createRequire } from "node:module";
import path from "node:path";
import { assert, disposable, root, snapshot, widths } from "./verify-9c2.mjs";
import { disposeContainers, loginMerchantBrowser, registerMerchantUser } from "./verify-9c5.mjs";
import { apiFetchInPage, bootDisposableOrdersStack } from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9g");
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
        "SELECT json_build_object('onboarding',(SELECT count(*) FROM onboarding_states),'paymentAttempts',(SELECT count(*) FROM payment_attempts),'orders',(SELECT count(*) FROM orders))::text;",
      ),
    ),
  });
}

function startControllableMockRazorpay(port = 19112) {
  let seq = 0;
  let failOrders = false;
  const orders = new Map();
  const server = http.createServer((req, res) => {
    const url = new URL(req.url || "/", `http://127.0.0.1:${port}`);
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      const raw = Buffer.concat(chunks).toString("utf8");
      let body = {};
      try {
        body = raw ? JSON.parse(raw) : {};
      } catch {
        /* ignore */
      }
      const sendJson = (status, data) => {
        res.writeHead(status, { "Content-Type": "application/json" });
        res.end(JSON.stringify(data));
      };
      if (req.method === "GET" && url.pathname === "/v1/orders") {
        const items = Array.from(orders.values());
        return sendJson(200, { entity: "collection", count: items.length, items });
      }
      if (req.method === "POST" && url.pathname === "/v1/orders") {
        if (failOrders) {
          return sendJson(502, {
            error: { code: "SERVER_ERROR", description: "Simulated TEST provider 502 outage" },
          });
        }
        const id = `order_mock_9g5_${++seq}`;
        const order = {
          id,
          entity: "order",
          amount: Number(body.amount ?? 0),
          currency: body.currency ?? "INR",
          receipt: body.receipt ?? "",
          status: "created",
        };
        orders.set(id, order);
        return sendJson(200, order);
      }
      return sendJson(404, { error: { code: "NOT_FOUND", description: url.pathname } });
    });
  });

  return new Promise((resolve) => {
    server.listen(port, "127.0.0.1", () => {
      resolve({
        baseUrl: `http://127.0.0.1:${port}`,
        setFailOrders: (v) => {
          failOrders = v;
        },
        close: () => new Promise((done) => server.close(done)),
      });
    });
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
  const ownerEmail = `own-9g5-${suffix}@commerceos.example`;
  const managerEmail = `mgr-9g5-${suffix}@commerceos.example`;
  const synthKeyId = `rzp_test_9G5${suffix.toUpperCase()}01`;
  const synthKeySecret = `synth_secret_${suffix}_9g5_local`;
  const synthWebhookSecret = `synth_whsec_${suffix}_9g5_local`;

  const before = persistentSnapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });
  let mockRzp;
  let stack;
  let browser;

  try {
    mockRzp = await startControllableMockRazorpay(19112);
    stack = await bootDisposableOrdersStack({
      withRazorpay: false,
      extraEnv: {
        COMMERCEOS_PAYMENTS_RAZORPAY_BASE_URL: mockRzp.baseUrl,
        COMMERCEOS_PAYMENTS_RAZORPAY_ALLOW_CUSTOM_BASE_URL: "true",
        COMMERCEOS_PAYMENTS_KEK_KEY: crypto.randomBytes(32).toString("base64"),
      },
    });
    const { origin, apiOrigin } = stack;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");

    for (const email of [ownerEmail, managerEmail]) {
      await registerMerchantUser(apiOrigin, origin, email, password, `User ${email.split("@")[0]}`);
    }

    const seeded = disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN ('${ownerEmail}','${managerEmail}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${managerEmail}';
       UPDATE tenant_settings
       SET legal_name='Kitroom Sports Pvt Ltd',
           support_email='support@kitroom.example',
           grievance_officer_name='Priya Rao',
           grievance_officer_contact='grievance@kitroom.example',
           gst_registration_type='UNREGISTERED'
       WHERE tenant_id='${kitTenant}'::uuid;
       UPDATE shipping_zones SET active=false WHERE tenant_id='${kitTenant}'::uuid;
       WITH loc AS (
         SELECT id FROM stock_locations WHERE tenant_id='${kitTenant}'::uuid AND active=true LIMIT 1
       ), prod AS (
         INSERT INTO products(id,tenant_id,title,slug,status,published_at,version,created_at,updated_at)
         VALUES (gen_random_uuid(),'${kitTenant}'::uuid,'AA Onboarding Jersey','onb-jersey-${suffix}','PUBLISHED',now(),1,now(),now())
         RETURNING id
       ), var AS (
         INSERT INTO product_variants(id,tenant_id,product_id,sku,option_signature,price_paise,currency,active,weight_g,version,created_at,updated_at)
         SELECT gen_random_uuid(),'${kitTenant}'::uuid,prod.id,'ONB-${suffix.toUpperCase()}-M','M',149900,'INR',true,300,1,now(),now() FROM prod
         RETURNING id
       ), inv AS (
         INSERT INTO inventory_items(id,tenant_id,variant_id,location_id,on_hand,reserved,allocated,quarantine,version,created_at,updated_at)
         SELECT gen_random_uuid(),'${kitTenant}'::uuid,var.id,loc.id,10,0,0,0,1,now(),now() FROM var,loc
         RETURNING variant_id
       ), sz AS (
         INSERT INTO shipping_zones(id,tenant_id,name,postal_rules,method,rate_rules,cod_rules,active,version,created_at,updated_at)
         VALUES (gen_random_uuid(),'${kitTenant}'::uuid,'BLR 9G5','{"pins":["560095"]}'::jsonb,'FLAT','{"flatChargePaise":7500}'::jsonb,'{"enabled":false}'::jsonb,true,1,now(),now())
         RETURNING id
       )
       SELECT variant_id::text FROM inv;`,
    );
    const variantId = seeded.split(/\r?\n/).filter(Boolean).pop().trim();
    assert(variantId && variantId.length > 20, `Missing seeded variantId: ${seeded}`);

    browser = await chromium.launch({ headless: true });
    const own = await enrollAndOpen(browser, origin, ownerEmail, password, /Kitroom/i);

    // 1. Open /onboarding before TEST Razorpay connection -> cannot run yet.
    await own.page.getByRole("link", { name: "Onboarding" }).first().click();
    await own.page
      .getByRole("heading", { level: 1, name: "Onboarding & readiness" })
      .waitFor({ timeout: 15000 });
    await own.page.getByText(/Phase 10A/i).waitFor({ timeout: 5000 });
    await own.page.getByText("TEST checkout prerequisites incomplete").waitFor({ timeout: 5000 });
    const fakePublishCount = await own.page
      .getByRole("button", { name: /publish storefront/i })
      .count();
    assert(fakePublishCount === 0, "Fake storefront publish button must not exist");
    const axeResults = [];
    axeResults.push(await axeCheck(own.page, "onboarding-incomplete-owner"));

    // 2. Configure & verify TEST Razorpay connection on /payments.
    await own.page.getByRole("link", { name: "Payments" }).first().click();
    await own.page
      .getByRole("heading", { level: 1, name: "Payment integrations" })
      .waitFor({ timeout: 15000 });
    expireMfa(ownerEmail);
    await own.page.getByRole("button", { name: "Configure TEST" }).click();
    const payDlg = own.page.getByRole("dialog");
    await payDlg.getByLabel(/External Razorpay account ID/i).fill(`acc_9g5_${suffix}`);
    await payDlg.getByLabel(/Razorpay TEST Key ID/i).fill(synthKeyId);
    await payDlg.getByRole("textbox", { name: /^Razorpay Key Secret/i }).fill(synthKeySecret);
    await payDlg.getByRole("textbox", { name: /^Webhook secret/i }).fill(synthWebhookSecret);
    own.setAllowHttp(true);
    await payDlg.getByRole("button", { name: "Save TEST credentials" }).click();
    const payMfaHeading = own.page.getByText(/Confirm your identity/i);
    await payMfaHeading.waitFor({ timeout: 8000 });
    const payMfaDlg = payMfaHeading.locator("xpath=ancestor::*[@role='dialog'][1]");
    await payMfaDlg.getByLabel(/6-digit|verification code/i).fill(generateTotp(own.secret));
    await payMfaDlg.getByRole("button", { name: /Verify/i }).click();
    own.setAllowHttp(false);
    await own.page.getByText("Razorpay TEST connection configured").waitFor({ timeout: 10000 });
    await own.page.getByRole("button", { name: /Test connection/i }).click();
    await own.page.getByText("Razorpay TEST credentials verified").waitFor({ timeout: 10000 });

    // 3. Return to /onboarding -> runner ready!
    await own.page.getByRole("link", { name: "Onboarding" }).first().click();
    await own.page
      .getByRole("button", { name: /run isolated test checkout/i })
      .waitFor({ timeout: 15000 });

    // 4. Unserviceable PIN returns 422 and leaves unverified.
    own.setAllowHttp(true);
    const badPinRes = await apiFetchInPage(
      own.page,
      "/merchant/onboarding/test-checkout",
      kitTenant,
      {
        method: "POST",
        extraHeaders: {
          "Idempotency-Key": `onb-bad-pin-${suffix}`,
        },
        body: { variantId, quantity: 1, postalCode: "899999" },
      },
    );
    own.setAllowHttp(false);
    assert(
      badPinRes.status === 422,
      `Expected 422 for unserviceable PIN, got ${badPinRes.status}: ${badPinRes.text}`,
    );
    const verifiedAfterBadPin = disposable(
      `SELECT COALESCE(test_checkout_verified_at::text, '') FROM onboarding_states WHERE tenant_id='${kitTenant}'::uuid;`,
    );
    assert(verifiedAfterBadPin === "", "Unserviceable PIN must not verify test checkout");

    // 5. Mock Razorpay returns 502 -> failure UI, unverified, stock hold released!
    mockRzp.setFailOrders(true);
    expireMfa(ownerEmail);
    // Select our freshly seeded variant so inventory assertion checks exact variant.
    await own.page.getByLabel(/Published product variant/i).selectOption(variantId);
    await own.page
      .getByLabel(/i confirm this runs an isolated test order without live credentials/i)
      .check();
    own.setAllowHttp(true);
    await own.page.getByRole("button", { name: /run isolated test checkout/i }).click();
    const failMfaHeading = own.page.getByText(/Confirm your identity/i);
    await failMfaHeading.waitFor({ timeout: 8000 });
    const failMfaDlg = failMfaHeading.locator("xpath=ancestor::*[@role='dialog'][1]");
    await failMfaDlg.getByLabel(/6-digit|verification code/i).fill(generateTotp(own.secret));
    await failMfaDlg.getByRole("button", { name: /Verify/i }).click();
    await own.page.getByText(/TEST checkout did not succeed/i).waitFor({ timeout: 15000 });
    const failAlertText = await own.page.locator("[role='alert']").allTextContents();
    assert(
      failAlertText.some((t) => /TEST payment checkout failed/i.test(t)),
      `Expected provider failure message, got: ${JSON.stringify(failAlertText)}`,
    );
    own.setAllowHttp(false);

    const invAfterFail = disposable(
      `SELECT on_hand || ':' || reserved || ':' || allocated || ':' || quarantine FROM inventory_items WHERE tenant_id='${kitTenant}'::uuid AND variant_id='${variantId}'::uuid;`,
    );
    assert(invAfterFail === "10:0:0:0", `Stock hold leaked after provider 502: ${invAfterFail}`);
    const verifiedAfterFail = disposable(
      `SELECT COALESCE(test_checkout_verified_at::text, '') FROM onboarding_states WHERE tenant_id='${kitTenant}'::uuid;`,
    );
    assert(verifiedAfterFail === "", "Provider 502 must not verify test checkout");

    // 6. Restore mock Razorpay -> run successful isolated TEST checkout!
    mockRzp.setFailOrders(false);
    expireMfa(ownerEmail);
    own.setAllowHttp(true);
    await own.page.getByRole("button", { name: /run isolated test checkout/i }).click();
    const okMfaHeading = own.page.getByText(/Confirm your identity/i);
    await okMfaHeading.waitFor({ timeout: 8000 });
    const okMfaDlg = okMfaHeading.locator("xpath=ancestor::*[@role='dialog'][1]");
    await okMfaDlg.getByLabel(/6-digit|verification code/i).fill(generateTotp(own.secret));
    await okMfaDlg.getByRole("button", { name: /Verify/i }).click();
    await own.page.waitForTimeout(1500);
    const verifiedVisible = await own.page
      .getByText(/Isolated TEST checkout verified/i)
      .isVisible()
      .catch(() => false);
    if (!verifiedVisible) {
      const alerts = await own.page.locator("[role='alert']").allTextContents();
      console.error("STEP_6_ALERTS:", JSON.stringify(alerts));
      const step6Body = await own.page.locator("main").textContent();
      console.error("STEP_6_MAIN_TAIL:", step6Body?.slice(-600));
    }
    await own.page.getByText(/Isolated TEST checkout verified/i).waitFor({ timeout: 15000 });
    own.setAllowHttp(false);
    await own.page.getByText("Engineering checks ready").waitFor({ timeout: 10000 });

    // Confirm DB isolation guarantees.
    const testDbCheck = JSON.parse(
      disposable(
        `SELECT json_build_object(
           'testOrders',(SELECT count(*) FROM orders WHERE tenant_id='${kitTenant}'::uuid AND is_test=true),
           'testAttempts',(SELECT count(*) FROM payment_attempts WHERE tenant_id='${kitTenant}'::uuid AND mode='TEST' AND state='PENDING'),
           'inv',(SELECT on_hand || ':' || reserved || ':' || allocated || ':' || quarantine FROM inventory_items WHERE tenant_id='${kitTenant}'::uuid AND variant_id='${variantId}'::uuid),
           'dailyMetrics',(SELECT count(*) FROM daily_metrics WHERE tenant_id='${kitTenant}'::uuid),
           'invoices',(SELECT count(*) FROM invoices WHERE tenant_id='${kitTenant}'::uuid),
           'verified',(SELECT test_checkout_verified_at IS NOT NULL FROM onboarding_states WHERE tenant_id='${kitTenant}'::uuid)
         )::text;`,
      ),
    );
    assert(
      testDbCheck.testOrders >= 1,
      `Expected test orders >= 1, got ${JSON.stringify(testDbCheck)}`,
    );
    assert(
      testDbCheck.testAttempts >= 1,
      `Expected TEST PENDING attempt >= 1, got ${JSON.stringify(testDbCheck)}`,
    );
    assert(
      testDbCheck.inv === "10:0:0:0",
      `Stock must be untouched after TEST checkout: ${testDbCheck.inv}`,
    );
    assert(
      testDbCheck.dailyMetrics === 0,
      `TEST order polluted daily_metrics: ${testDbCheck.dailyMetrics}`,
    );
    assert(testDbCheck.invoices === 0, `TEST order polluted invoices: ${testDbCheck.invoices}`);
    assert(testDbCheck.verified === true, "onboarding_states.test_checkout_verified_at not set");

    const auditText = disposable(
      `SELECT COALESCE(string_agg(COALESCE(safe_diff::text,''), ' '), '') FROM audit_logs WHERE tenant_id='${kitTenant}'::uuid;`,
    );
    assert(!auditText.includes(synthKeySecret), "Key secret leaked into audit_logs");
    assert(!auditText.includes(synthWebhookSecret), "Webhook secret leaked into audit_logs");

    const bodyText = await own.page.textContent("body");
    assert(!bodyText.includes(synthKeySecret), "Key secret leaked into DOM");
    assert(!bodyText.includes(synthWebhookSecret), "Webhook secret leaked into DOM");

    await own.page.evaluate(() => window.scrollTo(0, 0));
    await own.page.screenshot({
      path: path.join(evidenceDir, "9g5-onboarding-desktop.png"),
      fullPage: true,
    });
    axeResults.push(await axeCheck(own.page, "onboarding-verified-owner"));
    await checkWidths(
      own.page,
      "onboarding-verified-owner",
      path.join(evidenceDir, "9g5-onboarding-mobile.png"),
    );

    // 7. Cross-tenant header forgery rejected.
    own.setAllowHttp(true);
    const forgedRes = await apiFetchInPage(own.page, "/merchant/onboarding/readiness", loomTenant, {
      method: "GET",
    });
    own.setAllowHttp(false);
    assert(
      forgedRes.status === 403,
      `Expected 403 for forged X-Tenant-Id, got ${forgedRes.status}`,
    );

    // 8. MANAGER denied UI + API.
    const { context: mgrCtx, page: mgrPage } = await loginMerchantBrowser(
      browser,
      origin,
      managerEmail,
      password,
      /Kitroom/i,
    );
    await mgrPage.goto(`${origin}/onboarding`);
    await mgrPage.getByText("Permission required").waitFor({ timeout: 10000 });
    axeResults.push(await axeCheck(mgrPage, "onboarding-denied-manager"));
    const mgrApi = await apiFetchInPage(mgrPage, "/merchant/onboarding/readiness", kitTenant, {
      method: "GET",
    });
    assert(mgrApi.status === 403, `Expected 403 for MANAGER onboarding API, got ${mgrApi.status}`);
    await mgrCtx.close();

    assert(own.consoleErrors.length === 0, `Console errors: ${own.consoleErrors.join(" | ")}`);
    assert(own.pageErrors.length === 0, `Page errors: ${own.pageErrors.join(" | ")}`);
    await own.context.close();

    const after = persistentSnapshot();
    assert(before === after, "Persistent database mutated during verify-9g5.mjs!");

    const summary = {
      marker: "LIVE_9G5_ONBOARDING_AND_TEST_CHECKOUT_OK",
      verifiedAt: new Date().toISOString(),
      fakePublishButtonCount: fakePublishCount,
      unserviceablePinStatus: badPinRes.status,
      provider502Inventory: invAfterFail,
      provider502StayedUnverified: verifiedAfterFail === "",
      testDbCheck,
      forgedTenantStatus: forgedRes.status,
      managerApiStatus: mgrApi.status,
      secretsLeaked: false,
      axeChecks: axeResults,
      responsiveWidthsVerified: widths.length,
      persistentDbUnchanged: true,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9g5-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9G5_ONBOARDING_AND_TEST_CHECKOUT_OK");
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (stack?.server) await new Promise((r) => stack.server.close(r));
    if (stack?.mockRazorpay) await stack.mockRazorpay.close().catch(() => {});
    if (stack?.worker) stack.worker.kill();
    if (stack?.backend) stack.backend.kill();
    if (mockRzp) await mockRzp.close().catch(() => {});
    if (stack?.containers) {
      try {
        await disposeContainers(stack.containers);
      } catch {
        /* ignore cleanup errors */
      }
    }
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
