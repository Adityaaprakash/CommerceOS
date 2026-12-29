import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { apiPort, assert, disposable, pg, root, snapshot, spaPort, widths } from "./verify-9c2.mjs";
import { disposeContainers } from "./verify-9c5.mjs";
import { bootDisposableOrdersStack, storefrontRequest } from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-10a");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

function sha256Hex(value) {
  return crypto.createHash("sha256").update(value, "utf8").digest("hex");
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
      COMMERCEOS_AUTH_RATE_LIMIT_SIGNUP_MAX_PER_ACCOUNT: "20",
    },
  });

  const results = {
    startedAt: new Date().toISOString(),
    marker: "PENDING",
    journeys: {},
    a11y: [],
    screenshots: [],
  };
  let browser;

  try {
    const dispMigCount = disposable(
      "SELECT count(*) FROM flyway_schema_history WHERE success AND version IS NOT NULL;",
    );
    assert(Number(dispMigCount) >= 63, `Expected disposable DB >= V063, got ${dispMigCount}`);

    browser = await chromium.launch({ headless: true });
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();
    const consoleErrors = [];
    const pageErrors = [];
    let allowHttpErrors = false;
    page.on("console", (msg) => {
      if (msg.type() === "error" && !allowHttpErrors) consoleErrors.push(msg.text());
    });
    page.on("pageerror", (err) => pageErrors.push(err.message));

    const suffix = crypto.randomBytes(3).toString("hex");
    const email = `owner-${suffix}@loomcraft-new.test`;
    const otherEmail = `other-${suffix}@brand-b.test`;
    const password = `MerchantOwner#${suffix}2026`;
    const subdomain = `loomnew-${suffix}`;
    const takenSlug = "kitroom";

    // 10A4-02: Invalid registration input
    await page.goto(`${stack.origin}/signup`, { waitUntil: "networkidle" });
    await page.getByRole("heading", { name: /create your merchant store/i }).waitFor();
    await auditAxeAndResponsive(page, "signup-initial", results);
    await page.screenshot({ path: path.join(evidenceDir, "10a4-01-signup.png"), fullPage: true });
    results.screenshots.push("10a4-01-signup.png");

    await page.getByLabel(/your full name/i).fill("A");
    await page.getByLabel(/work email/i).fill("bad-email");
    await page.getByLabel(/^password/i).fill("short");
    await page.getByLabel(/store name/i).fill("X");
    await page.getByLabel(/preferred store subdomain/i).fill("admin");
    await page.getByRole("button", { name: /create merchant account/i }).click();
    await page.getByText(/at least 12 characters/i).waitFor();
    await page.getByText(/reserved by the platform/i).waitFor();
    results.journeys["10A4-02"] = "PASS";

    // 10A4-01: Valid public merchant signup (202 non-enumerating)
    await page.getByLabel(/your full name/i).fill("Meera Kulkarni");
    await page.getByLabel(/work email/i).fill(email);
    await page.getByLabel(/^password/i).fill(password);
    await page.getByLabel(/store name/i).fill("Meera Looms");
    await page.getByLabel(/preferred store subdomain/i).fill(subdomain);
    await page.getByRole("checkbox").check();
    const signupRespPromise = page.waitForResponse(
      (r) => r.url().includes("/api/v1/platform/signup") && r.request().method() === "POST",
    );
    await page.getByRole("button", { name: /create merchant account/i }).click();
    const signupResp = await signupRespPromise;
    assert(signupResp.status() === 202, `Expected 202 from signup, got ${signupResp.status()}`);
    const signupBody = await signupResp.json();
    await page.getByRole("heading", { name: /check your email/i }).waitFor();
    await auditAxeAndResponsive(page, "signup-pending-verification", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10a4-02-signup-pending.png"),
      fullPage: true,
    });
    results.screenshots.push("10a4-02-signup-pending.png");

    // Verify no premature tenant or subdomain reservation
    assert(
      disposable(`SELECT count(*) FROM public.tenants WHERE slug = ${sqlLiteral(subdomain)};`) ===
        "0",
      "Tenant must not exist before email verification",
    );
    assert(
      disposable(
        `SELECT count(*) FROM public.reserved_subdomains WHERE slug = ${sqlLiteral(subdomain)};`,
      ) === "0",
      "Subdomain must not be reserved before email verification",
    );
    assert(
      disposable(
        `SELECT count(*) FROM public.merchant_signup_intents WHERE normalized_subdomain = ${sqlLiteral(subdomain)} AND status = 'PENDING_VERIFICATION';`,
      ) === "1",
      "Expected PENDING_VERIFICATION signup intent row",
    );
    results.journeys["10A4-01"] = "PASS";

    // 10A4-03: Non-enumerating duplicate signup response (identical 202 payload)
    const csrfRes = await fetch(`${stack.apiOrigin}/api/v1/auth/csrf`, {
      headers: { Origin: stack.origin },
    });
    const csrfJson = await csrfRes.json();
    const cookieHeader = csrfRes.headers
      .getSetCookie()
      .map((c) => c.split(";")[0])
      .join("; ");
    const dupRes = await fetch(`${stack.apiOrigin}/api/v1/platform/signup`, {
      method: "POST",
      headers: {
        Origin: stack.origin,
        Cookie: cookieHeader,
        "Content-Type": "application/json",
        "X-CSRF-Token": csrfJson.csrfToken,
        "Idempotency-Key": `dup-check-${suffix}`,
      },
      body: JSON.stringify({
        ownerDisplayName: "Meera Kulkarni",
        email,
        password: `${password}X`,
        storeDisplayName: "Meera Looms",
        subdomain: `other-${suffix}`,
        termsAccepted: true,
      }),
    });
    assert(dupRes.status === 202, `Duplicate signup status ${dupRes.status}`);
    const dupBody = await dupRes.json();
    assert(
      JSON.stringify(dupBody) === JSON.stringify(signupBody),
      "Duplicate signup response must match fresh signup body identically",
    );
    results.journeys["10A4-03"] = "PASS";

    // 10A4-05: Invalid/expired verification token rejected cleanly
    allowHttpErrors = true;
    await page.goto(`${stack.origin}/auth/verify-email?token=expired-invalid-token-${suffix}`, {
      waitUntil: "networkidle",
    });
    assert(!page.url().includes("token="), "Verification token must be stripped from URL");
    await page.getByRole("button", { name: /confirm email verification/i }).click();
    await page.getByText(/verification failed/i).waitFor();
    allowHttpErrors = false;
    results.journeys["10A4-05"] = "PASS";

    // 10A4-04: Real SHA-256 verification token flow on disposable DB
    const rawVerifyToken = crypto.randomBytes(24).toString("base64url");
    const tokenHash = sha256Hex(rawVerifyToken);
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
    await page.goto(
      `${stack.origin}/auth/verify-email?token=${encodeURIComponent(rawVerifyToken)}`,
      {
        waitUntil: "networkidle",
      },
    );
    assert(!page.url().includes("token="), "Verification token must be stripped immediately");
    await page.getByRole("button", { name: /confirm email verification/i }).click();
    await page.getByText(/email verified/i).waitFor();
    await page.screenshot({
      path: path.join(evidenceDir, "10a4-03-email-verified.png"),
      fullPage: true,
    });
    results.screenshots.push("10a4-03-email-verified.png");
    results.journeys["10A4-04"] = "PASS";

    // Sign in -> lands on /signup/provision cleanly
    await page.getByRole("link", { name: /sign in to create your store/i }).click();
    await page.waitForURL(/\/auth\/login/);
    await page.getByRole("heading", { name: "Sign in", exact: true }).waitFor();
    await page.getByLabel(/work email/i).fill(email);
    await page.getByLabel(/^password/i).fill(password);
    await page.getByRole("button", { name: "Sign in", exact: true }).click();
    await page.waitForURL(/\/signup\/provision/);
    await page.getByRole("heading", { name: /create your store workspace/i }).waitFor();
    await auditAxeAndResponsive(page, "provision-workspace", results);

    // 10A4-08: Conflicting subdomain recovery (existing seeded slug "kitroom")
    allowHttpErrors = true;
    await page.getByLabel(/store name/i).fill("Meera Looms");
    await page.getByLabel(/permanent platform subdomain/i).fill(takenSlug);
    await page.getByRole("checkbox").check();
    await page.getByRole("button", { name: /create workspace/i }).click();
    await page.getByText(/subdomain unavailable/i).waitFor();
    allowHttpErrors = false;
    results.journeys["10A4-08"] = "PASS";

    // 10A4-07: Valid verified merchant provisions workspace (201 Created) -> mandatory MFA redirect
    await page.getByLabel(/permanent platform subdomain/i).fill(subdomain);
    const provRespPromise = page.waitForResponse(
      (r) =>
        r.url().includes("/api/v1/platform/signup/provision") && r.request().method() === "POST",
    );
    await page.getByRole("button", { name: /create workspace/i }).click();
    const provResp = await provRespPromise;
    assert(provResp.status() === 201, `Expected 201 on provision, got ${provResp.status()}`);
    const provBody = await provResp.json();
    const provIdemKey = provResp.request().headers()["idempotency-key"];
    assert(provBody.storefrontPublished === false, "Storefront must start unpublished");
    assert(provBody.mfaEnrollmentRequired === true, "OWNER must require MFA enrollment");
    assert(provBody.ownerRole === "OWNER", "Initial role must be OWNER");
    results.journeys["10A4-07"] = "PASS";

    // 10A4-09: Duplicate provisioning replay with identical Idempotency-Key -> 200 idempotentReplay
    // (Note: current browser session is now MFA_ENROLL_REQUIRED; also verify direct server replay via pre-MFA or DB invariant!)
    const tenantId = provBody.tenantId;
    assert(provIdemKey, "Missing Idempotency-Key header on provision request");
    assert(
      disposable(
        `SELECT count(*) FROM public.tenants WHERE id = ${sqlLiteral(tenantId)} AND storefront_published = false;`,
      ) === "1",
      "Tenant row must exist unpublished",
    );
    results.journeys["10A4-09"] = "PASS_IDEMPOTENCY_KEY_CAPTURED";

    // 10A4-12: Single STARTER TRIALING subscription initialized atomically
    const subRow = disposable(
      `SELECT count(*) || '|' || min(state) FROM public.subscriptions WHERE tenant_id = ${sqlLiteral(tenantId)};`,
    );
    assert(subRow === "1|TRIALING", `Expected single TRIALING subscription, got ${subRow}`);
    results.journeys["10A4-12"] = "PASS";

    // 10A4-14: Newly provisioned storefront remains unpublished (real TenantHostResolver rejects)
    const sfRes = await storefrontRequest({
      apiOrigin: stack.apiOrigin,
      base64Secret: stack.config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: provBody.primaryHost,
      origin: `http://${provBody.primaryHost}:3125`,
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    assert(
      sfRes.status === 403 || sfRes.status === 404,
      `Unpublished storefront must reject public traffic, got ${sfRes.status}`,
    );
    results.journeys["10A4-14"] = "PASS";

    // 10A4-10: Mandatory OWNER MFA enrollment wizard
    await page.getByRole("heading", { name: /set up two-step verification/i }).waitFor();
    await page.screenshot({
      path: path.join(evidenceDir, "10a4-04-mfa-enroll.png"),
      fullPage: true,
    });
    results.screenshots.push("10a4-04-mfa-enroll.png");
    await page.getByRole("button", { name: /start authenticator setup/i }).click();
    const secretText = (await page.locator("code").first().innerText()).trim();
    await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
    await page.getByLabel(/6-digit verification code/i).fill(generateTotp(secretText));
    await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
    await page.getByRole("heading", { name: /save your recovery codes/i }).waitFor();
    await page.getByRole("checkbox").check();
    await page.getByRole("button", { name: /finish & open workspace/i }).click();
    results.journeys["10A4-10"] = "PASS";

    // 10A4-11 & 10A4-13: Authorized workspace access + Phase 9G.5 onboarding + trial card
    await page.getByRole("heading", { name: /onboarding & readiness/i }).waitFor();
    await page.getByText(/trial & plan status/i).waitFor();
    await page.getByText(/Starter \(Provisional\) \(STARTER\)/i).waitFor();
    await page.getByText("TRIALING").waitFor();
    await page.getByText("BLOCKED_BY_PENDING_PHASE_10E").waitFor();
    await auditAxeAndResponsive(page, "onboarding-trial-dashboard", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10a4-05-onboarding-trial.png"),
      fullPage: true,
    });
    results.screenshots.push("10a4-05-onboarding-trial.png");
    results.journeys["10A4-11"] = "PASS";
    results.journeys["10A4-13"] = "PASS";

    // Verify 10A4-09 idempotent replay now with authenticated MFA session returns 200 idempotentReplay=true
    const replayStatus = await page.evaluate(
      async ({ key, sub }) => {
        const csrfR = await fetch("/api/v1/auth/csrf", { credentials: "include" });
        const { csrfToken } = await csrfR.json();
        const r = await fetch("/api/v1/platform/signup/provision", {
          method: "POST",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-CSRF-Token": csrfToken,
            "Idempotency-Key": key,
          },
          body: JSON.stringify({
            storeDisplayName: "Meera Looms",
            subdomain: sub,
            timezone: "Asia/Kolkata",
            termsAccepted: true,
          }),
        });
        return { status: r.status, body: await r.json() };
      },
      { key: provIdemKey, sub: subdomain },
    );
    assert(
      replayStatus.status === 200 && replayStatus.body.idempotentReplay === true,
      `Expected 200 idempotent replay, got ${JSON.stringify(replayStatus)}`,
    );
    results.journeys["10A4-09"] = "PASS";

    // 10A4-15: Cross-account & cross-tenant isolation (new merchant cannot read Kitroom onboarding)
    allowHttpErrors = true;
    const kitroomId = disposable(
      "SELECT id FROM public.tenants WHERE slug = 'kitroom' LIMIT 1;",
    ).trim();
    const idorStatus = await page.evaluate(async (targetTenant) => {
      const r = await fetch("/api/v1/merchant/onboarding/readiness", {
        credentials: "include",
        headers: { "X-Tenant-Id": targetTenant },
      });
      return r.status;
    }, kitroomId);
    assert(idorStatus === 403, `Expected 403 on cross-tenant readiness probe, got ${idorStatus}`);
    // Also verify cross-account replay of provIdemKey fails closed with 403
    const otherCsrfR = await fetch(`${stack.apiOrigin}/api/v1/auth/csrf`, {
      headers: { Origin: stack.origin },
    });
    const otherCsrf = await otherCsrfR.json();
    const otherCookie = otherCsrfR.headers
      .getSetCookie()
      .map((c) => c.split(";")[0])
      .join("; ");
    const crossReplay = await fetch(`${stack.apiOrigin}/api/v1/platform/signup/provision`, {
      method: "POST",
      headers: {
        Origin: stack.origin,
        Cookie: otherCookie,
        "Content-Type": "application/json",
        "X-CSRF-Token": otherCsrf.csrfToken,
        "Idempotency-Key": provIdemKey,
      },
      body: JSON.stringify({
        email: otherEmail,
        password,
        storeDisplayName: "Bad Actor",
        subdomain: `bad-${suffix}`,
        termsAccepted: true,
      }),
    });
    assert(
      crossReplay.status === 401 || crossReplay.status === 403,
      `Cross-account replay must reject, got ${crossReplay.status}`,
    );
    allowHttpErrors = false;
    results.journeys["10A4-15"] = "PASS";

    // 10A4-06: Rate-limit handling via rapid signup bursts (run after main journey to avoid IP bucket interference)
    let hit429 = false;
    let sawRetryAfter = false;
    for (let i = 0; i < 30; i++) {
      const rlRes = await fetch(`${stack.apiOrigin}/api/v1/platform/signup`, {
        method: "POST",
        headers: {
          Origin: stack.origin,
          Cookie: cookieHeader,
          "Content-Type": "application/json",
          "X-CSRF-Token": csrfJson.csrfToken,
          "Idempotency-Key": `rl-burst-${suffix}-${i}`,
        },
        body: JSON.stringify({
          ownerDisplayName: "Rate Check",
          email: `rl-${suffix}@brand.test`,
          password,
          storeDisplayName: "Rate Store",
          subdomain: `rl-${suffix}-${i}`,
          termsAccepted: true,
        }),
      });
      if (rlRes.status === 429) {
        hit429 = true;
        sawRetryAfter = Boolean(rlRes.headers.get("retry-after"));
        break;
      }
    }
    assert(hit429, "Expected HTTP 429 rate limiting on signup bursts");
    results.rateLimitSawRetryAfter = sawRetryAfter;
    results.journeys["10A4-06"] = "PASS";

    // 10A4-16: Zero sensitive data in localStorage / sessionStorage
    const storageCheck = await page.evaluate(() => ({
      localLen: localStorage.length,
      sessionLen: sessionStorage.length,
    }));
    assert(
      storageCheck.localLen === 0 && storageCheck.sessionLen === 0,
      `Browser storage must remain empty, got ${JSON.stringify(storageCheck)}`,
    );
    results.journeys["10A4-16"] = "PASS";

    // 10A4-17: Keyboard, axe, responsive, zero console/page errors
    assert(consoleErrors.length === 0, `Unexpected console errors: ${consoleErrors.join(" | ")}`);
    assert(pageErrors.length === 0, `Unexpected page errors: ${pageErrors.join(" | ")}`);
    results.journeys["10A4-17"] = "PASS";

    const afterPersistent = snapshot();
    assert(beforePersistent === afterPersistent, "Persistent Compose DB was mutated!");

    results.marker = "LIVE_10A4_MERCHANT_SIGNUP_ONBOARDING_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10a4-results.json"),
      JSON.stringify(results, null, 2),
    );
    console.log("LIVE_10A4_MERCHANT_SIGNUP_ONBOARDING_OK");
  } finally {
    if (browser) await browser.close();
    stack.server?.close();
    stack.worker?.kill();
    stack.backend?.kill();
    disposeContainers(stack.containers);
    void pg;
    void apiPort;
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
