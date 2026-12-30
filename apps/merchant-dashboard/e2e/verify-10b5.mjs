import { execFileSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import { createRequire } from "node:module";
import path from "node:path";
import { assert, disposable, root, snapshot, spaPort, widths } from "./verify-9c2.mjs";
import { disposeContainers, registerMerchantUser } from "./verify-9c5.mjs";
import {
  apiFetchInPage,
  bootDisposableOrdersStack,
  storefrontPort,
  storefrontRequest,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-10b");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];
const storefrontPortB = 3126;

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

function localStorefrontGet(port, hostHeader, urlPath) {
  return new Promise((resolve, reject) => {
    const req = http.request(
      { hostname: "127.0.0.1", port, path: urlPath, method: "GET", headers: { Host: hostHeader } },
      (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () =>
          resolve({
            status: res.statusCode ?? 0,
            headers: res.headers,
            text: Buffer.concat(chunks).toString("utf8"),
          }),
        );
      },
    );
    req.on("error", reject);
    req.end();
  });
}

async function waitForHttp(url, timeoutMs = 45000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(url);
      if (res.status < 500) return;
    } catch {
      /* retry */
    }
    await new Promise((r) => setTimeout(r, 300));
  }
  throw new Error(`Timed out waiting for ${url}`);
}

async function waitForOutboxPublished(tenantId, expectedCount, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const published = Number.parseInt(
      disposable(
        `SELECT COUNT(*)::int FROM public.outbox_events WHERE tenant_id = ${sqlLiteral(tenantId)}::uuid AND type = 'STOREFRONT_CONTENT_INVALIDATED' AND state = 'PUBLISHED';`,
      ),
      10,
    );
    if (published >= expectedCount) return published;
    await new Promise((r) => setTimeout(r, 400));
  }
  throw new Error(
    `Timed out waiting for ${expectedCount} PUBLISHED STOREFRONT_CONTENT_INVALIDATED outbox events`,
  );
}

function startStorefrontServer(port, backendOrigin, config) {
  const nextBin = path.join(root, "apps/storefront/node_modules/next/dist/bin/next");
  return spawn(process.execPath, [nextBin, "start", "--port", String(port)], {
    cwd: path.join(root, "apps/storefront"),
    env: {
      ...process.env,
      ...config,
      NODE_ENV: "production",
      STOREFRONT_BACKEND_ORIGIN: backendOrigin,
      NEXT_PUBLIC_STOREFRONT_API_BASE_PATH: "/api",
      COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.local",
      COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      STOREFRONT_TRUST_FORWARDED_HOST: "false",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });
}

async function enrollAndLogin(browser, origin, email, password, workspaceLabel = /Kitroom/i) {
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    reducedMotion: "reduce",
  });
  const page = await context.newPage();
  const consoleErrors = [];
  const pageErrors = [];
  page.on("console", (m) => {
    if (m.type() === "error") consoleErrors.push(m.text());
  });
  page.on("pageerror", (e) => pageErrors.push(e.message));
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
  return { context, page, consoleErrors, pageErrors };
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
  await page.evaluate(() => window.scrollTo(0, 0));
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
  const beforeFlyway = persistentFlywayState();
  assert(
    beforeFlyway === "063|63|0",
    `Expected persistent DB at V063 (063|63|0), got ${beforeFlyway}`,
  );

  const stack = await bootDisposableOrdersStack({
    withWorker: true,
    extraEnv: {
      COMMERCEOS_FLYWAY_ENABLED: "true",
      COMMERCEOS_STOREFRONT_PREVIEW_SCHEME: "http",
      COMMERCEOS_STOREFRONT_PREVIEW_PORT: String(storefrontPort),
      COMMERCEOS_AUTH_MERCHANT_ORIGINS: `http://localhost:${spaPort}`,
      COMMERCEOS_WORKER_OUTBOX_POLL_DELAY_MS: "500",
    },
  });

  let sfProcA;
  let sfProcB;
  let browser;
  const results = {
    startedAt: new Date().toISOString(),
    marker: "PENDING",
    checks: {},
    a11y: [],
    screenshots: [],
    outboxPublished: 0,
    persistentFlywayBefore: beforeFlyway,
  };

  try {
    const { origin, apiOrigin, config } = stack;
    sfProcA = startStorefrontServer(storefrontPort, apiOrigin, config);
    sfProcB = startStorefrontServer(storefrontPortB, apiOrigin, config);
    await Promise.all([
      waitForHttp(`http://127.0.0.1:${storefrontPort}/robots.txt`),
      waitForHttp(`http://127.0.0.1:${storefrontPortB}/robots.txt`),
    ]);

    const suffix = crypto.randomBytes(3).toString("hex");
    const password = `PubPass#${suffix}2026`;
    const ownerEmail = `pub-owner-${suffix}@commerceos.example`;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Publish Owner");
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email = ${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};`,
    );

    const kitBefore = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      origin: `http://kitroom.commerceos.local:${storefrontPort}`,
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    const loomBefore = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "loomcraft.commerceos.local",
      origin: `http://loomcraft.commerceos.local:${storefrontPort}`,
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    const origKitBrand = kitBefore.json.theme.settings.brandName;
    const origLoomBrand = loomBefore.json.theme.settings.brandName;

    // Prewarm BOTH Next.js storefront instances for Kitroom & Loomcraft
    for (const port of [storefrontPort, storefrontPortB]) {
      const k = await localStorefrontGet(port, `kitroom.commerceos.local:${port}`, "/");
      assert(k.status === 200 && k.text.includes(origKitBrand), `Prewarm Kitroom :${port} failed`);
      const l = await localStorefrontGet(port, `loomcraft.commerceos.local:${port}`, "/");
      assert(
        l.status === 200 && l.text.includes(origLoomBrand),
        `Prewarm Loomcraft :${port} failed`,
      );
    }
    results.checks["prewarm_two_instances_redis_backed"] = "PASS";

    browser = await chromium.launch({
      headless: true,
      args: ["--host-resolver-rules=MAP *.commerceos.local 127.0.0.1"],
    });
    const owner = await enrollAndLogin(browser, origin, ownerEmail, password, /Kitroom/i);
    const { page } = owner;

    // Navigate to Theme editor, create & save draft, then publish via UI ConfirmDialog
    await page.getByRole("link", { name: /^theme$/i }).click();
    await page.getByRole("heading", { name: /theme editor/i }).waitFor();
    const saveDraft = await apiFetchInPage(page, "/merchant/storefront/theme/draft", kitTenant, {
      method: "PUT",
      extraHeaders: { "If-Match": '"0"' },
      body: {
        presetCode: "WARM_CRAFT",
        settings: {
          brandName: "Kitroom Live Published",
          accentColor: "#1E3A8A",
          onAccentColor: "#FFFFFF",
          fontPreset: "INTER",
          layoutPreset: "SHOWCASE",
          navigation: [{ label: "Catalog", href: "/products" }],
          footer: { tagline: "Published across 2 instances", showPolicyLinks: true },
        },
      },
    });
    assert(saveDraft.status === 201, `Draft save failed: ${saveDraft.status}`);
    await page.getByRole("button", { name: /reload theme/i }).click();
    await page.getByRole("button", { name: /publish draft/i }).waitFor();
    await page.getByRole("button", { name: /publish draft/i }).click();
    await page
      .getByRole("dialog")
      .getByRole("button", { name: /publish theme/i })
      .click();
    await page.getByText(/published theme revision 2/i).waitFor({ timeout: 15000 });
    await page.getByRole("button", { name: /restore rev 1/i }).waitFor({ timeout: 15000 });

    await waitForOutboxPublished(kitTenant, 1);
    results.checks["theme_publish_atomic_outbox_published"] = "PASS";

    // Audit merchant theme editor after publish (history visible)
    await auditAxeAndResponsive(page, "merchant-theme-published-history", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10b5-01-merchant-theme-published-history.png"),
      fullPage: true,
    });
    results.screenshots.push("10b5-01-merchant-theme-published-history.png");

    // Verify BOTH independent storefront instances reflect v2 while Loomcraft stays unchanged
    const sfCtx = await browser.newContext({
      viewport: { width: 1440, height: 900 },
      reducedMotion: "reduce",
    });
    const sfPage = await sfCtx.newPage();
    for (const [port, shot] of [
      [storefrontPort, "10b5-02-kitroom-sf-instance-a-v2.png"],
      [storefrontPortB, "10b5-03-kitroom-sf-instance-b-v2.png"],
    ]) {
      await sfPage.goto(`http://kitroom.commerceos.local:${port}/`, { waitUntil: "networkidle" });
      const text = await sfPage.locator("body").textContent();
      assert(
        text.includes("Kitroom Live Published"),
        `Storefront instance :${port} still served stale theme!`,
      );
      const css = await localStorefrontGet(
        port,
        `kitroom.commerceos.local:${port}`,
        "/storefront-theme.css",
      );
      assert(
        css.status === 200 && css.text.includes("#1E3A8A"),
        `Instance :${port} CSS missing #1E3A8A`,
      );
      await sfPage.screenshot({ path: path.join(evidenceDir, shot), fullPage: true });
      results.screenshots.push(shot);
      const l = await localStorefrontGet(port, `loomcraft.commerceos.local:${port}`, "/");
      assert(
        l.status === 200 &&
          l.text.includes(origLoomBrand) &&
          !l.text.includes("Kitroom Live Published"),
        `Loomcraft contaminated on :${port}!`,
      );
    }
    results.checks["multi_instance_publish_propagated_and_isolated"] = "PASS";

    // Rollback Kitroom back to archived Rev 1 -> verify BOTH instances restore original brand
    await page.getByRole("button", { name: /restore rev 1/i }).click();
    await page
      .getByRole("dialog")
      .getByRole("button", { name: /restore revision/i })
      .click();
    await page.getByText(/restored rev 1.*revision 3/i).waitFor({ timeout: 15000 });
    await waitForOutboxPublished(kitTenant, 2);
    for (const port of [storefrontPort, storefrontPortB]) {
      const k = await localStorefrontGet(port, `kitroom.commerceos.local:${port}`, "/");
      assert(
        k.status === 200 &&
          k.text.includes(origKitBrand) &&
          !k.text.includes("Kitroom Live Published"),
        `Storefront instance :${port} failed rollback invalidation!`,
      );
    }
    results.checks["multi_instance_rollback_restored"] = "PASS";

    // Custom page draft -> verify 404 on both instances -> publish via UI -> verify 200 on both
    const customSlug = `launch-${suffix}`;
    const pageCreate = await apiFetchInPage(page, "/merchant/storefront/pages", kitTenant, {
      method: "POST",
      body: {
        slug: customSlug,
        title: "Launch Story Published",
        seo: { title: "Launch Story", description: "Release update" },
        bodyText: "Live across both storefront nodes.",
        sections: [{ type: "HERO", props: { heading: "Launch Story Hero" } }],
      },
    });
    assert(pageCreate.status === 201, `Create page failed: ${pageCreate.status}`);
    for (const port of [storefrontPort, storefrontPortB]) {
      const beforePage = await localStorefrontGet(
        port,
        `kitroom.commerceos.local:${port}`,
        `/pages/${customSlug}`,
      );
      assert(
        beforePage.status === 404,
        `Draft page leaked publicly on :${port} (${beforePage.status})`,
      );
    }
    await page.getByRole("link", { name: /^pages$/i }).click();
    await page.getByRole("heading", { name: /storefront pages/i }).waitFor();
    await page.getByRole("button", { name: new RegExp(customSlug, "i") }).click();
    await page.getByRole("button", { name: /publish draft/i }).waitFor();
    await page.getByRole("button", { name: /publish draft/i }).click();
    await page
      .getByRole("dialog")
      .getByRole("button", { name: /publish page/i })
      .click();
    await page.getByText(new RegExp(`published /${customSlug}`, "i")).waitFor({ timeout: 15000 });
    results.outboxPublished = await waitForOutboxPublished(kitTenant, 3);
    await auditAxeAndResponsive(page, "merchant-page-published", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10b5-04-merchant-page-published.png"),
      fullPage: true,
    });
    results.screenshots.push("10b5-04-merchant-page-published.png");
    for (const port of [storefrontPort, storefrontPortB]) {
      const pubPage = await localStorefrontGet(
        port,
        `kitroom.commerceos.local:${port}`,
        `/pages/${customSlug}`,
      );
      assert(
        pubPage.status === 200 && pubPage.text.includes("Launch Story Published"),
        `Published page missing on :${port} (${pubPage.status})`,
      );
    }
    results.checks["custom_page_publish_multi_instance_ok"] = "PASS";

    assert(owner.consoleErrors.length === 0, `Console errors: ${owner.consoleErrors}`);
    assert(owner.pageErrors.length === 0, `Page errors: ${owner.pageErrors}`);
    await sfCtx.close();
    await owner.context.close();

    const afterPersistent = snapshot();
    const afterFlyway = persistentFlywayState();
    assert(afterPersistent === beforePersistent, "Persistent PostgreSQL mutated during 10B.5!");
    assert(afterFlyway === "063|63|0", `Persistent Flyway drifted to ${afterFlyway}`);
    results.persistentFlywayAfter = afterFlyway;
    results.marker = "LIVE_10B5_PUBLISH_ROLLBACK_CACHE_INVALIDATION_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10b5-results.json"),
      `${JSON.stringify(results, null, 2)}\n`,
      "utf8",
    );
    console.log("LIVE_10B5_PUBLISH_ROLLBACK_CACHE_INVALIDATION_OK");
  } finally {
    if (browser) await browser.close();
    if (sfProcA) sfProcA.kill();
    if (sfProcB) sfProcB.kill();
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
