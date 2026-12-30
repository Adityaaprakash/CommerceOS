import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { assert, disposable, root, snapshot, spaPort, widths } from "./verify-9c2.mjs";
import { disposeContainers, loginMerchantBrowser } from "./verify-9c5.mjs";
import {
  apiFetchInPage,
  bootDisposableOrdersStack,
  storefrontRequest,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-10a");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

function sqlLiteral(value) {
  return `'${String(value).replace(/'/g, "''")}'`;
}

async function auditAxeAndResponsive(page, label, results) {
  const axe = await new AxeBuilder({ page }).withTags(ALL_AXE_TAGS).analyze();
  const severe = axe.violations.filter((v) => v.impact === "critical" || v.impact === "serious");
  assert(
    severe.length === 0,
    `Axe critical/serious violation on ${label}: ${JSON.stringify(
      severe.map((v) => ({ id: v.id, impact: v.impact, nodes: v.nodes.length })),
    )}`,
  );
  const overflows = [];
  for (const width of widths) {
    await page.setViewportSize({ width, height: 900 });
    const overflow = await page.evaluate(
      () => document.documentElement.scrollWidth > document.documentElement.clientWidth + 1,
    );
    if (overflow) overflows.push(width);
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  assert(overflows.length === 0, `Horizontal overflow on ${label} at widths: ${overflows}`);
  results.a11y.push({
    state: label,
    totalViolations: axe.violations.length,
    criticalOrSerious: severe.length,
    overflowWidths: overflows,
  });
}

async function main() {
  fs.mkdirSync(evidenceDir, { recursive: true });
  const beforePersistent = snapshot();
  const stack = await bootDisposableOrdersStack({
    extraEnv: {
      COMMERCEOS_FLYWAY_ENABLED: "true",
      COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.test",
      COMMERCEOS_AUTH_MERCHANT_ORIGINS: `http://localhost:${spaPort}`,
      COMMERCEOS_AUTH_TRUSTED_ORIGINS_MERCHANT: `http://localhost:${spaPort}`,
    },
  });

  const results = {
    startedAt: new Date().toISOString(),
    marker: "PENDING",
    checks: {},
    a11y: [],
    screenshots: [],
  };
  let browser;

  try {
    const suffix = crypto.randomBytes(3).toString("hex");
    const email = `pub-${suffix}@gate.test`;
    const password = `PubGatePass#${suffix}2026`;
    const slug = `pubgate-${suffix}`;

    // Provision a fresh unpublished tenant through the real self-service backend pipeline.
    const csrfRes = await fetch(`${stack.apiOrigin}/api/v1/auth/csrf`, {
      headers: { Origin: stack.origin },
    });
    const csrfJson = await csrfRes.json();
    const cookies = csrfRes.headers
      .getSetCookie()
      .map((c) => c.split(";")[0])
      .join("; ");

    const signupRes = await fetch(`${stack.apiOrigin}/api/v1/platform/signup`, {
      method: "POST",
      headers: {
        Origin: stack.origin,
        Cookie: cookies,
        "Content-Type": "application/json",
        "X-CSRF-Token": csrfJson.csrfToken,
        "Idempotency-Key": `p5-s-${suffix}`,
      },
      body: JSON.stringify({
        ownerDisplayName: "Priya Nair",
        email,
        password,
        storeDisplayName: "Priya Crafts",
        subdomain: slug,
        termsAccepted: true,
      }),
    });
    assert(signupRes.status === 202, `Expected 202 signup, got ${signupRes.status}`);

    const rawToken = crypto.randomBytes(24).toString("base64url");
    const tokenHash = crypto.createHash("sha256").update(rawToken, "utf8").digest("hex");
    disposable(
      `UPDATE public.merchant_verification_tokens
       SET token_hash = ${sqlLiteral(tokenHash)}, consumed_at = NULL, revoked_at = NULL, expires_at = now() + interval '1 hour'
       WHERE id = (
         SELECT t.id FROM public.merchant_verification_tokens t
         JOIN public.merchant_users u ON u.id = t.merchant_user_id
         WHERE u.normalized_email = ${sqlLiteral(email)} AND t.purpose = 'VERIFY_EMAIL'
         ORDER BY t.created_at DESC LIMIT 1
       );`,
    );
    const verifyRes = await fetch(`${stack.apiOrigin}/api/v1/auth/verify-email`, {
      method: "POST",
      headers: {
        Origin: stack.origin,
        Cookie: cookies,
        "Content-Type": "application/json",
        "X-CSRF-Token": csrfJson.csrfToken,
      },
      body: JSON.stringify({ token: rawToken }),
    });
    assert(verifyRes.status === 200, `Expected 200 verify-email, got ${verifyRes.status}`);

    const provRes = await fetch(`${stack.apiOrigin}/api/v1/platform/signup/provision`, {
      method: "POST",
      headers: {
        Origin: stack.origin,
        Cookie: cookies,
        "Content-Type": "application/json",
        "X-CSRF-Token": csrfJson.csrfToken,
        "Idempotency-Key": `p5-p-${suffix}`,
      },
      body: JSON.stringify({ email, password }),
    });
    assert(provRes.status === 201, `Expected 201 provision, got ${provRes.status}`);
    const provBody = await provRes.json();
    const tenantId = provBody.tenantId;
    const primaryHost = provBody.primaryHost;
    assert(provBody.storefrontPublished === false, "New tenant must start unpublished");

    browser = await chromium.launch({ headless: true });
    const session = await loginMerchantBrowser(browser, stack.origin, email, password);
    const { page, setAllowHttpError } = session;

    await page.goto(`${stack.origin}/onboarding`, { waitUntil: "networkidle" });
    await page.getByRole("heading", { name: /onboarding & readiness/i }).waitFor();
    await page.getByText(/remaining publication blockers/i).waitFor();
    const publishBtn = page.getByRole("button", { name: /publish storefront/i });
    assert(await publishBtn.isDisabled(), "Publish button must be disabled when incomplete");
    await auditAxeAndResponsive(page, "publication-incomplete", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10a5-01-incomplete-gate.png"),
      fullPage: true,
    });
    results.screenshots.push("10a5-01-incomplete-gate.png");
    results.checks["10A5-01_03_incomplete_ui_blocked"] = "PASS";

    // Forged readiness flags rejected 400 MALFORMED_REQUEST
    setAllowHttpError(true);
    const forged = await apiFetchInPage(page, "/merchant/onboarding/publish", tenantId, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `pub-forged-${suffix}` },
      body: { allEngineeringChecksReady: true, storefrontPublished: true },
    });
    assert(forged.status === 400, `Expected 400 on forged readiness flags, got ${forged.status}`);
    results.checks["10A5-07_forged_flags_rejected"] = "PASS";

    // Incomplete direct API publish rejected 409 CONFLICT
    const incomplete = await apiFetchInPage(page, "/merchant/onboarding/publish", tenantId, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `pub-inc-${suffix}` },
      body: {},
    });
    assert(
      incomplete.status === 409,
      `Expected 409 on incomplete publish, got ${incomplete.status} (${incomplete.text})`,
    );
    results.checks["10A5-03_direct_incomplete_rejected"] = "PASS";
    setAllowHttpError(false);

    // Unpublished storefront inaccessible via real TenantHostResolver
    const sfBefore = await storefrontRequest({
      apiOrigin: stack.apiOrigin,
      base64Secret: stack.config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: primaryHost,
      origin: `http://${primaryHost}:3125`,
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    assert(
      sfBefore.status === 403 || sfBefore.status === 404,
      `Expected unpublished reject, got ${sfBefore.status}`,
    );
    results.checks["10A5-16_unpublished_inaccessible"] = "PASS";

    // Seed all authoritative engineering prerequisites + real TEST order on disposable DB
    const productId = crypto.randomUUID();
    const variantId = crypto.randomUUID();
    const locationId = crypto.randomUUID();
    const orderId = crypto.randomUUID();
    const connId = crypto.randomUUID();
    const connRef = `pconn_${suffix}abcd`;
    disposable(`
      BEGIN;
      SELECT set_config('app.tenant_id', ${sqlLiteral(tenantId)}, true);
      UPDATE public.tenant_settings
        SET legal_name='Priya Crafts LLP', support_email='support@priya.test',
            grievance_officer_name='Priya Nair', grievance_officer_contact='grievance@priya.test',
            gst_registration_type='UNREGISTERED'
        WHERE tenant_id=${sqlLiteral(tenantId)};
      INSERT INTO public.products (id, tenant_id, slug, title, description, status, tax_class, hsn_code, country_of_origin, published_at, version, created_at, updated_at)
        VALUES (${sqlLiteral(productId)}, ${sqlLiteral(tenantId)}, 'cotton-kurta', 'Cotton Kurta', 'Test desc', 'PUBLISHED', 'STANDARD', '6204', 'IN', now(), 1, now(), now());
      INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, price_paise, currency, active, weight_g, version, created_at, updated_at)
        VALUES (${sqlLiteral(variantId)}, ${sqlLiteral(tenantId)}, ${sqlLiteral(productId)}, 'PRIYA-M', 'size=M', 129900, 'INR', true, 250, 1, now(), now());
      INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, state_code, postal_code, country_code, active, version, created_at, updated_at)
        VALUES (${sqlLiteral(locationId)}, ${sqlLiteral(tenantId)}, 'origin', 'Main Warehouse', '10 MG Road', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now());
      INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, allocated, quarantine, threshold, version, created_at, updated_at)
        VALUES (${sqlLiteral(crypto.randomUUID())}, ${sqlLiteral(tenantId)}, ${sqlLiteral(variantId)}, ${sqlLiteral(locationId)}, 10, 0, 0, 0, 2, 1, now(), now());
      INSERT INTO public.shipping_zones (id, tenant_id, name, active, postal_rules, method, rate_rules, cod_rules, version, created_at, updated_at)
        VALUES (${sqlLiteral(crypto.randomUUID())}, ${sqlLiteral(tenantId)}, 'KA Zone', true, '{"pins":["560001"]}'::jsonb, 'FLAT', '{"flatChargePaise":5000}'::jsonb, '{}'::jsonb, 1, now(), now());
      INSERT INTO public.payment_connections (id, tenant_id, connection_ref, provider, mode, external_account_id, key_id_masked, encrypted_credentials, encrypted_webhook_secret, encryption_key_id, credential_version, status, validation_status, last_validated_at, created_at, updated_at)
        VALUES (${sqlLiteral(connId)}, ${sqlLiteral(tenantId)}, ${sqlLiteral(connRef)}, 'RAZORPAY', 'TEST', 'acc_test_1', 'rzp_test_****', 'enc_cred_placeholder', 'enc_wh_placeholder', 'kek-v1', 1, 'ACTIVE', 'VERIFIED', now() - interval '2 minutes', now() - interval '2 minutes', now() - interval '2 minutes');
      INSERT INTO public.orders (id, tenant_id, display_number, payment_method, is_test, guest_access_hash, guest_access_expires_at, contact_snapshot, address_snapshot, policy_snapshot, currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise, status, version, created_at, updated_at)
        VALUES (${sqlLiteral(orderId)}, ${sqlLiteral(tenantId)}, 'ORD-2026-10501', 'PREPAID', true, repeat('a', 64), now() + interval '1 day', '{}'::jsonb, '{}'::jsonb, '{}'::jsonb, 'INR', 129900, 0, 5000, 0, 0, 134900, 0, 0, 0, 0, 0, 134900, 'PENDING_PAYMENT', 1, now(), now());
      INSERT INTO public.payment_attempts (id, tenant_id, order_id, connection_id, connection_ref, credential_version, provider, mode, expected_external_account_id, attempt_number, local_operation_key, request_hash, state, expected_amount_paise, currency, expires_at, created_at, updated_at)
        VALUES (${sqlLiteral(crypto.randomUUID())}, ${sqlLiteral(tenantId)}, ${sqlLiteral(orderId)}, ${sqlLiteral(connId)}, ${sqlLiteral(connRef)}, 1, 'RAZORPAY', 'TEST', 'acc_test_1', 1, 'testopkey1234', repeat('b', 64), 'PENDING', 134900, 'INR', now() + interval '15 minutes', now(), now());
      UPDATE public.onboarding_states SET test_checkout_verified_at = now(), updated_at = now() WHERE tenant_id = ${sqlLiteral(tenantId)};
      COMMIT;
    `);

    await page.getByRole("button", { name: /refresh readiness/i }).click();
    await page.getByText(/blocked by pending phase 10e entitlements/i).waitFor();
    assert(
      await page.getByRole("button", { name: /publish storefront/i }).isDisabled(),
      "Publish button must stay disabled when FailClosedEntitlementChecker blocks",
    );
    await auditAxeAndResponsive(page, "publication-blocked-10e", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10a5-02-blocked-phase-10e.png"),
      fullPage: true,
    });
    results.screenshots.push("10a5-02-blocked-phase-10e.png");

    setAllowHttpError(true);
    const blocked10e = await apiFetchInPage(page, "/merchant/onboarding/publish", tenantId, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `pub-10e-${suffix}` },
      body: {},
    });
    assert(
      blocked10e.status === 403 &&
        blocked10e.text.includes('"code":"FORBIDDEN"') &&
        blocked10e.text.includes("Entitlement verification failed"),
      `FailClosedEntitlementChecker must return 403 FORBIDDEN, got ${blocked10e.status} (${blocked10e.text})`,
    );
    results.checks["10A5-19_fail_closed_entitlement_preserved"] = "PASS";
    setAllowHttpError(false);

    // Ensure storefront remains unpublished when 10E blocks
    assert(
      disposable(
        `SELECT storefront_published FROM public.tenants WHERE id = ${sqlLiteral(tenantId)};`,
      ) === "f",
      "Tenant must remain unpublished when blocked by Phase 10E",
    );
    results.checks["10A5-20_no_live_side_effects"] = "PASS";
    results.checks["10A5-21_a11y_responsive"] = "PASS";

    assert(
      session.consoleErrors.length === 0,
      `Console errors: ${session.consoleErrors.join(" | ")}`,
    );
    assert(session.pageErrors.length === 0, `Page errors: ${session.pageErrors.join(" | ")}`);

    const afterPersistent = snapshot();
    assert(beforePersistent === afterPersistent, "Persistent Compose DB was mutated!");

    results.marker = "LIVE_10A5_PUBLICATION_GATE_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10a5-results.json"),
      JSON.stringify(results, null, 2),
    );
    console.log("LIVE_10A5_PUBLICATION_GATE_OK");
  } finally {
    if (browser) await browser.close();
    stack.server?.close();
    stack.worker?.kill();
    stack.backend?.kill();
    disposeContainers(stack.containers);
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
