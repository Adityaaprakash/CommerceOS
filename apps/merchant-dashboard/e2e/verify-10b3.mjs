import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { assert, disposable, root, snapshot, widths } from "./verify-9c2.mjs";
import { disposeContainers, registerMerchantUser } from "./verify-9c5.mjs";
import {
  apiFetchInPage,
  bootDisposableOrdersStack,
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
    },
  });

  const results = {
    startedAt: new Date().toISOString(),
    marker: "PENDING",
    checks: {},
    a11y: [],
    screenshots: [],
    persistentFlywayBefore: beforeFlyway,
  };
  let browser;

  try {
    const { origin, apiOrigin, config } = stack;
    const suffix = crypto.randomBytes(3).toString("hex");
    const password = `PagesPass#${suffix}2026`;
    const ownerEmail = `pg-owner-${suffix}@commerceos.example`;
    const catalogEmail = `pg-cat-${suffix}@commerceos.example`;
    const cloneFlyway = disposable(
      "SELECT COALESCE(MAX(version),'none') || '|' || COUNT(*) FILTER (WHERE success) || '|' || COUNT(*) FILTER (WHERE NOT success) FROM public.flyway_schema_history WHERE version IS NOT NULL;",
    );
    assert(cloneFlyway === "064|64|0", `Expected disposable DB at V064, got ${cloneFlyway}`);
    results.disposableFlyway = cloneFlyway;

    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const pubHomeBefore = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      origin: "http://kitroom.commerceos.local:3125",
      method: "GET",
      requestPath: "/api/v1/storefront/pages/home",
    });
    assert(pubHomeBefore.status === 200, `Public home failed: ${pubHomeBefore.status}`);
    const origHomeTitle = pubHomeBefore.json.title;

    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Pages Owner");
    await registerMerchantUser(apiOrigin, origin, catalogEmail, password, "Pages Catalog");
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN (${sqlLiteral(ownerEmail)}, ${sqlLiteral(catalogEmail)});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(loomTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'CATALOG','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(catalogEmail)};`,
    );

    browser = await chromium.launch({ headless: true });
    const owner = await enrollAndLogin(browser, origin, ownerEmail, password, /Kitroom/i);
    const { page, setAllowHttp } = owner;

    // 10B3-01..03: Open Pages via sidebar link; verify no fake Publish button and published list.
    await page.getByRole("link", { name: /^Pages$/i }).click();
    await page.getByRole("heading", { name: /storefront pages/i }).waitFor();
    assert(
      (await page.getByText(/validation issues/i).count()) === 0,
      "Seeded published pages with normal punctuation (e.g. semicolons) must not trigger false validation errors",
    );
    assert(
      (await page.getByRole("button", { name: /^publish$/i }).count()) === 0,
      "Must not render fake Publish button in 10B.3",
    );
    await auditAxeAndResponsive(page, "pages-editor-initial", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10b3-01-kitroom-initial.png"),
      fullPage: true,
    });
    results.screenshots.push("10b3-01-kitroom-initial.png");
    results.checks["10B3-01_03_load_and_no_fake_publish"] = "PASS";

    // 10B3-04..06: Create new draft page; reject reserved slug; create valid custom draft page.
    await page.getByRole("button", { name: /new draft page/i }).click();
    await page.locator("#page-slug").fill("checkout");
    await page.locator("#page-title").fill("Blocked Route");
    await page.getByText(/reserved for storefront system routes/i).waitFor();
    assert(
      await page.getByRole("button", { name: /create draft page/i }).isDisabled(),
      "Create must be disabled for reserved slug",
    );
    const draftSlug = `craft-story-${suffix}`;
    await page.locator("#page-slug").fill(draftSlug);
    await page.locator("#page-title").fill("Our Craft Story");
    await page.locator("#page-seo-title").fill("Craft Story SEO");
    await page.locator("#page-body-text").fill("Hand-finished apparel crafted in small batches.");
    await page.getByRole("button", { name: /create draft page/i }).click();
    await page.getByText(/new draft page created privately/i).waitFor();
    await auditAxeAndResponsive(page, "pages-editor-created-draft", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10b3-02-created-draft-page.png"),
      fullPage: true,
    });
    results.screenshots.push("10b3-02-created-draft-page.png");
    results.checks["10B3-04_06_reserved_blocked_and_draft_created"] = "PASS";

    // 10B3-07..10: Edit draft page, script guard, section reorder/remove, save, 412 conflict reload.
    setAllowHttp(true);
    const xssApi = await apiFetchInPage(page, `/merchant/storefront/pages`, kitTenant, {
      method: "POST",
      body: {
        slug: `xss-${suffix}`,
        title: "XSS",
        bodyText: "<script>alert(1)</script>",
        sections: [],
      },
    });
    assert(xssApi.status === 422, `Expected 422 for script injection, got ${xssApi.status}`);
    setAllowHttp(false);

    await page.locator("#page-title").fill("Our Updated Craft Story");
    await page.getByRole("button", { name: /add section/i }).click();
    await page.getByRole("button", { name: /move section 2 up/i }).click();
    await page.getByRole("button", { name: /save draft/i }).click();
    await page.getByText(/page draft saved/i).waitFor();
    await page.getByText(/draft v2/i).waitFor();
    await page.screenshot({
      path: path.join(evidenceDir, "10b3-03-updated-sections.png"),
      fullPage: true,
    });
    results.screenshots.push("10b3-03-updated-sections.png");

    await page.locator("#page-title").fill("Stale Local Edit");
    const remoteWin = await apiFetchInPage(
      page,
      `/merchant/storefront/pages/${draftSlug}/draft`,
      kitTenant,
      {
        method: "PUT",
        extraHeaders: { "If-Match": '"2"' },
        body: {
          title: "Remote Winner Story",
          seo: { title: "Remote SEO", description: "Winner" },
          bodyText: "Winner body.",
          sections: [{ type: "HERO", schemaVersion: 1, props: { heading: "Winner Hero" } }],
        },
      },
    );
    assert(remoteWin.status === 200, `Remote draft update failed: ${remoteWin.status}`);
    setAllowHttp(true);
    await page.getByRole("button", { name: /save draft/i }).click();
    await page.getByText(/page draft modified in another session/i).waitFor();
    setAllowHttp(false);
    await page.getByRole("button", { name: /reload latest draft/i }).click();
    await page.waitForFunction(() => {
      const el = document.querySelector("#page-title");
      return el && el.value === "Remote Winner Story";
    });
    results.checks["10B3-07_10_sections_xss_and_412_conflict"] = "PASS";

    // 10B3-11: Public storefront routes & config exclude unpublished draft completely.
    const pubDraft = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      origin: "http://kitroom.commerceos.local:3125",
      method: "GET",
      requestPath: `/api/v1/storefront/pages/${draftSlug}`,
    });
    assert(pubDraft.status === 404, `Draft page leaked publicly: ${pubDraft.status}`);
    const pubHomeAfter = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      origin: "http://kitroom.commerceos.local:3125",
      method: "GET",
      requestPath: "/api/v1/storefront/pages/home",
    });
    assert(
      pubHomeAfter.status === 200 && pubHomeAfter.json.title === origHomeTitle,
      "Published home page must stay untouched",
    );
    const pubCfg = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      origin: "http://kitroom.commerceos.local:3125",
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    assert(
      pubCfg.status === 200 && !pubCfg.text.includes(draftSlug),
      "Public config/sitemap slugs must exclude draft pages",
    );
    results.checks["10B3-11_public_storefront_and_seo_isolated"] = "PASS";

    // 10B3-12: Workspace switch to Loomcraft isolates Kitroom drafts completely.
    await page.getByRole("button", { name: /Kitroom.*switch workspace/i }).click();
    await page.getByRole("menuitemradio", { name: /Loomcraft/i }).click();
    await page.waitForFunction((slug) => !document.body.textContent?.includes(slug), draftSlug);
    await auditAxeAndResponsive(page, "pages-editor-loomcraft", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10b3-04-loomcraft-isolated.png"),
      fullPage: true,
    });
    results.screenshots.push("10b3-04-loomcraft-isolated.png");

    await page.setViewportSize({ width: 390, height: 844 });
    await page.screenshot({
      path: path.join(evidenceDir, "10b3-05-mobile-390.png"),
      fullPage: true,
    });
    results.screenshots.push("10b3-05-mobile-390.png");
    await page.setViewportSize({ width: 1440, height: 900 });
    results.checks["10B3-12_workspace_switch_isolation"] = "PASS";

    assert(owner.consoleErrors.length === 0, `Owner console errors: ${owner.consoleErrors}`);
    assert(owner.pageErrors.length === 0, `Owner page errors: ${owner.pageErrors}`);
    await owner.context.close();

    // 10B3-13: CATALOG role denied in UI & API (403).
    const cat = await enrollAndLogin(browser, origin, catalogEmail, password, /Kitroom/i);
    await cat.page.goto(`${origin}/storefront/pages`, { waitUntil: "networkidle" });
    await cat.page.getByText(/permission required/i).waitFor();
    cat.setAllowHttp(true);
    const catApi = await apiFetchInPage(cat.page, "/merchant/storefront/pages", kitTenant, {
      method: "GET",
    });
    assert(catApi.status === 403, `Expected 403 for CATALOG user, got ${catApi.status}`);
    cat.setAllowHttp(false);
    assert(cat.consoleErrors.length === 0, `Catalog console errors: ${cat.consoleErrors}`);
    assert(cat.pageErrors.length === 0, `Catalog page errors: ${cat.pageErrors}`);
    await cat.context.close();
    results.checks["10B3-13_rbac_denied_ui_and_api"] = "PASS";

    const afterPersistent = snapshot();
    const afterFlyway = persistentFlywayState();
    assert(afterPersistent === beforePersistent, "Persistent PostgreSQL mutated during 10B.3!");
    assert(afterFlyway === "063|63|0", `Persistent Flyway drifted to ${afterFlyway}`);
    results.persistentFlywayAfter = afterFlyway;
    results.checks["10B3-14_20_persistent_db_preserved_v063"] = "PASS";

    results.marker = "LIVE_10B3_STOREFRONT_PAGE_EDITOR_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10b3-results.json"),
      `${JSON.stringify(results, null, 2)}\n`,
      "utf8",
    );
    console.log("LIVE_10B3_STOREFRONT_PAGE_EDITOR_OK");
  } finally {
    if (browser) await browser.close();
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
