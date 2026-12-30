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

function localStorefrontGet(port, hostHeader, urlPath, cookieHeader = "") {
  return new Promise((resolve, reject) => {
    const headers = { Host: hostHeader };
    if (cookieHeader) headers.Cookie = cookieHeader;
    const req = http.request(
      {
        hostname: "127.0.0.1",
        port,
        path: urlPath,
        method: "GET",
        headers,
      },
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
  let allowHttp = false;
  page.on("console", (m) => {
    if (m.type() === "error" && !allowHttp) consoleErrors.push(m.text());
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
  return { context, page, consoleErrors, pageErrors, setAllowHttp: (v) => (allowHttp = v) };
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
  const beforeFlyway = persistentFlywayState();
  assert(
    beforeFlyway === "063|63|0",
    `Expected persistent DB at V063 (063|63|0), got ${beforeFlyway}`,
  );

  const stack = await bootDisposableOrdersStack({
    extraEnv: {
      COMMERCEOS_FLYWAY_ENABLED: "true",
      COMMERCEOS_STOREFRONT_PREVIEW_SCHEME: "http",
      COMMERCEOS_STOREFRONT_PREVIEW_PORT: String(storefrontPort),
      COMMERCEOS_AUTH_MERCHANT_ORIGINS: `http://localhost:${spaPort}`,
    },
  });

  let sfProc;
  let browser;
  const results = {
    startedAt: new Date().toISOString(),
    marker: "PENDING",
    checks: {},
    a11y: [],
    screenshots: [],
    persistentFlywayBefore: beforeFlyway,
  };

  try {
    const { origin, apiOrigin, config } = stack;
    sfProc = startStorefrontServer(storefrontPort, apiOrigin, config);
    await waitForHttp(`http://127.0.0.1:${storefrontPort}/robots.txt`);

    const suffix = crypto.randomBytes(3).toString("hex");
    const password = `PrevPass#${suffix}2026`;
    const ownerEmail = `pv-owner-${suffix}@commerceos.example`;
    const catEmail = `pv-cat-${suffix}@commerceos.example`;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");

    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Preview Owner");
    await registerMerchantUser(apiOrigin, origin, catEmail, password, "Preview Catalog");
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN (${sqlLiteral(ownerEmail)}, ${sqlLiteral(catEmail)});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(loomTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'CATALOG','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(catEmail)};`,
    );

    const kitPubBefore = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      origin: `http://kitroom.commerceos.local:${storefrontPort}`,
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    const origKitBrand = kitPubBefore.json.theme.settings.brandName;

    browser = await chromium.launch({
      headless: true,
      args: ["--host-resolver-rules=MAP *.commerceos.local 127.0.0.1"],
    });
    const owner = await enrollAndLogin(browser, origin, ownerEmail, password, /Kitroom/i);
    const { page } = owner;

    // Save Kitroom theme draft + custom page draft
    const draftSave = await apiFetchInPage(page, "/merchant/storefront/theme/draft", kitTenant, {
      method: "PUT",
      extraHeaders: { "If-Match": '"0"' },
      body: {
        presetCode: "WARM_CRAFT",
        settings: {
          brandName: "Kitroom Preview Brand",
          accentColor: "#1E3A8A",
          onAccentColor: "#FFFFFF",
          fontPreset: "INTER",
          layoutPreset: "SHOWCASE",
          navigation: [{ label: "Catalog", href: "/products" }],
          footer: { tagline: "Signed preview theme draft", showPolicyLinks: true },
        },
      },
    });
    assert(draftSave.status === 201, `Expected 201 theme draft, got ${draftSave.status}`);

    const draftSlug = `preview-story-${suffix}`;
    const pageCreate = await apiFetchInPage(page, "/merchant/storefront/pages", kitTenant, {
      method: "POST",
      body: {
        slug: draftSlug,
        title: "Kitroom Draft Story",
        seo: { title: "Draft Story SEO", description: "Private draft description" },
        bodyText: "Rendered strictly inside signed draft preview; never leaked publicly.",
        sections: [
          {
            type: "HERO",
            schemaVersion: 1,
            props: { heading: "Draft Story Hero", subheading: "Signed preview verification." },
          },
        ],
      },
    });
    assert(pageCreate.status === 201, `Expected 201 page draft, got ${pageCreate.status}`);

    // Issue preview via real merchant UI on /storefront/theme
    await page.getByRole("link", { name: /^Theme$/i }).click();
    await page.getByRole("heading", { name: /theme editor/i }).waitFor();
    await page.getByRole("button", { name: /open signed preview/i }).click();
    await page.getByText(/signed preview ready/i).waitFor();
    const previewHref = await page
      .getByRole("link", { name: /launch preview tab/i })
      .getAttribute("href");
    assert(
      previewHref && previewHref.includes("/preview/enter?token="),
      `Invalid preview link: ${previewHref}`,
    );
    await page.screenshot({
      path: path.join(evidenceDir, "10b4-01-merchant-preview-card.png"),
      fullPage: true,
    });
    results.screenshots.push("10b4-01-merchant-preview-card.png");
    results.checks["10B4-01_merchant_issues_preview_ui"] = "PASS";

    // Open real Next.js storefront preview tab, verify URL strips token & cookie is HttpOnly
    const sfContext = await browser.newContext({
      viewport: { width: 1440, height: 900 },
      reducedMotion: "reduce",
    });
    const sfPage = await sfContext.newPage();
    const sfConsoleErrors = [];
    const sfPageErrors = [];
    sfPage.on("console", (m) => {
      if (m.type() === "error") sfConsoleErrors.push(m.text());
    });
    sfPage.on("pageerror", (e) => sfPageErrors.push(e.message));

    const previewRes = await sfPage.goto(previewHref, { waitUntil: "networkidle" });
    assert(
      previewRes && previewRes.status() === 200,
      `Preview enter failed: ${previewRes?.status()}`,
    );
    assert(!sfPage.url().includes("token="), `Preview token leaked in URL bar: ${sfPage.url()}`);
    assert(sfPage.url().endsWith("/preview"), `Expected redirect to /preview, got ${sfPage.url()}`);
    const headers = previewRes.headers();
    assert(
      (headers["cache-control"] ?? "").includes("no-store") &&
        (headers["cache-control"] ?? "").includes("private"),
      `Weak Cache-Control: ${headers["cache-control"]}`,
    );
    assert(
      headers["x-robots-tag"] === "noindex, nofollow",
      `Expected noindex, nofollow, got ${headers["x-robots-tag"]}`,
    );
    const csp = headers["content-security-policy"] ?? "";
    assert(
      csp.includes("script-src") && !csp.includes("unsafe-inline") && !csp.includes("unsafe-eval"),
      `CSP weakened on preview: ${csp}`,
    );
    const storageCheck = await sfPage.evaluate(() => ({
      ls: JSON.stringify(localStorage),
      ss: JSON.stringify(sessionStorage),
      cookie: document.cookie,
    }));
    assert(
      !storageCheck.ls.includes("v1.") &&
        !storageCheck.ss.includes("v1.") &&
        !storageCheck.cookie.includes("cos_preview"),
      "Preview token must stay HttpOnly and never appear in Web Storage or document.cookie",
    );
    await sfPage.getByTestId("draft-preview-banner").waitFor();
    const bodyText = await sfPage.locator("body").textContent();
    assert(
      bodyText.includes("Kitroom Preview Brand"),
      "Draft theme brand name did not render in real storefront preview",
    );
    await auditAxeAndResponsive(sfPage, "storefront-preview-home", results);
    await sfPage.screenshot({
      path: path.join(evidenceDir, "10b4-02-kitroom-preview-home.png"),
      fullPage: true,
    });
    results.screenshots.push("10b4-02-kitroom-preview-home.png");
    results.checks["10B4-03_09_12_13_15_19_preview_home_and_headers"] = "PASS";

    // Preview draft CSS route returns draft accent #1E3A8A and no-store
    const sfCookies = await sfContext.cookies(`http://kitroom.commerceos.local:${storefrontPort}`);
    const previewCookieHeader = sfCookies.map((c) => `${c.name}=${c.value}`).join("; ");
    const cssRes = await localStorefrontGet(
      storefrontPort,
      `kitroom.commerceos.local:${storefrontPort}`,
      "/preview/theme.css",
      previewCookieHeader,
    );
    assert(cssRes.status === 200, `Preview CSS failed: ${cssRes.status}`);
    assert(cssRes.text.includes("#1E3A8A"), "Preview CSS missing draft accent #1E3A8A");
    assert(
      String(cssRes.headers["cache-control"] ?? "").includes("no-store"),
      "Preview CSS must be no-store",
    );

    // Public Kitroom homepage & sitemap/robots stay untouched and exclude drafts & /preview
    const pubPage = await sfContext.newPage();
    await pubPage.goto(`http://kitroom.commerceos.local:${storefrontPort}/`, {
      waitUntil: "networkidle",
    });
    const pubBody = await pubPage.locator("body").textContent();
    assert(
      pubBody.includes(origKitBrand) && !pubBody.includes("Kitroom Preview Brand"),
      "Public storefront leaked uncommitted draft brand!",
    );
    await pubPage.screenshot({
      path: path.join(evidenceDir, "10b4-03-kitroom-public-unchanged.png"),
      fullPage: true,
    });
    results.screenshots.push("10b4-03-kitroom-public-unchanged.png");
    const sitemapRes = await localStorefrontGet(
      storefrontPort,
      `kitroom.commerceos.local:${storefrontPort}`,
      "/sitemap.xml",
    );
    const sitemapXml = sitemapRes.text;
    assert(
      !sitemapXml.includes("/preview") && !sitemapXml.includes(draftSlug),
      "Sitemap leaked /preview or draft page slug",
    );
    const robotsRes = await localStorefrontGet(
      storefrontPort,
      `kitroom.commerceos.local:${storefrontPort}`,
      "/robots.txt",
    );
    assert(
      robotsRes.status === 200 &&
        !robotsRes.text.includes(draftSlug) &&
        robotsRes.text.includes("/preview"),
      "robots.txt missing /preview disallow or leaked draft slug",
    );
    results.checks["10B4-11_14_public_and_sitemap_isolated"] = "PASS";

    // Preview custom draft PAGE via merchant issuance
    const pageIssue = await apiFetchInPage(page, "/merchant/storefront/preview-tokens", kitTenant, {
      method: "POST",
      body: { target: "PAGE", pageSlug: draftSlug },
    });
    assert(pageIssue.status === 200, `Expected 200 page preview token, got ${pageIssue.status}`);
    const pagePreviewJson = JSON.parse(pageIssue.text);
    const pRes = await sfPage.goto(pagePreviewJson.previewUrl, { waitUntil: "networkidle" });
    assert(pRes && pRes.status() === 200, `Page preview failed: ${pRes?.status()}`);
    assert(
      sfPage.url().endsWith(`/preview/pages/${draftSlug}`),
      `Expected /preview/pages/${draftSlug}, got ${sfPage.url()}`,
    );
    assert(
      (await sfPage.locator("body").textContent()).includes("Kitroom Draft Story"),
      "Draft page title did not render in real storefront preview",
    );
    await auditAxeAndResponsive(sfPage, "storefront-preview-page", results);
    await sfPage.screenshot({
      path: path.join(evidenceDir, "10b4-04-kitroom-preview-page.png"),
      fullPage: true,
    });
    results.screenshots.push("10b4-04-kitroom-preview-page.png");
    results.checks["10B4-10_page_draft_renders_in_storefront"] = "PASS";

    // Exit preview clears HttpOnly cookie and redirects to /preview?status=exited
    await sfPage.getByRole("button", { name: /exit preview/i }).click();
    await sfPage.waitForURL(
      `http://kitroom.commerceos.local:${storefrontPort}/preview?status=exited`,
    );
    const postExitCookies = await sfContext.cookies(
      `http://kitroom.commerceos.local:${storefrontPort}`,
    );
    assert(
      !postExitCookies.some((c) => c.name === "cos_preview" && c.value),
      "Exit preview must clear cos_preview cookie",
    );
    results.checks["10B4-exit_preview_clears_cookie"] = "PASS";

    // Cross-tenant replay against Loomcraft rejected
    const loomReplayUrl = pagePreviewJson.previewUrl.replace(
      "kitroom.commerceos.local",
      "loomcraft.commerceos.local",
    );
    await sfPage.goto(loomReplayUrl, { waitUntil: "networkidle" });
    assert(
      (await sfPage.locator("body").textContent()).includes("Preview unavailable"),
      "Cross-tenant Loomcraft replay MUST fail closed",
    );
    results.checks["10B4-07_20_cross_tenant_preview_rejected"] = "PASS";

    assert(sfConsoleErrors.length === 0, `Storefront preview console errors: ${sfConsoleErrors}`);
    assert(sfPageErrors.length === 0, `Storefront preview page errors: ${sfPageErrors}`);
    await sfContext.close();
    await owner.context.close();

    // CATALOG user denied 403
    const cat = await enrollAndLogin(browser, origin, catEmail, password, /Kitroom/i);
    cat.setAllowHttp(true);
    const catIssue = await apiFetchInPage(
      cat.page,
      "/merchant/storefront/preview-tokens",
      kitTenant,
      { method: "POST", body: { target: "THEME" } },
    );
    assert(
      catIssue.status === 403,
      `Expected 403 for CATALOG preview issue, got ${catIssue.status}`,
    );
    cat.setAllowHttp(false);
    await cat.context.close();
    results.checks["10B4-02_unauthorized_preview_denied"] = "PASS";

    const afterPersistent = snapshot();
    const afterFlyway = persistentFlywayState();
    assert(afterPersistent === beforePersistent, "Persistent PostgreSQL mutated during 10B.4!");
    assert(afterFlyway === "063|63|0", `Persistent Flyway drifted to ${afterFlyway}`);
    results.persistentFlywayAfter = afterFlyway;
    results.checks["10B4-21_a11y_responsive_and_db_preserved"] = "PASS";

    results.marker = "LIVE_10B4_SIGNED_STOREFRONT_PREVIEW_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10b4-results.json"),
      `${JSON.stringify(results, null, 2)}\n`,
      "utf8",
    );
    console.log("LIVE_10B4_SIGNED_STOREFRONT_PREVIEW_OK");
  } finally {
    if (browser) await browser.close();
    if (sfProc) sfProc.kill();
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
