import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { assert, disposable, root, snapshot, spaPort } from "./verify-9c2.mjs";
import { disposeContainers, registerMerchantUser } from "./verify-9c5.mjs";
import { apiFetchInPage, bootDisposableOrdersStack } from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const { chromium } = require("@playwright/test");
const AxeBuilder = require("@axe-core/playwright").default;
const evidenceDir = path.join(root, "docs/evidence/phase-10e");
const VIEWPORTS = [320, 360, 390, 480, 768, 1024, 1280, 1440, 1920];
const AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

function sqlLiteral(value) {
  return `'${String(value).replace(/'/g, "''")}'`;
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

function persistentFlywayState() {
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
      "SELECT COALESCE(MAX(version),'none') || '|' || COUNT(*) FILTER (WHERE success) || '|' || COUNT(*) FILTER (WHERE NOT success) FROM public.flyway_schema_history WHERE version IS NOT NULL;",
    ],
    { cwd: root, encoding: "utf8" },
  ).trim();
}

async function runAxe(page, label) {
  const results = await new AxeBuilder({ page }).withTags(AXE_TAGS).analyze();
  const serious = results.violations.filter(
    (v) => v.impact === "serious" || v.impact === "critical",
  );
  assert(
    results.violations.length === 0,
    `Axe violations (${label}): ${JSON.stringify(results.violations.map((v) => ({ id: v.id, impact: v.impact, nodes: v.nodes.length })))}`,
  );
  return { total: results.violations.length, serious: serious.length };
}

async function enrollAndLogin(browser, origin, email, password, workspaceLabel = /Kitroom/i) {
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    reducedMotion: "reduce",
  });
  const page = await context.newPage();
  await page.goto(`${origin}/auth/login`);
  await page.getByLabel("Work email").fill(email);
  await page.getByLabel("Password", { exact: true }).fill(password);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  const mfaBtn = page.getByRole("button", { name: /start authenticator setup/i });
  const heading = page.getByRole("heading", { name: /merchant workspace/i });
  const pickerBtn = page.getByRole("button", { name: workspaceLabel });
  await Promise.race([
    mfaBtn.waitFor({ timeout: 15000 }).catch(() => {}),
    pickerBtn.waitFor({ timeout: 15000 }).catch(() => {}),
    heading.waitFor({ timeout: 15000 }).catch(() => {}),
  ]);
  if (await mfaBtn.isVisible().catch(() => false)) {
    await mfaBtn.click();
    await page.getByRole("heading", { level: 1, name: /scan authenticator qr code/i }).waitFor();
    const secret = (await page.locator("code").textContent())?.trim() ?? "";
    await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
    await page.getByLabel(/6-digit verification code/i).fill(generateTotp(secret));
    await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
    await page.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
    await page.getByLabel(/i have saved these recovery codes/i).check();
    await page.getByRole("button", { name: /finish & open workspace/i }).click();
  }
  await Promise.race([
    pickerBtn.waitFor({ timeout: 15000 }).catch(() => {}),
    heading.waitFor({ timeout: 15000 }).catch(() => {}),
  ]);
  if (await pickerBtn.isVisible().catch(() => false)) {
    await pickerBtn.click();
  }
  await heading.waitFor({ timeout: 15000 });
  return { context, page };
}

async function main() {
  fs.mkdirSync(evidenceDir, { recursive: true });
  const beforePersistent = snapshot();
  const beforeFlyway = persistentFlywayState();
  assert(
    beforeFlyway === "070|70|0",
    `Expected persistent DB at V070 (070|70|0), got ${beforeFlyway}`,
  );

  const stack = await bootDisposableOrdersStack({
    withWorker: false,
    extraEnv: {
      COMMERCEOS_FLYWAY_ENABLED: "true",
      COMMERCEOS_AUTH_MERCHANT_ORIGINS: `http://localhost:${spaPort}`,
      COMMERCEOS_BILLING_ENABLED: "false",
    },
  });

  let browser;
  const results = {
    startedAt: new Date().toISOString(),
    marker: "PENDING",
    checks: {},
    axe: {},
    viewports: {},
    screenshots: [],
    persistentFlywayBefore: beforeFlyway,
  };

  try {
    const { origin, apiOrigin } = stack;
    const disposableFlyway = disposable(
      "SELECT COALESCE(MAX(version),'none') || '|' || COUNT(*) FILTER (WHERE success) || '|' || COUNT(*) FILTER (WHERE NOT success) FROM public.flyway_schema_history WHERE version IS NOT NULL;",
    );
    assert(
      disposableFlyway === "071|71|0",
      `Expected disposable DB at V071 (071|71|0), got ${disposableFlyway}`,
    );
    results.disposableFlyway = disposableFlyway;

    const suffix = crypto.randomBytes(3).toString("hex");
    const password = `RestrUi#${suffix}2027`;
    const ownerEmail = `restrui-owner-${suffix}@commerceos.example`;
    const kitTenant = disposable("SELECT id FROM public.tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM public.tenants WHERE slug='loomcraft' LIMIT 1;");
    const starterPlanId = disposable(
      "SELECT id FROM public.plans WHERE code='STARTER' AND version=1 LIMIT 1;",
    );
    const growthPlanId = disposable(
      "SELECT id FROM public.plans WHERE code='GROWTH' AND version=1 LIMIT 1;",
    );
    const kitMonthPeriod = disposable(
      `SELECT to_char(now() AT TIME ZONE timezone, 'YYYY-MM') FROM public.tenants WHERE id=${sqlLiteral(kitTenant)}::uuid;`,
    );
    const loomMonthPeriod = disposable(
      `SELECT to_char(now() AT TIME ZONE timezone, 'YYYY-MM') FROM public.tenants WHERE id=${sqlLiteral(loomTenant)}::uuid;`,
    );

    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Restricted UI Owner");

    disposable(
      `UPDATE public.merchant_users SET verified_at = now() WHERE normalized_email = ${sqlLiteral(ownerEmail)};
       INSERT INTO public.memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now()
       FROM public.merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};
       INSERT INTO public.memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(loomTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now()
       FROM public.merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};

       BEGIN;
       SELECT set_config('app.tenant_id', ${sqlLiteral(kitTenant)}, true);
       DELETE FROM public.subscription_terms_history WHERE tenant_id = ${sqlLiteral(kitTenant)}::uuid;
       DELETE FROM public.subscriptions WHERE tenant_id = ${sqlLiteral(kitTenant)}::uuid;
       DELETE FROM public.usage_counters WHERE tenant_id = ${sqlLiteral(kitTenant)}::uuid;
       UPDATE public.tenants
         SET status = 'RESTRICTED', storefront_published = true, updated_at = now()
         WHERE id = ${sqlLiteral(kitTenant)}::uuid;
       INSERT INTO public.subscriptions(
         id, tenant_id, plan_id, state, external_subscription_id,
         period_start, period_end, trial_end, grace_end, version, created_at, updated_at,
         plan_code_snapshot, plan_version_snapshot, billing_interval, currency, unit_price_paise,
         pricing_provisional, provider, provider_environment, provider_status,
         expired_at, grace_started_at, last_transition_at, last_transition_reason,
         mandate_status, pre_debit_status, renewal_failure_count
       ) VALUES (
         gen_random_uuid(), ${sqlLiteral(kitTenant)}::uuid, ${sqlLiteral(starterPlanId)}::uuid,
         'EXPIRED', ${sqlLiteral(`sub_kit_exp_${suffix}`)},
         now() - interval '37 days', now() - interval '7 days', NULL, now() - interval '1 hour',
         4, now() - interval '37 days', now(),
         'STARTER', 1, 'MONTHLY', 'INR', 79900,
         true, 'RAZORPAY', 'TEST', 'expired',
         now() - interval '1 hour', now() - interval '7 days', now() - interval '1 hour', 'GRACE_EXPIRED',
         'NOT_SETUP', 'NOT_SCHEDULED', 3
       );
       INSERT INTO public.usage_counters(id, tenant_id, entitlement_key, period, used_value, updated_at) VALUES
         (gen_random_uuid(), ${sqlLiteral(kitTenant)}::uuid, 'max_products', 'LIFETIME', 120, now()),
         (gen_random_uuid(), ${sqlLiteral(kitTenant)}::uuid, 'max_skus', 'LIFETIME', 420, now()),
         (gen_random_uuid(), ${sqlLiteral(kitTenant)}::uuid, 'max_monthly_orders', ${sqlLiteral(kitMonthPeriod)}, 250, now()),
         (gen_random_uuid(), ${sqlLiteral(kitTenant)}::uuid, 'max_staff_seats', 'LIFETIME', 1, now()),
         (gen_random_uuid(), ${sqlLiteral(kitTenant)}::uuid, 'max_storage_bytes', 'LIFETIME', 536870912, now()),
         (gen_random_uuid(), ${sqlLiteral(kitTenant)}::uuid, 'feature_addons_enabled', 'LIFETIME', 0, now()),
         (gen_random_uuid(), ${sqlLiteral(kitTenant)}::uuid, 'feature_coupons_enabled', 'LIFETIME', 0, now()),
         (gen_random_uuid(), ${sqlLiteral(kitTenant)}::uuid, 'custom_domain_enabled', 'LIFETIME', 0, now());
       COMMIT;

       BEGIN;
       SELECT set_config('app.tenant_id', ${sqlLiteral(loomTenant)}, true);
       DELETE FROM public.subscription_terms_history WHERE tenant_id = ${sqlLiteral(loomTenant)}::uuid;
       DELETE FROM public.subscriptions WHERE tenant_id = ${sqlLiteral(loomTenant)}::uuid;
       DELETE FROM public.usage_counters WHERE tenant_id = ${sqlLiteral(loomTenant)}::uuid;
       UPDATE public.tenants
         SET status = 'ACTIVE', storefront_published = true, updated_at = now()
         WHERE id = ${sqlLiteral(loomTenant)}::uuid;
       INSERT INTO public.subscriptions(
         id, tenant_id, plan_id, state, external_subscription_id,
         period_start, period_end, trial_end, grace_end, version, created_at, updated_at,
         plan_code_snapshot, plan_version_snapshot, billing_interval, currency, unit_price_paise,
         pricing_provisional, provider, provider_environment, provider_status,
         last_paid_period_start, last_paid_period_end, last_transition_at, last_transition_reason,
         mandate_status, pre_debit_status, renewal_failure_count
       ) VALUES (
         gen_random_uuid(), ${sqlLiteral(loomTenant)}::uuid, ${sqlLiteral(growthPlanId)}::uuid,
         'ACTIVE', ${sqlLiteral(`sub_loom_act_${suffix}`)},
         now() - interval '5 days', now() + interval '25 days', NULL, NULL,
         2, now() - interval '5 days', now(),
         'GROWTH', 1, 'MONTHLY', 'INR', 149900,
         true, 'RAZORPAY', 'TEST', 'active',
         now() - interval '5 days', now() + interval '25 days', now() - interval '5 days', 'WEBHOOK_CONFIRMED',
         'AUTHORIZED', 'NOT_SCHEDULED', 0
       );
       INSERT INTO public.usage_counters(id, tenant_id, entitlement_key, period, used_value, updated_at) VALUES
         (gen_random_uuid(), ${sqlLiteral(loomTenant)}::uuid, 'max_products', 'LIFETIME', 3, now()),
         (gen_random_uuid(), ${sqlLiteral(loomTenant)}::uuid, 'max_skus', 'LIFETIME', 12, now()),
         (gen_random_uuid(), ${sqlLiteral(loomTenant)}::uuid, 'max_monthly_orders', ${sqlLiteral(loomMonthPeriod)}, 40, now()),
         (gen_random_uuid(), ${sqlLiteral(loomTenant)}::uuid, 'max_staff_seats', 'LIFETIME', 2, now()),
         (gen_random_uuid(), ${sqlLiteral(loomTenant)}::uuid, 'max_storage_bytes', 'LIFETIME', 104857600, now()),
         (gen_random_uuid(), ${sqlLiteral(loomTenant)}::uuid, 'feature_addons_enabled', 'LIFETIME', 1, now()),
         (gen_random_uuid(), ${sqlLiteral(loomTenant)}::uuid, 'feature_coupons_enabled', 'LIFETIME', 2, now()),
         (gen_random_uuid(), ${sqlLiteral(loomTenant)}::uuid, 'custom_domain_enabled', 'LIFETIME', 0, now());
       COMMIT;`,
    );

    browser = await chromium.launch({ headless: true });

    // 1. OWNER visits Kitroom /billing in RESTRICTED mode -> sees RESTRICTED recovery banner, quota overage/warning/limit bars, and preserved continuity notice.
    const { context, page } = await enrollAndLogin(
      browser,
      origin,
      ownerEmail,
      password,
      /Kitroom/i,
    );
    await page.getByRole("link", { name: /^Billing$/i }).click();
    await page
      .getByRole("heading", { level: 1, name: /Subscription & billing/i })
      .waitFor({ timeout: 15000 });
    await page
      .getByText(/Workspace in RESTRICTED mode/i)
      .first()
      .waitFor({ timeout: 15000 });
    await page
      .getByText(/Existing order fulfilment, shipping, refunds, invoices, compliance CSV exports/i)
      .first()
      .waitFor();
    await page.getByRole("heading", { name: /Plan usage & quotas/i }).waitFor();
    await page.getByText(/Existing usage exceeds downgraded plan limits/i).waitFor();
    await page.getByText(/never deletes your existing products/i).waitFor();
    await page.getByText(/Approaching plan quota threshold/i).waitFor();
    await page.getByText(/Plan quota limit reached/i).waitFor();
    await page.getByText("120 / 100").waitFor();
    await page.getByText("420 / 500").waitFor();
    await page.getByText("512 MB / 1.00 GB").waitFor();
    assert(
      (await page.getByRole("progressbar").count()) >= 7,
      "Expected metered quota progress bars on /billing",
    );

    const storageCounts = await page.evaluate(() => ({
      local: window.localStorage.length,
      session: window.sessionStorage.length,
    }));
    assert(
      storageCounts.local === 0 && storageCounts.session === 0,
      `Unexpected browser storage writes: ${JSON.stringify(storageCounts)}`,
    );
    results.checks["kitroom_restricted_banner_and_quota_bars_rendered"] = "PASS";

    // 2. Desktop Axe + 9-viewport responsive sweep + Mobile Axe.
    results.axe.kitroomDesktop = await runAxe(page, "billing-restricted-desktop-1440");
    await page.screenshot({
      path: path.join(evidenceDir, "10e3-billing-restricted-quotas-desktop-1440.png"),
      fullPage: true,
    });
    results.screenshots.push(
      "docs/evidence/phase-10e/10e3-billing-restricted-quotas-desktop-1440.png",
    );

    for (const width of VIEWPORTS) {
      await page.setViewportSize({ width, height: 900 });
      const overflow = await page.evaluate(
        () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
      );
      results.viewports[String(width)] = { overflowPx: overflow };
      assert(overflow <= 1, `Horizontal overflow at ${width}px: ${overflow}px`);
    }
    await page.setViewportSize({ width: 390, height: 844 });
    results.axe.kitroomMobile = await runAxe(page, "billing-restricted-mobile-390");
    await page.screenshot({
      path: path.join(evidenceDir, "10e3-billing-restricted-mobile-390.png"),
      fullPage: true,
    });
    results.screenshots.push("docs/evidence/phase-10e/10e3-billing-restricted-mobile-390.png");
    await page.setViewportSize({ width: 1440, height: 900 });
    results.checks["responsive_9_viewports_zero_overflow"] = "PASS";

    // 3. Browser session API enforcement while RESTRICTED: POST product blocked 403 TENANT_RESTRICTED, GET orders 200 continuity.
    const prodBlocked = await apiFetchInPage(page, "/merchant/products", kitTenant, {
      method: "POST",
      body: {
        title: "Blocked Live E2E",
        slug: `blocked-${suffix}`,
        taxClass: "STANDARD",
        codAllowed: true,
      },
    });
    assert(
      prodBlocked.status === 403 && prodBlocked.text.includes("TENANT_RESTRICTED"),
      `Expected 403 TENANT_RESTRICTED on RESTRICTED product create, got ${prodBlocked.status}: ${prodBlocked.text}`,
    );
    const ordersCont = await apiFetchInPage(page, "/merchant/orders", kitTenant, { method: "GET" });
    assert(
      ordersCont.status === 200,
      `Expected 200 continuity on RESTRICTED orders read, got ${ordersCont.status}`,
    );
    results.checks["browser_api_restricted_blocks_mutations_preserves_orders"] = "PASS";

    // 4. Switch workspace to Loomcraft (ACTIVE GROWTH, ENFORCED) -> verify clean isolation and Axe pass.
    await page.getByRole("button", { name: /Kitroom.*switch workspace/i }).click();
    await page.getByRole("menuitemradio", { name: /Loomcraft/i }).click();
    await page.getByText(/Growth.*GROWTH v1/i).waitFor({ timeout: 15000 });
    await page.getByText("ENFORCED").first().waitFor();
    await page.getByText("3 / 500").waitFor();
    assert(
      (await page.getByText(/Workspace in RESTRICTED mode/i).count()) === 0,
      "RESTRICTED banner leaked from Kitroom into active Loomcraft workspace",
    );
    assert(
      (await page.getByText("120 / 100").count()) === 0,
      "Kitroom quota overage leaked into Loomcraft workspace",
    );
    results.axe.loomcraftDesktop = await runAxe(page, "billing-active-loomcraft-desktop-1440");
    await page.screenshot({
      path: path.join(evidenceDir, "10e3-billing-active-loomcraft-desktop-1440.png"),
      fullPage: true,
    });
    results.screenshots.push(
      "docs/evidence/phase-10e/10e3-billing-active-loomcraft-desktop-1440.png",
    );
    results.checks["workspace_switch_isolates_restricted_and_quota_state"] = "PASS";
    await context.close();

    // 5. Verify persistent DB remained completely untouched at V070.
    const afterFlyway = persistentFlywayState();
    const afterPersistent = snapshot();
    assert(afterFlyway === "070|70|0", `Persistent DB mutated: ${afterFlyway}`);
    assert(
      JSON.stringify(beforePersistent) === JSON.stringify(afterPersistent),
      "Persistent DB snapshot changed during 10E.3 live check",
    );
    results.persistentFlywayAfter = afterFlyway;
    results.marker = "LIVE_10E3_RESTRICTED_MODE_QUOTA_UX_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10e3-results.json"),
      JSON.stringify(results, null, 2) + "\n",
    );
    console.log("LIVE_10E3_RESTRICTED_MODE_QUOTA_UX_OK");
  } finally {
    await browser?.close().catch(() => {});
    stack?.server?.close();
    stack?.worker?.kill();
    stack?.backend?.kill();
    if (stack?.containers) disposeContainers(stack.containers);
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
