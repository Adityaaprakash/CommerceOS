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
    const password = `ThemePass#${suffix}2026`;
    const multiOwnerEmail = `theme-owner-${suffix}@commerceos.example`;
    const catalogEmail = `theme-cat-${suffix}@commerceos.example`;

    const cloneFlyway = disposable(
      "SELECT COALESCE(MAX(version),'none') || '|' || COUNT(*) FILTER (WHERE success) || '|' || COUNT(*) FILTER (WHERE NOT success) FROM public.flyway_schema_history WHERE version IS NOT NULL;",
    );
    assert(cloneFlyway === "064|64|0", `Expected disposable DB at V064, got ${cloneFlyway}`);
    results.disposableFlyway = cloneFlyway;

    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const pubKitBefore = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      origin: "http://kitroom.commerceos.local:3125",
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    assert(pubKitBefore.status === 200, `Public Kitroom config failed: ${pubKitBefore.status}`);
    const origKitBrand = pubKitBefore.json.theme.settings.brandName;
    const origKitAccent = pubKitBefore.json.theme.settings.accentColor;

    await registerMerchantUser(apiOrigin, origin, multiOwnerEmail, password, "Theme Owner");
    await registerMerchantUser(apiOrigin, origin, catalogEmail, password, "Theme Catalog");
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN (${sqlLiteral(multiOwnerEmail)}, ${sqlLiteral(catalogEmail)});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(multiOwnerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(loomTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(multiOwnerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'CATALOG','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(catalogEmail)};`,
    );

    browser = await chromium.launch({ headless: true });
    const owner = await enrollAndLogin(browser, origin, multiOwnerEmail, password, /Kitroom/i);
    const { page, setAllowHttp } = owner;

    // 10B2-01..03: Load editor via sidebar link, verify published baseline matches API & no fake Publish/Preview buttons.
    await page.getByRole("link", { name: /^Theme$/i }).click();
    await page.getByRole("heading", { name: /theme editor/i }).waitFor();
    const brandInput = page.getByRole("textbox", { name: /brand name/i });
    assert(
      (await brandInput.inputValue()) === origKitBrand,
      `Expected loaded brand ${origKitBrand}, got ${await brandInput.inputValue()}`,
    );
    assert(
      (await page.getByRole("button", { name: /^publish$/i }).count()) === 0,
      "Must not render fake Publish button in 10B.2",
    );
    await auditAxeAndResponsive(page, "theme-editor-initial", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10b2-01-kitroom-initial.png"),
      fullPage: true,
    });
    results.screenshots.push("10b2-01-kitroom-initial.png");
    results.checks["10B2-01_03_load_and_no_fake_publish"] = "PASS";

    // 10B2-04..06: Unsafe yellow accent blocks save with feedback; backend rejects 422.
    const accentInput = page.locator("#theme-accent-color");
    await accentInput.fill("#FACC15");
    await page.getByText(/contrast fix required/i).waitFor();
    assert(
      await page.getByRole("button", { name: /save draft/i }).isDisabled(),
      "Save draft must be disabled for unsafe yellow accent",
    );
    await auditAxeAndResponsive(page, "theme-editor-contrast-fail", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10b2-02-contrast-error.png"),
      fullPage: true,
    });
    results.screenshots.push("10b2-02-contrast-error.png");

    setAllowHttp(true);
    const unsafeApi = await apiFetchInPage(page, "/merchant/storefront/theme/draft", kitTenant, {
      method: "PUT",
      extraHeaders: { "If-Match": '"0"' },
      body: {
        presetCode: "EDITORIAL_DEFAULT",
        settings: {
          brandName: "Unsafe Theme",
          accentColor: "#FACC15",
          onAccentColor: "#FFFFFF",
          fontPreset: "GEIST",
          layoutPreset: "EDITORIAL",
          navigation: [],
          footer: { tagline: "Invalid contrast", showPolicyLinks: true },
        },
      },
    });
    assert(unsafeApi.status === 422, `Expected 422 for unsafe contrast, got ${unsafeApi.status}`);
    setAllowHttp(false);
    results.checks["10B2-04_06_contrast_blocked_ui_and_api"] = "PASS";

    // 10B2-07..09: Valid draft edit updates preview, saves with If-Match: 0, persists across reload.
    await accentInput.fill("#1E3A8A");
    await brandInput.fill("Kitroom Draft Studio");
    await page.getByText(/required checks pass/i).waitFor();
    await page.getByRole("button", { name: /save draft/i }).click();
    await page.getByText(/theme draft saved/i).waitFor();
    await page.getByText(/draft rev 2/i).waitFor();
    await page.screenshot({
      path: path.join(evidenceDir, "10b2-03-kitroom-saved-draft.png"),
      fullPage: true,
    });
    results.screenshots.push("10b2-03-kitroom-saved-draft.png");

    await page.reload({ waitUntil: "networkidle" });
    const reselectKit = page.getByRole("button", { name: /Kitroom/i }).first();
    const themeHeading = page.getByRole("heading", { name: /theme editor/i });
    await Promise.race([
      reselectKit.waitFor({ timeout: 10000 }).catch(() => {}),
      themeHeading.waitFor({ timeout: 10000 }).catch(() => {}),
    ]);
    if (await reselectKit.isVisible().catch(() => false)) {
      await reselectKit.click();
    }
    if (!(await themeHeading.isVisible().catch(() => false))) {
      await page.getByRole("link", { name: /^Theme$/i }).click();
    }
    await themeHeading.waitFor();
    await page.getByText(/draft rev 2/i).waitFor();
    assert(
      (await page.getByRole("textbox", { name: /brand name/i }).inputValue()) ===
        "Kitroom Draft Studio",
      "Saved draft brand name must persist after reload",
    );
    results.checks["10B2-07_09_save_and_reload_persistence"] = "PASS";

    // 10B2-10: Discard restores saved draft values cleanly.
    await page.getByRole("textbox", { name: /brand name/i }).fill("Throwaway Change");
    await page.getByRole("button", { name: /discard changes/i }).click();
    const dlg = page.getByRole("dialog");
    await dlg.getByRole("button", { name: /discard changes/i }).click();
    assert(
      (await page.getByRole("textbox", { name: /brand name/i }).inputValue()) ===
        "Kitroom Draft Studio",
      "Discard must restore prior saved draft values",
    );
    results.checks["10B2-10_discard_dialog_reverts"] = "PASS";

    // 10B2-11: Concurrent stale If-Match save produces 412 conflict reload banner.
    await page.getByRole("textbox", { name: /brand name/i }).fill("Stale Tab Edit");
    const externalUpdate = await apiFetchInPage(
      page,
      "/merchant/storefront/theme/draft",
      kitTenant,
      {
        method: "PUT",
        extraHeaders: { "If-Match": '"1"' },
        body: {
          presetCode: "MINIMAL_GRID",
          settings: {
            brandName: "Kitroom Remote Winner",
            accentColor: "#0F4C5C",
            onAccentColor: "#FFFFFF",
            fontPreset: "INTER",
            layoutPreset: "COMPACT_GRID",
            navigation: [{ label: "Shop", href: "/products" }],
            footer: { tagline: "Winner draft", showPolicyLinks: true },
          },
        },
      },
    );
    assert(externalUpdate.status === 200, `External draft update failed: ${externalUpdate.status}`);
    setAllowHttp(true);
    await page.getByRole("button", { name: /save draft/i }).click();
    await page.getByText(/draft modified in another session/i).waitFor();
    setAllowHttp(false);
    await page.getByRole("button", { name: /reload latest draft/i }).click();
    await page.waitForFunction(() => {
      const input = document.querySelector("#theme-brand-name");
      return input && input.value === "Kitroom Remote Winner";
    });
    results.checks["10B2-11_stale_412_conflict_reload"] = "PASS";

    // 10B2-12: Public storefront config still serves unmodified PUBLISHED values.
    const pubKitAfter = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      origin: "http://kitroom.commerceos.local:3125",
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    assert(pubKitAfter.status === 200, `Public Kitroom after failed: ${pubKitAfter.status}`);
    assert(
      pubKitAfter.json.theme.settings.brandName === origKitBrand &&
        pubKitAfter.json.theme.settings.accentColor === origKitAccent,
      "Public storefront MUST NOT expose uncommitted draft theme values",
    );
    results.checks["10B2-12_public_storefront_isolated"] = "PASS";

    // 10B2-13: Workspace switch to Loomcraft clears Kitroom state and loads Loomcraft baseline.
    await page.getByRole("button", { name: /Kitroom.*switch workspace/i }).click();
    await page.getByRole("menuitemradio", { name: /Loomcraft/i }).click();
    await page.waitForFunction(() => {
      const input = document.querySelector("#theme-brand-name");
      return input && !input.value.includes("Kitroom");
    });
    await auditAxeAndResponsive(page, "theme-editor-loomcraft", results);
    await page.screenshot({
      path: path.join(evidenceDir, "10b2-04-loomcraft-switched.png"),
      fullPage: true,
    });
    results.screenshots.push("10b2-04-loomcraft-switched.png");
    results.checks["10B2-13_workspace_switch_isolation"] = "PASS";

    // Mobile screenshot at 390px
    await page.setViewportSize({ width: 390, height: 844 });
    await page.screenshot({
      path: path.join(evidenceDir, "10b2-05-mobile-390.png"),
      fullPage: true,
    });
    results.screenshots.push("10b2-05-mobile-390.png");
    await page.setViewportSize({ width: 1440, height: 900 });

    assert(owner.consoleErrors.length === 0, `Owner console errors: ${owner.consoleErrors}`);
    assert(owner.pageErrors.length === 0, `Owner page errors: ${owner.pageErrors}`);
    await owner.context.close();

    // 10B2-14: CATALOG user without THEME_PUBLISH denied in UI and API (403).
    const cat = await enrollAndLogin(browser, origin, catalogEmail, password, /Kitroom/i);
    await cat.page.goto(`${origin}/storefront/theme`, { waitUntil: "networkidle" });
    await cat.page.getByText(/permission required/i).waitFor();
    cat.setAllowHttp(true);
    const catApi = await apiFetchInPage(cat.page, "/merchant/storefront/theme", kitTenant, {
      method: "GET",
    });
    assert(catApi.status === 403, `Expected 403 for CATALOG user, got ${catApi.status}`);
    cat.setAllowHttp(false);
    assert(cat.consoleErrors.length === 0, `Catalog console errors: ${cat.consoleErrors}`);
    assert(cat.pageErrors.length === 0, `Catalog page errors: ${cat.pageErrors}`);
    await cat.context.close();
    results.checks["10B2-14_rbac_denied_ui_and_api"] = "PASS";

    const afterPersistent = snapshot();
    const afterFlyway = persistentFlywayState();
    assert(afterPersistent === beforePersistent, "Persistent PostgreSQL mutated during 10B.2!");
    assert(afterFlyway === "063|63|0", `Persistent Flyway drifted to ${afterFlyway}`);
    results.persistentFlywayAfter = afterFlyway;
    results.checks["10B2-15_16_persistent_db_preserved_v063"] = "PASS";

    results.marker = "LIVE_10B2_THEME_EDITOR_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10b2-results.json"),
      `${JSON.stringify(results, null, 2)}\n`,
      "utf8",
    );
    console.log("LIVE_10B2_THEME_EDITOR_OK");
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
