import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { assert, disposable, root, snapshot, spaPort } from "./verify-9c2.mjs";
import { disposeContainers, registerMerchantUser } from "./verify-9c5.mjs";
import { bootDisposableOrdersStack } from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const { chromium } = require("@playwright/test");
const AxeBuilder = require("@axe-core/playwright").default;
const evidenceDir = path.join(root, "docs/evidence/phase-10d");
const VIEWPORTS = [320, 360, 375, 390, 768, 1024, 1280, 1440, 1920];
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
    beforeFlyway === "066|66|0",
    `Expected persistent DB at V066 (066|66|0), got ${beforeFlyway}`,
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
      disposableFlyway === "070|70|0",
      `Expected disposable DB upgraded to V070 (070|70|0), got ${disposableFlyway}`,
    );
    results.disposableFlyway = disposableFlyway;

    const suffix = crypto.randomBytes(3).toString("hex");
    const password = `BilUi#${suffix}2027`;
    const ownerEmail = `bilui-owner-${suffix}@commerceos.example`;
    const managerEmail = `bilui-mgr-${suffix}@commerceos.example`;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const starterPlanId = disposable(
      "SELECT id FROM public.plans WHERE code='STARTER' AND version=1 LIMIT 1;",
    );
    const growthPlanId = disposable(
      "SELECT id FROM public.plans WHERE code='GROWTH' AND version=1 LIMIT 1;",
    );
    const kitSubId = crypto.randomUUID();
    const loomSubId = crypto.randomUUID();
    const kitOpId = crypto.randomUUID();
    const kitInvId = crypto.randomUUID();
    const kitHistId = crypto.randomUUID();
    const loomHistId = crypto.randomUUID();
    const reqHash = crypto.createHash("sha256").update(`op-${suffix}`).digest("hex");

    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Billing UI Owner");
    await registerMerchantUser(apiOrigin, origin, managerEmail, password, "Billing UI Manager");
    const ownerUserId = disposable(
      `SELECT id FROM merchant_users WHERE normalized_email = ${sqlLiteral(ownerEmail)} LIMIT 1;`,
    );

    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN (${sqlLiteral(ownerEmail)}, ${sqlLiteral(managerEmail)});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(loomTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(managerEmail)};

       BEGIN;
       SELECT set_config('app.tenant_id', ${sqlLiteral(kitTenant)}, true);
       INSERT INTO public.subscriptions(
         id, tenant_id, plan_id, state, external_subscription_id,
         period_start, period_end, trial_end, grace_end, version, created_at, updated_at,
         plan_code_snapshot, plan_version_snapshot, billing_interval, currency, unit_price_paise,
         pricing_provisional, provider, provider_plan_id, provider_environment, provider_status,
         pending_operation_id, last_paid_period_start, last_paid_period_end,
         cancel_at_period_end, last_transition_at, last_transition_reason,
         mandate_status, mandate_authorized_at, next_charge_at,
         pre_debit_status, pre_debit_scheduled_for,
         renewal_failure_count, last_renewal_failure_at, next_retry_at, grace_started_at
       ) VALUES (
         ${sqlLiteral(kitSubId)}::uuid, ${sqlLiteral(kitTenant)}::uuid, ${sqlLiteral(starterPlanId)}::uuid,
         'PAST_DUE', ${sqlLiteral(`sub_test_${suffix}`)},
         now() - interval '32 days', now() - interval '2 days', NULL, now() + interval '5 days',
         3, now() - interval '32 days', now(),
         'STARTER', 1, 'MONTHLY', 'INR', 79900,
         true, 'RAZORPAY', 'plan_starter_test', 'TEST', 'pending',
         ${sqlLiteral(kitOpId)}::uuid, now() - interval '62 days', now() - interval '32 days',
         false, now() - interval '1 day', 'RENEWAL_FAILED',
         'AUTHORIZED', now() - interval '32 days', now() + interval '12 hours',
         'QUEUED', now() + interval '2 hours',
         2, now() - interval '6 hours', now() + interval '12 hours', now() - interval '2 days'
       );
       INSERT INTO public.subscription_billing_operations(
         id, tenant_id, subscription_id, operation_key, request_hash, operation_kind,
         target_plan_id, target_plan_code, target_plan_version, billing_interval, currency,
         unit_price_paise, pricing_provisional, provider, provider_environment, provider_plan_id,
         status, uncertainty_reason, lease_generation, initiated_by_user_id, version, created_at, updated_at
       ) VALUES (
         ${sqlLiteral(kitOpId)}::uuid, ${sqlLiteral(kitTenant)}::uuid, ${sqlLiteral(kitSubId)}::uuid,
         ${sqlLiteral(`ui-op-${suffix}`)}, ${sqlLiteral(reqHash)}, 'CHANGE_PLAN',
         ${sqlLiteral(growthPlanId)}::uuid, 'GROWTH', 1, 'MONTHLY', 'INR',
         149900, true, 'RAZORPAY', 'TEST', 'plan_growth_test',
         'OUTCOME_UNKNOWN', 'PROVIDER_TIMEOUT', 1, ${sqlLiteral(ownerUserId)}::uuid, 1, now() - interval '30 minutes', now()
       );
       INSERT INTO public.billing_invoices(
         id, tenant_id, subscription_id, invoice_number, fiscal_series, external_invoice_id,
         provider, plan_code, plan_version, billing_interval, period_start, period_end,
         currency, base_amount_paise, tax_rate_bps, cgst_paise, sgst_paise, igst_paise,
         tax_paise, total_amount_paise, supply_type, merchant_legal_name, gst_provisional,
         state, snapshot_json, object_key, issued_at, paid_at, created_at
       ) VALUES (
         ${sqlLiteral(kitInvId)}::uuid, ${sqlLiteral(kitTenant)}::uuid, ${sqlLiteral(kitSubId)}::uuid,
         ${sqlLiteral(`COS-26-27-9${suffix.slice(0, 3).toUpperCase()}`)}, 'FY26-27', ${sqlLiteral(`inv_ext_${suffix}`)},
         'RAZORPAY', 'STARTER', 1, 'MONTHLY', now() - interval '62 days', now() - interval '32 days',
         'INR', 79900, 1800, 7191, 7191, 0,
         14382, 94282, 'INTRA_STATE', 'Kitroom Commerce Pvt Ltd', true,
         'PAID', '{"provisional":true}'::jsonb, NULL, now() - interval '32 days', now() - interval '32 days', now() - interval '32 days'
       );
       INSERT INTO public.subscription_terms_history(
         id, tenant_id, subscription_id, event_kind, plan_id, plan_code, plan_version,
         billing_interval, currency, base_amount_paise, pricing_provisional,
         period_start, period_end, previous_state, new_state, actor_type, actor_id, reason, created_at
       ) VALUES (
         ${sqlLiteral(kitHistId)}::uuid, ${sqlLiteral(kitTenant)}::uuid, ${sqlLiteral(kitSubId)}::uuid,
         'PAST_DUE', ${sqlLiteral(starterPlanId)}::uuid, 'STARTER', 1,
         'MONTHLY', 'INR', 79900, true,
         now() - interval '32 days', now() - interval '2 days', 'ACTIVE', 'PAST_DUE',
         'PROVIDER_WEBHOOK', 'evt-ui-test', 'Renewal debit pending confirmation', now() - interval '1 day'
       );
       COMMIT;

       BEGIN;
       SELECT set_config('app.tenant_id', ${sqlLiteral(loomTenant)}, true);
       INSERT INTO public.subscriptions(
         id, tenant_id, plan_id, state,
         period_start, period_end, trial_end, grace_end, version, created_at, updated_at,
         plan_code_snapshot, plan_version_snapshot, billing_interval, currency, unit_price_paise,
         pricing_provisional, cancel_at_period_end, last_transition_at, last_transition_reason,
         mandate_status, pre_debit_status, renewal_failure_count
       ) VALUES (
         ${sqlLiteral(loomSubId)}::uuid, ${sqlLiteral(loomTenant)}::uuid, ${sqlLiteral(starterPlanId)}::uuid,
         'TRIALING', now() - interval '1 day', now() + interval '13 days', now() + interval '13 days', NULL,
         1, now() - interval '1 day', now(),
         'STARTER', 1, 'MONTHLY', 'INR', 79900,
         true, false, now() - interval '1 day', 'TRIAL_STARTED',
         'NOT_SETUP', 'NOT_SCHEDULED', 0
       );
       INSERT INTO public.subscription_terms_history(
         id, tenant_id, subscription_id, event_kind, plan_id, plan_code, plan_version,
         billing_interval, currency, base_amount_paise, pricing_provisional,
         period_start, period_end, previous_state, new_state, actor_type, actor_id, reason, created_at
       ) VALUES (
         ${sqlLiteral(loomHistId)}::uuid, ${sqlLiteral(loomTenant)}::uuid, ${sqlLiteral(loomSubId)}::uuid,
         'TRIAL_STARTED', ${sqlLiteral(starterPlanId)}::uuid, 'STARTER', 1,
         'MONTHLY', 'INR', 79900, true,
         now() - interval '1 day', now() + interval '13 days', NULL, 'TRIALING',
         'SYSTEM', 'self-service', 'Initial workspace trial', now() - interval '1 day'
       );
       COMMIT;`,
    );

    const kitInvoiceNumber = `COS-26-27-9${suffix.slice(0, 3).toUpperCase()}`;
    browser = await chromium.launch({ headless: true });

    // 1. OWNER visits /billing on Kitroom -> sees PAST_DUE grace banner, OUTCOME_UNKNOWN lock, Phase 10E gate, invoice breakdown.
    const { context: ownerCtx, page } = await enrollAndLogin(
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
    await page.getByText(/Payment confirmation pending reconciliation/i).waitFor();
    await page.getByText(kitInvoiceNumber).first().waitFor();
    await page.getByText(/CGST ₹71\.91 \+ SGST ₹71\.91/i).waitFor();
    await page.getByText(/2 renewal failures/i).waitFor();
    assert(
      (await page.getByText(/BLOCKED_BY_PENDING_PHASE_10E/).count()) >= 1,
      "Missing Phase 10E entitlement notice",
    );
    const selectButtonsDisabled = await page
      .getByRole("button", { name: /Select plan|Convert trial|Switch & subscribe|Re-subscribe/i })
      .evaluateAll((btns) => btns.every((b) => b.hasAttribute("disabled")));
    assert(
      selectButtonsDisabled,
      "All plan selection buttons must be disabled while OUTCOME_UNKNOWN exists",
    );
    const storageCounts = await page.evaluate(() => ({
      local: window.localStorage.length,
      session: window.sessionStorage.length,
    }));
    assert(
      storageCounts.local === 0 && storageCounts.session === 0,
      `Unexpected browser storage writes on /billing: ${JSON.stringify(storageCounts)}`,
    );
    results.checks["kitroom_past_due_ambiguous_invoice_rendered"] = "PASS";

    // 2. Desktop Axe + screenshot.
    results.axe.desktop = await runAxe(page, "billing-desktop-1440");
    await page.screenshot({
      path: path.join(evidenceDir, "10d5-billing-desktop-1440.png"),
      fullPage: true,
    });
    results.screenshots.push("docs/evidence/phase-10d/10d5-billing-desktop-1440.png");

    // 3. Responsive sweep across 9 widths (incl. 320, 360, 375, 390, 768, 1024, 1280, 1440, 1920).
    for (const width of VIEWPORTS) {
      await page.setViewportSize({ width, height: 900 });
      const overflow = await page.evaluate(
        () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
      );
      results.viewports[String(width)] = { overflowPx: overflow };
      assert(overflow <= 1, `Horizontal overflow at ${width}px: ${overflow}px`);
    }
    await page.setViewportSize({ width: 390, height: 844 });
    results.axe.mobile = await runAxe(page, "billing-mobile-390");
    await page.screenshot({
      path: path.join(evidenceDir, "10d5-billing-mobile-390.png"),
      fullPage: true,
    });
    results.screenshots.push("docs/evidence/phase-10d/10d5-billing-mobile-390.png");
    await page.setViewportSize({ width: 1440, height: 900 });
    results.checks["responsive_9_viewports_zero_overflow"] = "PASS";

    // 4. Workspace switch clears Kitroom billing state and shows Loomcraft TRIALING workspace.
    await page.getByRole("button", { name: /Kitroom.*switch workspace/i }).click();
    await page.getByRole("menuitemradio", { name: /Loomcraft/i }).click();
    await page.getByText(/No SaaS billing invoices issued yet/i).waitFor({ timeout: 15000 });
    assert(
      (await page.getByText(kitInvoiceNumber).count()) === 0,
      "Kitroom invoice leaked into Loomcraft after workspace switch",
    );
    assert(
      (await page.getByText(/Payment confirmation pending reconciliation/i).count()) === 0,
      "Kitroom OUTCOME_UNKNOWN banner leaked into Loomcraft after workspace switch",
    );
    await page.getByRole("button", { name: /Convert trial to paid/i }).click();
    await page.getByRole("dialog").waitFor({ timeout: 10000 });
    await page.screenshot({
      path: path.join(evidenceDir, "10d5-billing-confirm-dialog.png"),
    });
    results.screenshots.push("docs/evidence/phase-10d/10d5-billing-confirm-dialog.png");
    await page.getByRole("button", { name: /^Cancel$/i }).click();
    results.checks["workspace_switch_clears_billing_state_and_dialog_opens"] = "PASS";
    await ownerCtx.close();

    // 5. Non-OWNER MANAGER denied /billing.
    const { context: mgrCtx, page: mgrPage } = await enrollAndLogin(
      browser,
      origin,
      managerEmail,
      password,
      /Kitroom/i,
    );
    assert(
      (await mgrPage.getByRole("link", { name: /^Billing$/i }).count()) === 0,
      "Billing nav link must be hidden for MANAGER",
    );
    await mgrPage.goto(`${origin}/billing`);
    await mgrPage.getByText(/permission required/i).waitFor({ timeout: 15000 });
    results.checks["manager_denied_billing_route"] = "PASS";
    await mgrCtx.close();

    // 6. Persistent DB untouched.
    const afterFlyway = persistentFlywayState();
    const afterPersistent = snapshot();
    assert(afterFlyway === "066|66|0", `Persistent DB mutated: ${afterFlyway}`);
    assert(
      JSON.stringify(beforePersistent) === JSON.stringify(afterPersistent),
      "Persistent DB snapshot changed during 10D.5 live check",
    );
    results.persistentFlywayAfter = afterFlyway;
    results.marker = "LIVE_10D5_MERCHANT_BILLING_WORKSPACE_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10d5-results.json"),
      JSON.stringify(results, null, 2) + "\n",
    );
    console.log("LIVE_10D5_MERCHANT_BILLING_WORKSPACE_OK");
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
