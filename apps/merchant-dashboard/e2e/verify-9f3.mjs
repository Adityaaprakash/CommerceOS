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
  configureTestRazorpayAndCaptureOrder,
  createVerifiedShopper,
  fulfilOrderViaMerchantApi,
  placeShopperOrder,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9f");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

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

function generateTotp(base32Secret, nowMs = Date.now()) {
  const counter = Math.floor(nowMs / 1000 / 30);
  const counterBuf = Buffer.alloc(8);
  counterBuf.writeBigUInt64BE(BigInt(counter));
  const hmac = crypto.createHmac("sha1", decodeBase32(base32Secret)).update(counterBuf).digest();
  const offset = hmac[hmac.length - 1] & 0x0f;
  const code =
    (((hmac[offset] & 0x7f) << 24) |
      ((hmac[offset + 1] & 0xff) << 16) |
      ((hmac[offset + 2] & 0xff) << 8) |
      (hmac[offset + 3] & 0xff)) %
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

function analyticsPersistentSnapshot() {
  return JSON.stringify({
    base: JSON.parse(snapshot()),
    analytics: JSON.parse(
      persistentSql(
        "SELECT json_build_object('commerceEvents',(SELECT count(*) FROM commerce_events),'dailyMetrics',(SELECT count(*) FROM daily_metrics),'watermarks',(SELECT count(*) FROM analytics_bucket_watermarks),'exportJobs',(SELECT count(*) FROM export_jobs))::text;",
      ),
    ),
  });
}

async function loginMerchantAndCaptureMfaSecret(browser, origin, email, password) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await context.newPage();
  const consoleErrors = [];
  const pageErrors = [];
  let allowHttpError = false;
  page.on("console", (msg) => {
    if (msg.type() === "error" && !allowHttpError) consoleErrors.push(msg.text());
  });
  page.on("pageerror", (err) => pageErrors.push(err.message));
  const setAllowHttpError = (v) => {
    allowHttpError = v;
  };

  await page.goto(`${origin}/auth/login`);
  await page.getByLabel("Work email").fill(email);
  await page.getByLabel("Password", { exact: true }).fill(password);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  await page
    .getByRole("button", { name: /start authenticator setup/i })
    .waitFor({ timeout: 15000 });
  await page.getByRole("button", { name: /start authenticator setup/i }).click();
  await page.getByRole("heading", { level: 1, name: /scan authenticator qr code/i }).waitFor();
  const secretInMemory = (await page.locator("code").textContent())?.trim() ?? "";
  assert(secretInMemory.length >= 16, "Missing TOTP setup key");
  await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
  await page.getByLabel(/6-digit verification code/i).fill(generateTotp(secretInMemory));
  await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
  await page.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
  await page.getByLabel(/i have saved these recovery codes/i).check();
  await page.getByRole("button", { name: /finish & open workspace/i }).click();
  await page.getByRole("heading", { name: /merchant workspace/i }).waitFor({ timeout: 15000 });
  return { context, page, consoleErrors, pageErrors, setAllowHttpError, mfaSecret: secretInMemory };
}

function expireMfaWindow(email) {
  disposable(
    `UPDATE merchant_sessions SET mfa_verified_at = now() - interval '20 minutes'
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${email}');
     UPDATE merchant_mfa_factors SET last_verified_step = GREATEST(0, last_verified_step - 5)
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${email}');`,
  );
}

async function runFiveTagAxe(page, label) {
  await page.evaluate(() => window.scrollTo(0, 0));
  const res = await new AxeBuilder({ page }).withTags(ALL_AXE_TAGS).analyze();
  assert(
    res.violations.length === 0,
    `Axe violations (${label}): ${JSON.stringify(
      res.violations.map((v) => ({
        id: v.id,
        impact: v.impact,
        tags: v.tags,
        count: v.nodes.length,
      })),
    )}`,
  );
  return { label, violations: res.violations.length };
}

async function checkResponsiveWidths(page, label, mobileScreenshotPath = null) {
  const overflowWidths = [];
  for (const width of widths) {
    await page.setViewportSize({ width, height: 900 });
    await page.waitForTimeout(140);
    const hasOverflow = await page.evaluate(
      () => document.documentElement.scrollWidth > window.innerWidth + 1,
    );
    if (hasOverflow) overflowWidths.push(`${label}@${width}`);
    if (width === 390 && mobileScreenshotPath) {
      await page.evaluate(() => window.scrollTo(0, 0));
      await page.screenshot({ path: mobileScreenshotPath, fullPage: true });
    }
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  assert(overflowWidths.length === 0, `Horizontal overflow detected: ${overflowWidths.join(", ")}`);
  return overflowWidths;
}

async function waitForExportsReady(expectedReady) {
  const deadline = Date.now() + 90_000;
  while (Date.now() < deadline) {
    const raw = disposable(
      `SELECT count(*) FILTER (WHERE status='READY') || '|' || count(*) FILTER (WHERE status IN ('PENDING','PROCESSING','RETRY_PENDING')) FROM export_jobs;`,
    );
    const [ready, active] = raw.split("|").map(Number);
    if (ready >= expectedReady && active === 0) {
      return;
    }
    await new Promise((r) => setTimeout(r, 1000));
  }
  throw new Error(
    `Timed out waiting for async export worker: ${disposable("SELECT json_agg(json_build_object('type',type,'status',status,'error',safe_error))::text FROM export_jobs;")}`,
  );
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9f3-${suffix}@commerceos.example`,
    finance: `fin-9f3-${suffix}@commerceos.example`,
    manager: `mgr-9f3-${suffix}@commerceos.example`,
    catalog: `cat-9f3-${suffix}@commerceos.example`,
    loomOwner: `loom-9f3-${suffix}@commerceos.example`,
  };

  let stack;
  let browser;
  const persistentBefore = analyticsPersistentSnapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableOrdersStack({
      withMinio: true,
      withRazorpay: true,
      withWorker: true,
      mutateDb: () => {
        disposable(
          `UPDATE public.tenant_settings SET cod_enabled = true;
           UPDATE public.products SET cod_allowed = true;
           UPDATE public.shipping_zones SET cod_rules = '{"enabled":true,"feePaise":4900,"allowCustomItems":true}'::jsonb;`,
        );
      },
    });
    const { origin, apiOrigin, config } = stack;
    const base64Secret = config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const kitShellMVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-MTSJ-M' LIMIT 1;`,
    );
    disposable(
      `UPDATE inventory_items SET on_hand = 30, quarantine = 0 WHERE variant_id = '${kitShellMVar}';`,
    );

    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Store Owner");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Ops");
    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Ops Manager");
    await registerMerchantUser(apiOrigin, origin, emails.catalog, password, "Catalog Editor");
    await registerMerchantUser(apiOrigin, origin, emails.loomOwner, password, "Loom Owner");

    disposable(
      `UPDATE merchant_users SET verified_at = now()
       WHERE normalized_email IN ('${emails.owner}','${emails.finance}','${emails.manager}','${emails.catalog}','${emails.loomOwner}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),
         CASE normalized_email WHEN '${emails.loomOwner}' THEN '${loomTenant}'::uuid ELSE '${kitTenant}'::uuid END,
         id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.loomOwner}' THEN 'OWNER'
           WHEN '${emails.finance}' THEN 'FINANCE'
           WHEN '${emails.manager}' THEN 'MANAGER'
           ELSE 'CATALOG'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users
       WHERE normalized_email IN ('${emails.owner}','${emails.finance}','${emails.manager}','${emails.catalog}','${emails.loomOwner}');`,
    );

    const shopper = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Priya Export ${suffix}`,
      email: `priya.9f3.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });

    // Generate real prepaid order + dispatch invoice + partial refund so SALES, INVENTORY, TAX exports have rich real rows!
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password);
    const ord = await placeShopperOrder(
      shopper,
      [{ variantId: kitShellMVar, quantity: 1 }],
      "PREPAID",
    );
    await configureTestRazorpayAndCaptureOrder({
      ownerPage: own.page,
      tenantId: kitTenant,
      shopper,
      orderId: ord.orderId,
      mockRazorpay: stack.mockRazorpay,
      configureConnection: true,
    });
    const orderItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ord.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ord.orderId,
      items: [{ orderItemId, quantity: 1 }],
      action: "deliver",
    });
    const refRes = await apiFetchInPage(
      own.page,
      `/merchant/orders/${ord.orderId}/refunds`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `ref-9f3-${suffix}` },
        body: {
          refundChannel: "GATEWAY",
          amountPaise: 50000,
          reasonCode: "SERVICE_ADJUSTMENT",
          reason: "Partial refund for TAX credit-note export check",
        },
      },
    );
    assert(refRes.status === 200, `Refund failed: ${refRes.text}`);
    await own.context.close();

    // FINANCE user: expire MFA -> direct API 403 MFA_STEP_UP_REQUIRED -> UI SALES request opens TOTP step-up -> succeeds!
    const fin = await loginMerchantAndCaptureMfaSecret(browser, origin, emails.finance, password);
    const finSecret = fin.mfaSecret;

    await fin.page.goto(`${origin}/exports`);
    await fin.page.getByRole("heading", { level: 1, name: "Exports" }).waitFor({ timeout: 15000 });
    await fin.page.getByText("No exports requested yet").waitFor({ timeout: 10000 });
    const axeEmpty = await runFiveTagAxe(fin.page, "exports-empty-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9f3-export-workspace.png"),
      fullPage: true,
    });

    // Test expired MFA blocks direct API POST & triggers UI TOTP modal!
    expireMfaWindow(emails.finance);
    fin.setAllowHttpError(true);
    const probe = await apiFetchInPage(fin.page, "/merchant/exports", kitTenant, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `mfa-probe-${suffix}` },
      body: { type: "INVENTORY", timezone: "Asia/Kolkata" },
    });
    fin.setAllowHttpError(false);
    assert(
      probe.status === 403 && JSON.parse(probe.text).code === "MFA_STEP_UP_REQUIRED",
      `Expected 403 MFA_STEP_UP_REQUIRED on export POST, got ${probe.status} ${probe.text}`,
    );

    // Open New export dialog, capture screenshot, verify cancelled MFA creates zero jobs
    await fin.page.getByRole("button", { name: "New export" }).first().click();
    const reqDlg = fin.page.getByRole("dialog", { name: "Request CSV export" });
    await reqDlg.waitFor({ timeout: 10000 });
    const axeDialog = await runFiveTagAxe(fin.page, "export-request-dialog-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9f3-export-request.png"),
      fullPage: false,
    });

    fin.setAllowHttpError(true);
    await reqDlg.getByRole("button", { name: "Queue export" }).click();
    const mfaDlg1 = fin.page.getByRole("dialog", { name: /Verify your identity/i });
    await mfaDlg1.waitFor({ timeout: 10000 });
    await mfaDlg1.getByRole("button", { name: "Cancel", exact: true }).click();
    await reqDlg.getByText(/cancelled — no export job was created/i).waitFor({ timeout: 10000 });
    assert(
      Number(disposable("SELECT count(*) FROM export_jobs;")) === 0,
      "Cancelled MFA must create zero export jobs!",
    );

    // Now complete real TOTP challenge -> SALES job queued (202)!
    await reqDlg.getByRole("button", { name: "Queue export" }).click();
    const mfaDlg2 = fin.page.getByRole("dialog", { name: /Verify your identity/i });
    await mfaDlg2.waitFor({ timeout: 10000 });
    await mfaDlg2.getByLabel(/6-digit authenticator code/i).fill(generateTotp(finSecret));
    await mfaDlg2.getByRole("button", { name: /Verify & continue/i }).click();
    fin.setAllowHttpError(false);
    await reqDlg.waitFor({ state: "hidden", timeout: 15000 });
    await fin.page.getByText("Export job queued").waitFor({ timeout: 15000 });
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9f3-export-processing.png"),
      fullPage: true,
    });

    // Queue INVENTORY (no date range) and TAX (fresh MFA window active!)
    const invCreate = await apiFetchInPage(fin.page, "/merchant/exports", kitTenant, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `exp-inv-${suffix}` },
      body: { type: "INVENTORY", timezone: "Asia/Kolkata" },
    });
    assert(
      invCreate.status === 202,
      `INVENTORY export failed: ${invCreate.status} ${invCreate.text}`,
    );
    const todayIso = new Date(Date.now() + 330 * 60 * 1000).toISOString().slice(0, 10);
    const taxCreate = await apiFetchInPage(fin.page, "/merchant/exports", kitTenant, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `exp-tax-${suffix}` },
      body: {
        type: "TAX",
        startDate: todayIso,
        endDate: todayIso,
        timezone: "Asia/Kolkata",
      },
    });
    assert(taxCreate.status === 202, `TAX export failed: ${taxCreate.status} ${taxCreate.text}`);

    // Wait for REAL headless worker JVM to generate all 3 formula-safe CSVs in private MinIO!
    await waitForExportsReady(3);
    await fin.page.getByRole("button", { name: "Refresh" }).click();
    await fin.page.getByText("Ready").first().waitFor({ timeout: 15000 });
    await fin.page.waitForTimeout(500);
    assert(
      (await fin.page.getByText("Auto-refresh active").count()) === 0,
      "Polling banner should stop once all jobs are READY!",
    );

    const axeReady = await runFiveTagAxe(fin.page, "exports-ready-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9f3-export-ready.png"),
      fullPage: true,
    });
    await checkResponsiveWidths(
      fin.page,
      "exports-9f3",
      path.join(evidenceDir, "9f3-export-mobile.png"),
    );

    // Backend artifact validation strictly via test harness (NOT end-user UI download — reserved for 9F.4!)
    const jobIdsRaw = disposable(
      `SELECT json_agg(json_build_object('id',id,'type',type,'rows',row_count))::text FROM export_jobs WHERE tenant_id='${kitTenant}';`,
    );
    const jobsList = JSON.parse(jobIdsRaw);
    const columnCounts = {};
    let privateAnonBlocked = false;
    let taxHasNegativeCreditNote = false;
    for (const j of jobsList) {
      const dlRes = await apiFetchInPage(fin.page, `/merchant/exports/${j.id}/download`, kitTenant);
      assert(dlRes.status === 200, `Test artifact fetch failed for ${j.type}: ${dlRes.text}`);
      const dlJson = JSON.parse(dlRes.text);
      if (j.type === "SALES") {
        const bareUrl = dlJson.downloadUrl.split("?")[0];
        const anonRes = await fetch(bareUrl);
        privateAnonBlocked = anonRes.status === 403;
      }
      const csvRes = await fetch(dlJson.downloadUrl);
      assert(csvRes.status === 200, `Signed artifact fetch failed for ${j.type}`);
      const csvText = await csvRes.text();
      const lines = csvText.trim().split(/\r?\n/);
      columnCounts[j.type] = lines[0].split(",").length;
      if (j.type === "TAX") {
        taxHasNegativeCreditNote = lines.some((l) => l.includes("CREDIT_NOTE") && l.includes("-"));
      }
    }
    assert(
      columnCounts.SALES === 38 && columnCounts.INVENTORY === 18 && columnCounts.TAX === 36,
      `Unexpected CSV column counts: ${JSON.stringify(columnCounts)}`,
    );
    assert(privateAnonBlocked, "Private export MinIO bucket must reject anonymous GET (403)!");
    assert(taxHasNegativeCreditNote, "TAX CSV must preserve signed negative credit note values!");

    const storageLen = await fin.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Expected empty Web Storage, got ${storageLen}`);
    assert(
      fin.consoleErrors.length === 0 && fin.pageErrors.length === 0,
      `Finance console/page errors: ${fin.consoleErrors.join("; ")} / ${fin.pageErrors.join("; ")}`,
    );
    await fin.context.close();

    // RBAC checks (MANAGER without FINANCE_EXPORT, CATALOG) & Loomcraft cross-tenant 404/403
    const rbacStatuses = {};
    for (const role of ["manager", "catalog"]) {
      const ctx = await loginMerchantBrowser(browser, origin, emails[role], password);
      await ctx.page.goto(`${origin}/exports`);
      await ctx.page.getByText("Permission required").waitFor({ timeout: 15000 });
      ctx.setAllowHttpError(true);
      rbacStatuses[role] = (await apiFetchInPage(ctx.page, "/merchant/exports", kitTenant)).status;
      ctx.setAllowHttpError(false);
      await ctx.context.close();
      assert(rbacStatuses[role] === 403, `Expected ${role} 403, got ${rbacStatuses[role]}`);
    }

    const loom = await loginMerchantBrowser(browser, origin, emails.loomOwner, password);
    loom.setAllowHttpError(true);
    const crossJobStatus = (
      await apiFetchInPage(loom.page, `/merchant/exports/${jobsList[0].id}`, loomTenant)
    ).status;
    const crossTenantHeaderStatus = (
      await apiFetchInPage(loom.page, "/merchant/exports", kitTenant)
    ).status;
    loom.setAllowHttpError(false);
    await loom.context.close();
    assert(crossJobStatus === 404, `Expected cross-tenant export 404, got ${crossJobStatus}`);
    assert(
      crossTenantHeaderStatus === 403,
      `Expected X-Tenant-Id IDOR 403, got ${crossTenantHeaderStatus}`,
    );

    const persistentAfter = analyticsPersistentSnapshot();
    assert(
      persistentBefore === persistentAfter,
      "Persistent Compose PostgreSQL mutated during 9F.3 acceptance!",
    );

    const summary = {
      marker: "LIVE_9F3_ASYNC_EXPORT_JOBS_OK",
      jobsCount: jobsList.length,
      columnCounts,
      privateAnonBlocked,
      taxHasNegativeCreditNote,
      rbacStatuses,
      crossJobStatus,
      crossTenantHeaderStatus,
      axeChecks: [axeEmpty, axeDialog, axeReady],
      widthsChecked: widths,
      webStorageLength: storageLen,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9f3-exports-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9F3_ASYNC_EXPORT_JOBS_OK");
    console.log(JSON.stringify(summary, null, 2));
  } finally {
    if (browser) await browser.close();
    if (stack?.server) await new Promise((resolve) => stack.server.close(resolve));
    if (stack?.mockRazorpay) await stack.mockRazorpay.close();
    if (stack?.worker) stack.worker.kill();
    if (stack?.backend) stack.backend.kill();
    if (stack?.containers) disposeContainers(stack.containers);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    console.error(error);
    process.exit(1);
  });
}
