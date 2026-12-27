import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";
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
    integrations: JSON.parse(
      persistentSql(
        "SELECT json_build_object('paymentConnections',(SELECT count(*) FROM payment_connections),'shippingConnections',(SELECT count(*) FROM shipping_connections),'shippingZones',(SELECT count(*) FROM shipping_zones),'taxRules',(SELECT count(*) FROM tax_rules))::text;",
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
  const ownerEmail = `own-9g2-${suffix}@commerceos.example`;
  const financeEmail = `fin-9g2-${suffix}@commerceos.example`;
  const managerEmail = `mgr-9g2-${suffix}@commerceos.example`;
  const loomOwnerEmail = `loom-9g2-${suffix}@commerceos.example`;

  // Strictly synthetic non-production credentials for local mock Razorpay double.
  const synthKeyId = `rzp_test_9G2${suffix.toUpperCase()}01`;
  const synthKeySecret = `synth_secret_${suffix}_9g2_local_only`;
  const synthWebhookSecret = `synth_whsec_${suffix}_9g2_local_only`;
  const synthRotKeyId = `rzp_test_9G2${suffix.toUpperCase()}02`;
  const synthRotSecret = `synth_rot_${suffix}_9g2_local_only`;

  const before = persistentSnapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });
  let stack;
  let browser;

  try {
    stack = await bootDisposableOrdersStack({ withRazorpay: true });
    const { origin, apiOrigin } = stack;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const emails = [ownerEmail, financeEmail, managerEmail, loomOwnerEmail];
    for (const email of emails) {
      await registerMerchantUser(apiOrigin, origin, email, password, `User ${email.split("@")[0]}`);
    }
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN (${emails.map((e) => `'${e}'`).join(",")});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'FINANCE','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${financeEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${managerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${loomOwnerEmail}';`,
    );

    browser = await chromium.launch({ headless: true });
    const own = await enrollAndOpen(browser, origin, ownerEmail, password, /Kitroom/i);

    await own.page.getByRole("link", { name: "Payments" }).first().click();
    await own.page
      .getByRole("heading", { level: 1, name: "Payment integrations" })
      .waitFor({ timeout: 15000 });
    const axeResults = [];
    axeResults.push(await axeCheck(own.page, "payments-empty-owner"));
    await checkWidths(own.page, "payments-empty-owner");

    // Journey D: Configure TEST connection after forcing expired MFA -> step-up TOTP modal.
    expireMfa(ownerEmail);
    await own.page.getByRole("button", { name: "Configure TEST" }).click();
    const dlg = own.page.getByRole("dialog");
    await dlg.waitFor({ timeout: 5000 });
    axeResults.push(await axeCheck(own.page, "payments-configure-dialog"));
    await dlg.getByLabel(/External Razorpay account ID/i).fill(`acc_kit_${suffix}`);
    await dlg.getByLabel(/Razorpay TEST Key ID/i).fill(synthKeyId);
    await dlg.getByRole("textbox", { name: /^Razorpay Key Secret/i }).fill(synthKeySecret);
    await dlg.getByRole("textbox", { name: /^Webhook secret/i }).fill(synthWebhookSecret);

    own.setAllowHttp(true);
    await dlg.getByRole("button", { name: "Save TEST credentials" }).click();
    const mfaHeading = own.page.getByText(/Confirm your identity/i);
    await mfaHeading.waitFor({ timeout: 8000 });
    const mfaDlg = mfaHeading.locator("xpath=ancestor::*[@role='dialog'][1]");
    await mfaDlg.getByLabel(/6-digit|verification code/i).fill(generateTotp(own.secret));
    await mfaDlg.getByRole("button", { name: /Verify/i }).click();
    own.setAllowHttp(false);
    await own.page.getByText("Razorpay TEST connection configured").waitFor({ timeout: 10000 });

    // Confirm raw secrets are NOT present in DOM, storage, or audit_logs.
    const bodyText = await own.page.textContent("body");
    assert(!bodyText.includes(synthKeySecret), "Key secret leaked into DOM!");
    assert(!bodyText.includes(synthWebhookSecret), "Webhook secret leaked into DOM!");
    assert(!bodyText.includes(synthKeyId), "Full Key ID leaked into DOM!");

    // Test connection against synthetic mock Razorpay double.
    await own.page.getByRole("button", { name: /Test connection/i }).click();
    await own.page.getByText("Razorpay TEST credentials verified").waitFor({ timeout: 10000 });

    await own.page.screenshot({
      path: path.join(evidenceDir, "9g2-payments-desktop.png"),
      fullPage: true,
    });
    axeResults.push(await axeCheck(own.page, "payments-verified-owner"));
    await checkWidths(
      own.page,
      "payments-verified-owner",
      path.join(evidenceDir, "9g2-payments-mobile.png"),
    );

    // Journey E: Credential rotation + 412 conflict reload recovery + audit check.
    const connId = disposable(
      `SELECT id FROM payment_connections WHERE tenant_id='${kitTenant}'::uuid AND mode='TEST' AND status='ACTIVE' LIMIT 1;`,
    );
    assert(connId.length > 0, "Expected active TEST payment_connection row");
    await own.page.getByRole("button", { name: /Rotate credentials/i }).click();
    const rotDlg = own.page.getByRole("dialog");
    await rotDlg.getByLabel(/Razorpay TEST Key ID/i).fill(synthRotKeyId);
    await rotDlg.getByRole("textbox", { name: /^Razorpay Key Secret/i }).fill(synthRotSecret);
    // Out-of-band version bump triggers 412.
    disposable(`UPDATE payment_connections SET version = version + 1 WHERE id='${connId}'::uuid;`);
    own.setAllowHttp(true);
    await rotDlg.getByRole("button", { name: "Rotate credentials" }).click();
    await rotDlg.getByText("Connection version conflict").waitFor({ timeout: 8000 });
    own.setAllowHttp(false);
    await rotDlg.getByRole("button", { name: /Reload latest/i }).click();
    await rotDlg
      .getByText("Connection version conflict")
      .waitFor({ state: "detached", timeout: 8000 });
    await rotDlg.getByLabel(/Razorpay TEST Key ID/i).fill(synthRotKeyId);
    await rotDlg.getByRole("textbox", { name: /^Razorpay Key Secret/i }).fill(synthRotSecret);
    await rotDlg.getByRole("button", { name: "Rotate credentials" }).click();
    await own.page.getByText("Razorpay TEST credentials rotated").waitFor({ timeout: 10000 });

    // Confirm zero plaintext secrets leaked into audit_logs.
    const secretLeaks = Number(
      disposable(
        `SELECT count(*) FROM audit_logs WHERE tenant_id='${kitTenant}'::uuid AND (safe_diff::text LIKE '%${synthKeySecret}%' OR safe_diff::text LIKE '%${synthWebhookSecret}%' OR safe_diff::text LIKE '%${synthRotSecret}%' OR safe_diff::text LIKE '%${synthKeyId}%' OR safe_diff::text LIKE '%${synthRotKeyId}%');`,
      ),
    );
    assert(secretLeaks === 0, "Plaintext secret or full Key ID leaked into audit_logs!");

    // Disable connection via ConfirmDialog.
    await own.page.getByRole("button", { name: "Disable" }).click();
    const disableDlg = own.page.getByRole("dialog");
    await disableDlg.getByRole("button", { name: "Disable connection" }).click();
    await own.page.getByText("Razorpay TEST connection disabled").waitFor({ timeout: 10000 });

    const storageLen = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, "Browser storage not empty!");
    assert(own.consoleErrors.length === 0, `Owner console errors: ${own.consoleErrors.join("; ")}`);
    assert(own.pageErrors.length === 0, `Owner page errors: ${own.pageErrors.join("; ")}`);

    // Journey F: RBAC + cross-tenant isolation.
    const finSess = await loginMerchantBrowser(browser, origin, financeEmail, password, /Kitroom/i);
    await finSess.page.getByRole("link", { name: "Payments" }).first().click();
    await finSess.page.getByText("Gateway credentials restricted").waitFor({ timeout: 10000 });
    const finApi = await apiFetchInPage(finSess.page, "/merchant/integrations/payments", kitTenant);
    assert(finApi.status === 403, `FINANCE GET payments must be 403, got ${finApi.status}`);
    await finSess.context.close();

    const mgrSess = await loginMerchantBrowser(browser, origin, managerEmail, password, /Kitroom/i);
    const mgrApi = await apiFetchInPage(mgrSess.page, "/merchant/integrations/payments", kitTenant);
    assert(mgrApi.status === 403, `MANAGER GET payments must be 403, got ${mgrApi.status}`);
    await mgrSess.context.close();

    const loom = await enrollAndOpen(browser, origin, loomOwnerEmail, password, /Loomcraft/i);
    const forgedList = await apiFetchInPage(
      loom.page,
      "/merchant/integrations/payments",
      kitTenant,
    );
    assert(
      forgedList.status === 403,
      `Forged X-Tenant-Id payments must be 403, got ${forgedList.status}`,
    );
    const crossConn = await apiFetchInPage(
      loom.page,
      `/merchant/integrations/payments/${connId}`,
      loomTenant,
    );
    assert(
      crossConn.status === 404,
      `Cross-tenant payment connection must be 404, got ${crossConn.status}`,
    );
    await loom.context.close();
    await own.context.close();

    const after = persistentSnapshot();
    assert(before === after, "Persistent PostgreSQL state changed during 9G.2 verification!");

    const summary = {
      checkpoint: "9G.2",
      marker: "LIVE_9G2_PAYMENT_INTEGRATIONS_SECURITY_OK",
      syntheticProviderOnly: true,
      realRazorpayGate: "REAL_RAZORPAY_TEST_VERIFICATION_PENDING",
      stepUpMfaVerified: true,
      rotationConflict412Recovered: true,
      disableVerified: true,
      secretsLeakedInDomOrAudit: 0,
      financeScopeStatus: finApi.status,
      managerScopeStatus: mgrApi.status,
      crossTenantForgedStatus: forgedList.status,
      crossTenantConnectionStatus: crossConn.status,
      axeChecks: axeResults,
      responsiveWidthsChecked: widths.length,
      browserStorageLength: storageLen,
      persistentDbUnchanged: true,
      consoleErrors: 0,
      pageErrors: 0,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9g2-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9G2_PAYMENT_INTEGRATIONS_SECURITY_OK");
    console.log(JSON.stringify(summary, null, 2));
  } catch (err) {
    console.error("VERIFY_9G2_INNER_ERROR:", err);
    throw err;
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (stack?.server) await new Promise((r) => stack.server.close(r));
    if (stack?.mockRazorpay) await stack.mockRazorpay.close().catch(() => {});
    if (stack?.worker) stack.worker.kill();
    if (stack?.backend) stack.backend.kill();
    if (stack?.containers) disposeContainers(stack.containers);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((err) => {
    console.error("VERIFY_9G2_FAILED:", err);
    process.exit(1);
  });
}
