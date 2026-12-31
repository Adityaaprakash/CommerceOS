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
const evidenceDir = path.join(root, "docs/evidence/phase-10c");
const VIEWPORTS = [320, 360, 390, 768, 1024, 1280, 1440, 1920];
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
    beforeFlyway === "064|64|0",
    `Expected persistent DB at V064 (064|64|0), got ${beforeFlyway}`,
  );

  const stack = await bootDisposableOrdersStack({
    withWorker: false,
    extraEnv: {
      COMMERCEOS_FLYWAY_ENABLED: "true",
      COMMERCEOS_AUTH_MERCHANT_ORIGINS: `http://localhost:${spaPort}`,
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
    const suffix = crypto.randomBytes(3).toString("hex");
    const password = `DomUi#${suffix}2026`;
    const ownerEmail = `domui-owner-${suffix}@commerceos.example`;
    const managerEmail = `domui-mgr-${suffix}@commerceos.example`;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const kitCustomHost = `shop.kitroom-ui-${suffix}.example`;
    const kitPendingHost = `pending.kitroom-ui-${suffix}.example`;
    const kitCustomId = crypto.randomUUID();
    const kitPendingId = crypto.randomUUID();

    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Domains UI Owner");
    await registerMerchantUser(apiOrigin, origin, managerEmail, password, "Domains UI Manager");
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN (${sqlLiteral(ownerEmail)}, ${sqlLiteral(managerEmail)});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(loomTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(managerEmail)};
       UPDATE public.tenant_domains SET primary_flag = false WHERE tenant_id = ${sqlLiteral(kitTenant)}::uuid AND domain_type = 'SUBDOMAIN';
       INSERT INTO public.tenant_domains(id,tenant_id,normalized_host,domain_type,challenge_hash,challenge_generation,status,verified_at,tls_status,primary_flag,routing_enabled,version,verification_attempts,created_at,updated_at) VALUES
       (${sqlLiteral(kitCustomId)}::uuid,${sqlLiteral(kitTenant)}::uuid,${sqlLiteral(kitCustomHost)},'CUSTOM',NULL,1,'VERIFIED',now(),'ACTIVE',true,true,3,1,now(),now()),
       (${sqlLiteral(kitPendingId)}::uuid,${sqlLiteral(kitTenant)}::uuid,${sqlLiteral(kitPendingHost)},'CUSTOM','${"b".repeat(64)}',1,'PENDING',NULL,'PENDING',false,false,1,1,now(),now());`,
    );

    browser = await chromium.launch({ headless: true });

    // 1. OWNER visits /domains -> sees permanent subdomain, connected + pending custom domains, Phase 10E gate, ADR-012 boundary.
    const { context: ownerCtx, page } = await enrollAndLogin(
      browser,
      origin,
      ownerEmail,
      password,
      /Kitroom/i,
    );
    await page.getByRole("link", { name: /^Domains$/i }).click();
    await page.getByRole("heading", { level: 1, name: /^Domains$/i }).waitFor({ timeout: 15000 });
    await page.getByText("kitroom.commerceos.local").first().waitFor();
    await page.getByText(kitCustomHost).first().waitFor();
    await page.getByText(kitPendingHost).first().waitFor();
    const blockedCount = await page.getByText(/BLOCKED_BY_PENDING_PHASE_10E/).count();
    assert(blockedCount >= 1, "Missing Phase 10E entitlement banner");
    assert(
      (await page.locator('input[type="file"]').count()) === 0,
      "ADR-012 recovery card must not accept ID document uploads",
    );
    const storageCounts = await page.evaluate(() => ({
      local: window.localStorage.length,
      session: window.sessionStorage.length,
    }));
    assert(
      storageCounts.local === 0 && storageCounts.session === 0,
      `Unexpected browser storage writes on /domains: ${JSON.stringify(storageCounts)}`,
    );
    results.checks["owner_domains_rendered_with_honest_boundaries"] = "PASS";

    // 2. Axe audit + desktop screenshot.
    results.axe.desktop = await runAxe(page, "domains-desktop-1440");
    const desktopShot = path.join(evidenceDir, "10c5-domains-desktop-1440.png");
    await page.screenshot({ path: desktopShot, fullPage: true });
    results.screenshots.push("docs/evidence/phase-10c/10c5-domains-desktop-1440.png");

    // 3. Responsive sweep across 8 viewports.
    for (const width of VIEWPORTS) {
      await page.setViewportSize({ width, height: 900 });
      const overflow = await page.evaluate(
        () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
      );
      results.viewports[String(width)] = { overflowPx: overflow };
      assert(overflow <= 1, `Horizontal overflow at ${width}px: ${overflow}px`);
    }
    await page.setViewportSize({ width: 390, height: 844 });
    results.axe.mobile = await runAxe(page, "domains-mobile-390");
    const mobileShot = path.join(evidenceDir, "10c5-domains-mobile-390.png");
    await page.screenshot({ path: mobileShot, fullPage: true });
    results.screenshots.push("docs/evidence/phase-10c/10c5-domains-mobile-390.png");
    await page.setViewportSize({ width: 1440, height: 900 });
    results.checks["responsive_8_viewports_zero_overflow"] = "PASS";

    // 4. Real UI disconnect flow works even while Phase 10E blocks registration!
    const customCard = page.locator("li", { hasText: kitCustomHost });
    await customCard.getByRole("button", { name: /^Disconnect$/i }).click();
    await page.getByLabel(/Reason \(optional\)/i).fill("UI live disconnect verification");
    const dlgShot = path.join(evidenceDir, "10c5-domains-disconnect-dialog.png");
    await page.screenshot({ path: dlgShot });
    results.screenshots.push("docs/evidence/phase-10c/10c5-domains-disconnect-dialog.png");
    await page.getByRole("button", { name: /^Disconnect domain$/i }).click();
    await page
      .getByText(/Primary storefront host restored to kitroom\.commerceos\.local/i)
      .waitFor({ timeout: 15000 });
    results.checks["ui_disconnect_restores_primary_under_10e_gate"] = "PASS";

    // 5. Workspace switch clears Kitroom custom domains and shows Loomcraft's permanent subdomain only.
    await page.getByRole("button", { name: /Kitroom.*switch workspace/i }).click();
    await page.getByRole("menuitemradio", { name: /Loomcraft/i }).click();
    await page.getByText("loomcraft.commerceos.local").first().waitFor({ timeout: 15000 });
    assert(
      (await page.getByText(kitPendingHost).count()) === 0,
      "Kitroom pending custom domain leaked after workspace switch",
    );
    results.checks["workspace_switch_clears_domain_state"] = "PASS";
    await ownerCtx.close();

    // 6. Non-OWNER MANAGER denied /domains.
    const { context: mgrCtx, page: mgrPage } = await enrollAndLogin(
      browser,
      origin,
      managerEmail,
      password,
      /Kitroom/i,
    );
    await mgrPage.goto(`${origin}/domains`);
    await mgrPage.getByText(/permission required/i).waitFor({ timeout: 15000 });
    results.checks["manager_denied_domains_route"] = "PASS";
    await mgrCtx.close();

    // 7. Persistent DB untouched.
    const afterFlyway = persistentFlywayState();
    const afterPersistent = snapshot();
    assert(afterFlyway === "064|64|0", `Persistent DB mutated: ${afterFlyway}`);
    assert(
      JSON.stringify(beforePersistent) === JSON.stringify(afterPersistent),
      "Persistent DB snapshot changed during 10C.5 live check",
    );
    results.persistentFlywayAfter = afterFlyway;
    results.marker = "LIVE_10C5_MERCHANT_DOMAIN_MANAGEMENT_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10c5-results.json"),
      JSON.stringify(results, null, 2) + "\n",
    );
    console.log("LIVE_10C5_MERCHANT_DOMAIN_MANAGEMENT_OK");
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
