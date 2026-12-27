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
  createVerifiedShopper,
  storefrontRequest,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9g");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

const MOD36 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
function makeValidGstin(prefix14) {
  let sum = 0;
  for (let i = 0; i < 14; i += 1) {
    const code = MOD36.indexOf(prefix14[i]);
    const prod = code * (i % 2 === 0 ? 1 : 2);
    sum += Math.floor(prod / 36) + (prod % 36);
  }
  return `${prefix14}${MOD36[(36 - (sum % 36)) % 36]}`;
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
    settingsAndTax: JSON.parse(
      persistentSql(
        "SELECT json_build_object('tenantSettings',(SELECT count(*) FROM tenant_settings),'taxRules',(SELECT count(*) FROM tax_rules),'shippingZones',(SELECT count(*) FROM shipping_zones),'paymentConnections',(SELECT count(*) FROM payment_connections),'shippingConnections',(SELECT count(*) FROM shipping_connections))::text;",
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

async function enrollAndSelectWorkspace(
  browser,
  origin,
  email,
  password,
  workspaceLabel = /Kitroom/i,
) {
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
  if (await pickerBtn.isVisible().catch(() => false)) {
    await pickerBtn.click();
  }
  await heading.waitFor({ timeout: 15000 });
  return { context, page, consoleErrors, pageErrors, setAllowHttp: (v) => (allowHttp = v) };
}

function toDatetimeLocal(iso) {
  const d = new Date(iso);
  const pad = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const ownerEmail = `own-9g1-${suffix}@commerceos.example`;
  const managerEmail = `mgr-9g1-${suffix}@commerceos.example`;
  const financeEmail = `fin-9g1-${suffix}@commerceos.example`;
  const catalogEmail = `cat-9g1-${suffix}@commerceos.example`;
  const fulfilEmail = `ful-9g1-${suffix}@commerceos.example`;
  const loomOwnerEmail = `loom-9g1-${suffix}@commerceos.example`;
  const validGstin = makeValidGstin("29ABCDE1234F1Z");
  const badGstin = validGstin.endsWith("A") ? "29ABCDE1234F1ZB" : "29ABCDE1234F1ZA";
  const before = persistentSnapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });
  let stack;
  let browser;

  try {
    stack = await bootDisposableOrdersStack({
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
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const kitProductInfo = JSON.parse(
      disposable(
        `SELECT json_build_object(
           'productId', p.id,
           'variantId', pv.id,
           'sku', pv.sku,
           'taxClass', p.tax_class,
           'hsnCode', p.hsn_code,
           'pricePaise', pv.price_paise
         )::text
         FROM products p
         JOIN product_variants pv ON pv.product_id = p.id
         JOIN tenants t ON t.id = p.tenant_id
         WHERE t.slug = 'kitroom' AND pv.sku = 'KR-MTSJ-M'
         LIMIT 1;`,
      ),
    );
    disposable(
      `UPDATE inventory_items SET on_hand = 40, quarantine = 0 WHERE variant_id='${kitProductInfo.variantId}';`,
    );

    const emails = [
      ownerEmail,
      managerEmail,
      financeEmail,
      catalogEmail,
      fulfilEmail,
      loomOwnerEmail,
    ];
    for (const email of emails) {
      await registerMerchantUser(apiOrigin, origin, email, password, `User ${email.split("@")[0]}`);
    }
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN (${emails.map((e) => `'${e}'`).join(",")});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${managerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'FINANCE','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${financeEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'CATALOG','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${catalogEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'FULFILMENT','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${fulfilEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${loomOwnerEmail}';`,
    );

    browser = await chromium.launch({ headless: true });

    // Place baseline historical order #1 BEFORE updating tax rules.
    const shopper = await createVerifiedShopper({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Asha Buyer ${suffix}`,
      email: `shop-9g1-${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });
    const baseAdd = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/cart/items",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: { variantId: kitProductInfo.variantId, quantity: 1, selections: [] },
    });
    assert(baseAdd.status < 300, `Cart add 1 failed: ${baseAdd.status} ${baseAdd.text}`);
    const order1Quote = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/checkout/quote",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: {
        cartVersion: baseAdd.json.version,
        addressId: shopper.addressId,
        paymentMethod: "COD",
      },
    });
    assert(order1Quote.status === 200, `Quote 1 failed: ${order1Quote.status} ${order1Quote.text}`);
    const order1TaxBefore = Number(
      order1Quote.json?.totalGst?.amountMinor ??
        order1Quote.json?.gstBreakdown?.totalGst?.amountMinor ??
        -1,
    );
    const ord1Res = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/checkout/orders",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      extraHeaders: { "Idempotency-Key": `ord-9g1-${suffix}` },
      body: { quoteId: order1Quote.json.quoteId },
    });
    assert(ord1Res.status === 201, `Order 1 failed: ${ord1Res.status} ${ord1Res.text}`);
    const order1Id = ord1Res.json.orderId;
    const order1TaxStored = Number(
      disposable(`SELECT tax_paise FROM orders WHERE id='${order1Id}';`),
    );

    // Owner logs in and enrolls MFA.
    const own = await enrollAndSelectWorkspace(browser, origin, ownerEmail, password, /Kitroom/i);
    await own.page.getByRole("link", { name: "Settings" }).first().click();
    await own.page.getByRole("heading", { level: 1, name: "Settings" }).waitFor({ timeout: 15000 });
    await own.page.getByLabel(/Legal business name/i).waitFor({ timeout: 10000 });

    const axeResults = [];
    axeResults.push(await axeCheck(own.page, "settings-store-gst-owner"));
    await checkWidths(
      own.page,
      "settings-store-gst-owner",
      path.join(evidenceDir, "9g1-store-settings-mobile.png"),
    );
    await own.page.screenshot({
      path: path.join(evidenceDir, "9g1-store-settings-desktop.png"),
      fullPage: true,
    });

    // Journey A: Save Store Settings.
    const origVersion = Number(
      (await own.page.locator("[data-slot='badge']").first().textContent())?.replace("v", "") ??
        "1",
    );
    await own.page.getByLabel(/Legal business name/i).fill("Kitroom Athletics Private Limited");
    await own.page.getByLabel(/Support email/i).fill("care-9g1@kitroom.example");
    await own.page.getByLabel(/Support phone/i).fill("+91 22 4000 9191");
    await own.page.getByLabel(/Grievance officer name/i).fill("Rohan Kulkarni");
    await own.page.getByLabel(/Grievance officer contact/i).fill("grievance-9g1@kitroom.example");
    await own.page.getByLabel(/Inventory reservation hold/i).fill("20");
    await own.page.getByRole("button", { name: /Save store settings/i }).click();
    await own.page.getByText("Store settings saved.").waitFor({ timeout: 10000 });

    // GST validation: invalid checksum -> blocked; mismatched state -> blocked; sync -> saved.
    await own.page.getByLabel(/GST registration type/i).selectOption("REGULAR");
    await own.page.getByLabel(/^GSTIN/i).fill(badGstin);
    await own.page.getByRole("button", { name: /Save GST settings/i }).click();
    await own.page.getByText(/GSTIN check digit is invalid/i).waitFor({ timeout: 5000 });

    await own.page.getByLabel(/^GSTIN/i).fill(validGstin);
    await own.page.getByLabel(/Registered state/i).selectOption("27");
    await own.page.getByRole("button", { name: /Save GST settings/i }).click();
    await own.page.getByText(/does not match GSTIN state prefix '29'/i).waitFor({ timeout: 5000 });
    await own.page.getByRole("button", { name: /Match state to GSTIN prefix \(29\)/i }).click();
    await own.page.getByLabel(/Fiscal invoice series prefix/i).fill("KIT9G");
    await own.page.getByRole("button", { name: /Save GST settings/i }).click();
    await own.page.getByText("GST & tax registration settings saved.").waitFor({ timeout: 10000 });

    // Reload and verify persistence.
    await own.page.reload({ waitUntil: "networkidle" });
    await own.page.getByLabel(/Legal business name/i).waitFor({ timeout: 15000 });
    assert(
      (await own.page.getByLabel(/Legal business name/i).inputValue()) ===
        "Kitroom Athletics Private Limited",
      "Store legal name did not persist across reload",
    );
    assert(
      (await own.page.getByLabel(/^GSTIN/i).inputValue()) === validGstin,
      "GSTIN did not persist across reload",
    );
    assert(
      (await own.page.getByLabel(/Fiscal invoice series prefix/i).inputValue()) === "KIT9G",
      "Fiscal series did not persist across reload",
    );

    // Verify audit log masks GSTIN and never persists raw GSTIN.
    const rawAuditHit = Number(
      disposable(
        `SELECT count(*) FROM audit_logs WHERE tenant_id='${kitTenant}'::uuid AND action='TENANT_SETTINGS_UPDATED' AND safe_diff::text LIKE '%${validGstin}%';`,
      ),
    );
    assert(rawAuditHit === 0, "Raw GSTIN leaked into audit_logs.safe_diff!");
    const maskedAuditHit = Number(
      disposable(
        `SELECT count(*) FROM audit_logs WHERE tenant_id='${kitTenant}'::uuid AND action='TENANT_SETTINGS_UPDATED' AND safe_diff::text LIKE '%gstinMasked%';`,
      ),
    );
    assert(maskedAuditHit >= 1, "Expected TENANT_SETTINGS_UPDATED audit log with gstinMasked");

    // Test 412 conflict detection & reload recovery.
    disposable(
      `UPDATE tenant_settings SET support_phone = '+91 22 4999 8888', version = version + 1 WHERE tenant_id='${kitTenant}'::uuid;`,
    );
    own.setAllowHttp(true);
    await own.page.getByLabel(/Support phone/i).fill("+91 22 4000 0001");
    await own.page.getByRole("button", { name: /Save store settings/i }).click();
    await own.page.getByText("Newer settings version available").waitFor({ timeout: 10000 });
    own.setAllowHttp(false);
    await own.page.getByRole("button", { name: /Reload latest/i }).click();
    await own.page.getByText("Loaded latest store settings.").waitFor({ timeout: 10000 });
    assert(
      (await own.page.getByLabel(/Support phone/i).inputValue()) === "+91 22 4999 8888",
      "412 reload did not load latest support phone",
    );

    // Journey B: Tax rules CRUD, overlap 409, forward-only immutability, live checkout quote change.
    await own.page.getByRole("tab", { name: /Tax rules/i }).click();
    await own.page.getByRole("button", { name: /New tax rule/i }).waitFor({ timeout: 10000 });
    axeResults.push(await axeCheck(own.page, "settings-tax-rules-owner"));
    await checkWidths(
      own.page,
      "settings-tax-rules-owner",
      path.join(evidenceDir, "9g1-tax-rules-mobile.png"),
    );
    await own.page.screenshot({
      path: path.join(evidenceDir, "9g1-tax-rules-desktop.png"),
      fullPage: true,
    });

    // End-date any existing active rule matching the Kitroom product's tax_class/hsn? First inspect active rules.
    const existingRuleRow = JSON.parse(
      disposable(
        `SELECT COALESCE(
           (SELECT json_build_object('id', id, 'taxClass', tax_class, 'hsnCode', hsn_code, 'gstRateBps', gst_rate_bps, 'effectiveFrom', effective_from, 'version', version)::text
            FROM tax_rules WHERE tenant_id='${kitTenant}'::uuid AND status='ACTIVE' AND tax_class='${kitProductInfo.taxClass}' LIMIT 1),
           'null'
         );`,
      ),
    );

    // Open New tax rule dialog & check axe.
    await own.page.getByRole("button", { name: /New tax rule/i }).click();
    const createDialog = own.page.getByRole("dialog");
    await createDialog.waitFor({ timeout: 5000 });
    axeResults.push(await axeCheck(own.page, "settings-tax-rule-create-dialog"));
    let overlapVerified = false;
    await createDialog.getByRole("button", { name: "Cancel" }).click();

    // Archive existing matching active rule (or create fresh one for immediate quote test).
    if (existingRuleRow) {
      // Open edit on existing active already-effective rule -> verify fields locked & axe clean.
      await own.page.getByRole("button", { name: "Edit" }).first().click();
      const editDialog = own.page.getByRole("dialog");
      await editDialog.getByText("Already-effective rule terms locked").waitFor({ timeout: 5000 });
      assert(
        await editDialog.getByLabel(/GST rate/i).isDisabled(),
        "GST rate must be disabled for already-effective active rule",
      );
      axeResults.push(await axeCheck(own.page, "settings-tax-rule-edit-locked-dialog"));
      await editDialog.getByRole("button", { name: "Cancel" }).click();

      // Now archive the old rule via API? No — archive via UI so we test real UI archive flow too!
      const rows = own.page.locator("tbody tr");
      const rowCount = await rows.count();
      let archivedOld = false;
      for (let i = 0; i < rowCount; i += 1) {
        const text = await rows.nth(i).textContent();
        if (
          text &&
          text.includes(
            kitProductInfo.taxClass === "STANDARD" ? "Standard" : kitProductInfo.taxClass,
          ) &&
          (!existingRuleRow.hsnCode || text.includes(existingRuleRow.hsnCode))
        ) {
          await rows.nth(i).getByRole("button", { name: "Archive" }).click();
          const confirm = own.page.getByRole("dialog");
          await confirm.getByRole("button", { name: "Archive rule" }).click();
          await own.page.getByText("Tax rule archived").waitFor({ timeout: 10000 });
          archivedOld = true;
          break;
        }
      }
      assert(archivedOld, "Failed to archive existing rule via UI");
    }

    // Create a brand new active 18% class-default rule (blank HSN) effective immediately (-2 minutes)
    // so both the product line and ancillary shipping/COD charges resolve GST cleanly.
    const effectiveNow = toDatetimeLocal(new Date(Date.now() - 2 * 60_000).toISOString());
    await own.page.getByRole("button", { name: /New tax rule/i }).click();
    const dlg2 = own.page.getByRole("dialog");
    await dlg2.getByLabel(/Tax class/i).selectOption("STANDARD");
    await dlg2.getByLabel(/HSN code/i).fill("");
    await dlg2.getByLabel(/Minimum unit price/i).fill("0.00");
    await dlg2.getByLabel(/GST rate/i).fill("18");
    await dlg2.getByLabel(/Effective from/i).fill(effectiveNow);
    await dlg2.getByRole("button", { name: "Create tax rule" }).click();
    await own.page.getByText("Tax rule created").waitFor({ timeout: 10000 });

    const createdRuleId = disposable(
      `SELECT id FROM tax_rules WHERE tenant_id='${kitTenant}'::uuid AND status='ACTIVE' AND gst_rate_bps=1800 ORDER BY created_at DESC LIMIT 1;`,
    );
    assert(createdRuleId.length > 0, "Created 18% active tax rule missing from disposable DB");
    await own.page.getByText("18%").waitFor({ timeout: 10000 });
    await own.page.screenshot({
      path: path.join(evidenceDir, "9g1-tax-rules-populated-desktop.png"),
      fullPage: true,
    });
    axeResults.push(await axeCheck(own.page, "settings-tax-rules-populated-owner"));
    await checkWidths(own.page, "settings-tax-rules-populated-owner");

    // Re-open the already-effective 18% rule to verify forward-only immutability lock & axe.
    await own.page.getByRole("button", { name: "Edit" }).first().click();
    const effEditDlg = own.page.getByRole("dialog");
    await effEditDlg.getByText("Already-effective rule terms locked").waitFor({ timeout: 5000 });
    assert(
      await effEditDlg.getByLabel(/GST rate/i).isDisabled(),
      "GST rate must be disabled for already-effective active rule",
    );
    axeResults.push(await axeCheck(own.page, "settings-tax-rule-edit-locked-dialog"));
    await effEditDlg.getByRole("button", { name: "Cancel" }).click();

    // Test 409 overlap conflict against the active 18% class-default rule we just created.
    await own.page.getByRole("button", { name: /New tax rule/i }).click();
    const ovDlg = own.page.getByRole("dialog");
    await ovDlg.getByLabel(/Tax class/i).selectOption("STANDARD");
    await ovDlg.getByLabel(/HSN code/i).fill("");
    await ovDlg.getByLabel(/Minimum unit price/i).fill("0.00");
    await ovDlg.getByLabel(/GST rate/i).fill("12");
    await ovDlg
      .getByLabel(/Effective from/i)
      .fill(toDatetimeLocal(new Date(Date.now() + 10 * 60_000).toISOString()));
    own.setAllowHttp(true);
    await ovDlg.getByRole("button", { name: "Create tax rule" }).click();
    await ovDlg.getByText(/overlaps an existing active rule/i).waitFor({ timeout: 8000 });
    own.setAllowHttp(false);
    await ovDlg.getByRole("button", { name: "Cancel" }).click();
    overlapVerified = true;

    // Link shipping & COD ancillary charges in disposable DB to the newly created 18% rule
    // (mirrors Shipping & zones UI configuration built in Phase 9G.3).
    disposable(
      `UPDATE shipping_zones
       SET rate_rules = jsonb_set(rate_rules, '{shippingTaxRuleId}', to_jsonb('${createdRuleId}'::text)),
           cod_rules = jsonb_set(cod_rules, '{taxRuleId}', to_jsonb('${createdRuleId}'::text))
       WHERE tenant_id='${kitTenant}'::uuid;`,
    );

    // Re-quote cart for the same product -> verify new tax rule applies prospectively while Order #1 unchanged!
    const add2 = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/cart/items",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: { variantId: kitProductInfo.variantId, quantity: 1, selections: [] },
    });
    assert(add2.status < 300, `Cart add 2 failed: ${add2.status} ${add2.text}`);
    const order2Quote = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/checkout/quote",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: {
        cartVersion: add2.json.version,
        addressId: shopper.addressId,
        paymentMethod: "COD",
      },
    });
    assert(order2Quote.status === 200, `Quote 2 failed: ${order2Quote.status} ${order2Quote.text}`);
    const order2TotalTax = Number(
      order2Quote.json?.totalGst?.amountMinor ??
        order2Quote.json?.gstBreakdown?.totalGst?.amountMinor ??
        -1,
    );
    const order2LineRate = order2Quote.json?.items?.[0]?.taxBreakdown?.gstRateBps ?? -1;
    assert(
      order1TaxBefore === 0 && order2TotalTax > 0 && order2LineRate === 1800,
      `Expected live quote tax to change from 0 to >0 at 1800 bps (${order1TaxBefore} -> ${order2TotalTax}, rate=${order2LineRate})`,
    );
    const order1TaxAfter = Number(
      disposable(`SELECT tax_paise FROM orders WHERE id='${order1Id}';`),
    );
    assert(
      order1TaxAfter === order1TaxBefore && order1TaxAfter === order1TaxStored,
      "Historical order tax changed!",
    );

    // Check tax rule audit records.
    const taxAuditCount = Number(
      disposable(
        `SELECT count(*) FROM audit_logs WHERE tenant_id='${kitTenant}'::uuid AND action IN ('TAX_RULE_CREATED','TAX_RULE_ARCHIVED');`,
      ),
    );
    assert(taxAuditCount >= 1, "Expected tax rule audit log entries");

    // Check storage cleanliness.
    const storageCheck = await own.page.evaluate(() => ({
      ls: window.localStorage.length,
      ss: window.sessionStorage.length,
    }));
    assert(storageCheck.ls === 0 && storageCheck.ss === 0, "Browser storage not empty!");

    assert(own.consoleErrors.length === 0, `Owner console errors: ${own.consoleErrors.join("; ")}`);
    assert(own.pageErrors.length === 0, `Owner page errors: ${own.pageErrors.join("; ")}`);

    // Journey C: RBAC matrix & cross-tenant isolation probes.
    const rbacMatrix = [];
    for (const [label, email] of [
      ["MANAGER", managerEmail],
      ["FINANCE", financeEmail],
      ["CATALOG", catalogEmail],
      ["FULFILMENT", fulfilEmail],
    ]) {
      const sess = await loginMerchantBrowser(browser, origin, email, password, /Kitroom/i);
      const p = sess.page;
      const getSettings = await apiFetchInPage(p, "/merchant/settings", kitTenant);
      const patchTax = await apiFetchInPage(p, "/merchant/settings", kitTenant, {
        method: "PATCH",
        extraHeaders: { "If-Match": '"1"' },
        body: { fiscalSeries: "NOPE" },
      });
      const getRules = await apiFetchInPage(p, "/merchant/tax-rules", kitTenant);
      rbacMatrix.push({
        role: label,
        getSettings: getSettings.status,
        patchTaxSettings: patchTax.status,
        getTaxRules: getRules.status,
      });
      if (label === "CATALOG" || label === "FULFILMENT") {
        assert(getSettings.status === 403, `${label} must not GET settings`);
        assert(getRules.status === 403, `${label} must not GET tax rules`);
      }
      if (label === "FINANCE") {
        assert(
          patchTax.status === 403,
          "FINANCE must not PATCH settings without STORE_SETTINGS_MANAGE",
        );
      }
      await sess.context.close();
    }

    // Revoked membership -> 403.
    disposable(
      `UPDATE memberships SET status='REVOKED', revoked_at=now() WHERE merchant_user_id=(SELECT id FROM merchant_users WHERE normalized_email='${managerEmail}');`,
    );
    const revCtx = await browser.newContext();
    const revPage = await revCtx.newPage();
    await revPage.goto(`${origin}/auth/login`);
    await revPage.getByLabel("Work email").fill(managerEmail);
    await revPage.getByLabel("Password", { exact: true }).fill(password);
    await revPage.getByRole("button", { name: "Sign in", exact: true }).click();
    await revPage.waitForTimeout(1000);
    const revProbe = await apiFetchInPage(revPage, "/merchant/settings", kitTenant);
    assert(
      revProbe.status === 403 || revProbe.status === 401,
      `Revoked user probe unexpected: ${revProbe.status}`,
    );
    await revCtx.close();

    // Dedicated Loomcraft OWNER -> forged X-Tenant-Id 403 and cross-tenant tax rule 404.
    const loom = await enrollAndSelectWorkspace(
      browser,
      origin,
      loomOwnerEmail,
      password,
      /Loomcraft/i,
    );
    const forgedSettings = await apiFetchInPage(loom.page, "/merchant/settings", kitTenant);
    assert(
      forgedSettings.status === 403,
      `Forged X-Tenant-Id settings must be 403, got ${forgedSettings.status}`,
    );
    const crossRule = await apiFetchInPage(
      loom.page,
      `/merchant/tax-rules/${createdRuleId}`,
      loomTenant,
    );
    assert(crossRule.status === 404, `Cross-tenant tax rule must be 404, got ${crossRule.status}`);

    // Suspended Loomcraft tenant -> blocked.
    disposable(`UPDATE tenants SET status='SUSPENDED' WHERE id='${loomTenant}'::uuid;`);
    const suspProbe = await apiFetchInPage(loom.page, "/merchant/settings", loomTenant);
    assert(
      suspProbe.status === 403,
      `Suspended tenant settings must be 403, got ${suspProbe.status}`,
    );
    disposable(`UPDATE tenants SET status='ACTIVE' WHERE id='${loomTenant}'::uuid;`);

    await loom.context.close();
    await own.context.close();

    const after = persistentSnapshot();
    assert(before === after, "Persistent PostgreSQL state changed during 9G.1 verification!");

    const summary = {
      checkpoint: "9G.1",
      marker: "LIVE_9G1_MERCHANT_SETTINGS_AND_TAX_OK",
      origSettingsVersion: origVersion,
      overlapConflictVerified: overlapVerified,
      order1TaxBefore,
      order1TaxAfter,
      order2TotalTax,
      order2TaxOrRate: order2LineRate,
      maskedAuditVerified: true,
      rawGstinLeaked: false,
      rbacMatrix,
      crossTenantForgedSettingsStatus: forgedSettings.status,
      crossTenantTaxRuleStatus: crossRule.status,
      revokedProbeStatus: revProbe.status,
      suspendedProbeStatus: suspProbe.status,
      axeChecks: axeResults,
      responsiveWidthsChecked: widths.length,
      persistentDbUnchanged: true,
      browserStorageEmpty: true,
      consoleErrors: 0,
      pageErrors: 0,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9g1-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9G1_MERCHANT_SETTINGS_AND_TAX_OK");
    console.log(JSON.stringify(summary, null, 2));
  } catch (err) {
    console.error("VERIFY_9G1_INNER_ERROR:", err);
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

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  main().catch((err) => {
    console.error("VERIFY_9G1_FAILED:", err);
    process.exit(1);
  });
}
