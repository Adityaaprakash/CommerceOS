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

function parseRfc4180Csv(text) {
  const rows = [];
  let row = [];
  let cell = "";
  let inQuotes = false;
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (inQuotes) {
      if (ch === '"') {
        if (text[i + 1] === '"') {
          cell += '"';
          i += 1;
        } else {
          inQuotes = false;
        }
      } else {
        cell += ch;
      }
    } else if (ch === '"') {
      inQuotes = true;
    } else if (ch === ",") {
      row.push(cell);
      cell = "";
    } else if (ch === "\r") {
      if (text[i + 1] === "\n") i += 1;
      row.push(cell);
      rows.push(row);
      row = [];
      cell = "";
    } else if (ch === "\n") {
      row.push(cell);
      rows.push(row);
      row = [];
      cell = "";
    } else {
      cell += ch;
    }
  }
  if (cell.length > 0 || row.length > 0) {
    row.push(cell);
    rows.push(row);
  }
  assert(!inQuotes, "Malformed RFC 4180 CSV: unclosed quote");
  return rows;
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
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    acceptDownloads: true,
  });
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
    if (ready >= expectedReady && active === 0) return;
    await new Promise((r) => setTimeout(r, 1000));
  }
  throw new Error(
    `Timed out waiting for async export worker: ${disposable("SELECT json_agg(json_build_object('type',type,'status',status,'error',safe_error))::text FROM export_jobs;")}`,
  );
}

async function readDownloadedCsv(download) {
  const tmpPath = await download.path();
  assert(tmpPath, "Browser download path missing");
  const text = fs.readFileSync(tmpPath, "utf8");
  return { suggestedFilename: download.suggestedFilename(), text, rows: parseRfc4180Csv(text) };
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9f4-${suffix}@commerceos.example`,
    finance: `fin-9f4-${suffix}@commerceos.example`,
    mgrExtra: `mgx-9f4-${suffix}@commerceos.example`,
    manager: `mgr-9f4-${suffix}@commerceos.example`,
    catalog: `cat-9f4-${suffix}@commerceos.example`,
    fulfilment: `ful-9f4-${suffix}@commerceos.example`,
    revoked: `rev-9f4-${suffix}@commerceos.example`,
    loomOwner: `loom-9f4-${suffix}@commerceos.example`,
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
    // Inject synthetic malicious formula text into disposable product title & location name
    disposable(
      `UPDATE inventory_items SET on_hand = 30, quarantine = 0 WHERE variant_id = '${kitShellMVar}';
       UPDATE products SET title = '=HYPERLINK("https://evil.example","Click"), Match Shell'
         WHERE id = (SELECT product_id FROM product_variants WHERE id = '${kitShellMVar}');
       UPDATE stock_locations SET name = '@SUM(1+1)+Warehouse' WHERE tenant_id = '${kitTenant}';`,
    );

    for (const [key, email] of Object.entries(emails)) {
      await registerMerchantUser(apiOrigin, origin, email, password, `User ${key}`);
    }

    disposable(
      `UPDATE merchant_users SET verified_at = now()
       WHERE normalized_email IN (${Object.values(emails)
         .map((e) => `'${e}'`)
         .join(",")});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),
         CASE normalized_email WHEN '${emails.loomOwner}' THEN '${loomTenant}'::uuid ELSE '${kitTenant}'::uuid END,
         id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.loomOwner}' THEN 'OWNER'
           WHEN '${emails.finance}' THEN 'FINANCE'
           WHEN '${emails.mgrExtra}' THEN 'MANAGER'
           WHEN '${emails.manager}' THEN 'MANAGER'
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           WHEN '${emails.revoked}' THEN 'FINANCE'
           ELSE 'CATALOG'
         END,
         CASE normalized_email WHEN '${emails.mgrExtra}' THEN ARRAY['FINANCE_EXPORT']::text[] ELSE '{}'::text[] END,
         'ACTIVE',
         1,now(),now()
       FROM merchant_users
       WHERE normalized_email IN (${Object.values(emails)
         .map((e) => `'${e}'`)
         .join(",")});`,
    );

    const shopper = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Priya Download ${suffix}`,
      email: `priya.9f4.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });

    // Create real prepaid order + dispatch invoice + partial refund (for TAX credit note!)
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
        extraHeaders: { "Idempotency-Key": `ref-9f4-${suffix}` },
        body: {
          refundChannel: "GATEWAY",
          amountPaise: 50000,
          reasonCode: "SERVICE_ADJUSTMENT",
          reason: "Partial refund for TAX credit note CSV download verification",
        },
      },
    );
    assert(refRes.status === 200, `Refund failed: ${refRes.text}`);

    // Queue all 3 export categories via OWNER (fresh MFA window active)
    const todayIso = new Date(Date.now() + 330 * 60 * 1000).toISOString().slice(0, 10);
    const salesJob = JSON.parse(
      (
        await apiFetchInPage(own.page, "/merchant/exports", kitTenant, {
          method: "POST",
          extraHeaders: { "Idempotency-Key": `dl-sales-${suffix}` },
          body: { type: "SALES", startDate: todayIso, endDate: todayIso, timezone: "Asia/Kolkata" },
        })
      ).text,
    );
    const invJob = JSON.parse(
      (
        await apiFetchInPage(own.page, "/merchant/exports", kitTenant, {
          method: "POST",
          extraHeaders: { "Idempotency-Key": `dl-inv-${suffix}` },
          body: { type: "INVENTORY", timezone: "Asia/Kolkata" },
        })
      ).text,
    );
    const taxJob = JSON.parse(
      (
        await apiFetchInPage(own.page, "/merchant/exports", kitTenant, {
          method: "POST",
          extraHeaders: { "Idempotency-Key": `dl-tax-${suffix}` },
          body: { type: "TAX", startDate: todayIso, endDate: todayIso, timezone: "Asia/Kolkata" },
        })
      ).text,
    );
    await waitForExportsReady(3);

    // Confirm OWNER can authorize download directly (200 + Cache-Control: no-store)
    const ownerDl = await apiFetchInPage(
      own.page,
      `/merchant/exports/${salesJob.id}/download`,
      kitTenant,
    );
    assert(ownerDl.status === 200, `OWNER download expected 200, got ${ownerDl.status}`);
    const ownerDlMeta = JSON.parse(ownerDl.text);
    const bareMinioUrl = ownerDlMeta.downloadUrl.split("?")[0];
    const anonStatus = (await fetch(bareMinioUrl)).status;
    assert(anonStatus === 403, `Expected anonymous MinIO GET 403, got ${anonStatus}`);
    const signedHead = await fetch(ownerDlMeta.downloadUrl);
    assert(
      signedHead.status === 200 &&
        (signedHead.headers.get("content-disposition") ?? "").startsWith("attachment;"),
      "Expected signed GET 200 with attachment Content-Disposition",
    );
    const signedTtlSec = Math.round(
      (Date.parse(ownerDlMeta.downloadUrlExpiresAt) - Date.now()) / 1000,
    );
    assert(
      Date.parse(ownerDlMeta.downloadUrlExpiresAt) <= Date.parse(ownerDlMeta.artifactExpiresAt),
      "Signed URL expiry must never exceed artifact expiry!",
    );
    await own.context.close();

    // FINANCE browser flow: expire MFA -> direct API 403 -> cancel MFA -> real TOTP -> download SALES, INVENTORY, TAX via UI!
    const fin = await loginMerchantAndCaptureMfaSecret(browser, origin, emails.finance, password);
    const finSecret = fin.mfaSecret;
    await fin.page.goto(`${origin}/exports`);
    await fin.page.getByRole("heading", { level: 1, name: "Exports" }).waitFor({ timeout: 15000 });
    await fin.page
      .getByRole("button", { name: /^Download CSV/i })
      .first()
      .waitFor({ timeout: 15000 });
    const axeReady = await runFiveTagAxe(fin.page, "exports-ready-download-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9f4-export-ready-download.png"),
      fullPage: true,
    });

    // Expire MFA window -> direct API download blocked with 403 MFA_STEP_UP_REQUIRED
    expireMfaWindow(emails.finance);
    fin.setAllowHttpError(true);
    const expiredMfaRes = await apiFetchInPage(
      fin.page,
      `/merchant/exports/${salesJob.id}/download`,
      kitTenant,
    );
    fin.setAllowHttpError(false);
    assert(
      expiredMfaRes.status === 403 &&
        JSON.parse(expiredMfaRes.text).code === "MFA_STEP_UP_REQUIRED",
      `Expected 403 MFA_STEP_UP_REQUIRED on download, got ${expiredMfaRes.status} ${expiredMfaRes.text}`,
    );

    // Click Download CSV for TAX -> MFA opens -> capture screenshot (NO secret/code!) -> Cancel -> zero download!
    fin.setAllowHttpError(true);
    let unexpectedDownload = false;
    const onUnexpected = () => {
      unexpectedDownload = true;
    };
    fin.page.on("download", onUnexpected);
    await fin.page
      .getByRole("button", {
        name: new RegExp(`Download CSV for Tax export ${taxJob.id.slice(0, 8)}`, "i"),
      })
      .click();
    const mfaCancelDlg = fin.page.getByRole("dialog", { name: /Verify your identity/i });
    await mfaCancelDlg.waitFor({ timeout: 10000 });
    const axeMfa = await runFiveTagAxe(fin.page, "export-download-mfa-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9f4-download-mfa-challenge.png"),
      fullPage: false,
    });
    await mfaCancelDlg.getByRole("button", { name: "Cancel", exact: true }).click();
    await fin.page.getByText(/Identity verification cancelled/i).waitFor({ timeout: 10000 });
    assert(!unexpectedDownload, "Cancelled MFA must NEVER initiate a download!");
    fin.page.off("download", onUnexpected);

    // Real TOTP step-up -> downloads TAX CSV via UI row button!
    const taxDlPromise = fin.page.waitForEvent("download", { timeout: 15000 });
    await fin.page
      .getByRole("button", {
        name: new RegExp(`Download CSV for Tax export ${taxJob.id.slice(0, 8)}`, "i"),
      })
      .click();
    const mfaDlg2 = fin.page.getByRole("dialog", { name: /Verify your identity/i });
    await mfaDlg2.waitFor({ timeout: 10000 });
    await mfaDlg2.getByLabel(/6-digit authenticator code/i).fill(generateTotp(finSecret));
    await mfaDlg2.getByRole("button", { name: /Verify & continue/i }).click();
    fin.setAllowHttpError(false);
    const taxCsv = await readDownloadedCsv(await taxDlPromise);
    await fin.page.getByText("Download initiated", { exact: true }).waitFor({ timeout: 10000 });

    // Fresh MFA window reused automatically for INVENTORY (row button) & SALES (detail dialog!)
    const invDlPromise = fin.page.waitForEvent("download", { timeout: 15000 });
    await fin.page
      .getByRole("button", {
        name: new RegExp(`Download CSV for Inventory export ${invJob.id.slice(0, 8)}`, "i"),
      })
      .click();
    const invCsv = await readDownloadedCsv(await invDlPromise);

    // Open SALES detail dialog, inspect expiry metadata & screenshot, then download inside dialog
    await fin.page
      .getByRole("button", {
        name: new RegExp(`Details for Sales export ${salesJob.id.slice(0, 8)}`, "i"),
      })
      .click();
    const detailDlg = fin.page.getByRole("dialog", {
      name: new RegExp(`Export job ${salesJob.id.slice(0, 8)}`, "i"),
    });
    await detailDlg
      .getByText(/Artifact ready for authorized download/i)
      .waitFor({ timeout: 10000 });
    const axeDetail = await runFiveTagAxe(fin.page, "export-detail-expiry-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9f4-export-detail-expiry.png"),
      fullPage: false,
    });
    const salesDlPromise = fin.page.waitForEvent("download", { timeout: 15000 });
    await detailDlg.getByRole("button", { name: /Download CSV/i }).click();
    const salesCsv = await readDownloadedCsv(await salesDlPromise);
    await detailDlg.getByRole("button", { name: "Close", exact: true }).first().click();

    // Assert RFC 4180 headers, column counts, formula-injection neutralization, & negative credit note values
    const columnCounts = {
      SALES: salesCsv.rows[0].length,
      INVENTORY: invCsv.rows[0].length,
      TAX: taxCsv.rows[0].length,
    };
    assert(
      columnCounts.SALES === 38 && columnCounts.INVENTORY === 18 && columnCounts.TAX === 36,
      `Unexpected RFC 4180 CSV column counts: ${JSON.stringify(columnCounts)}`,
    );

    const invHeader = invCsv.rows[0];
    const prodTitleIdx = invHeader.indexOf("product_title");
    const locNameIdx = invHeader.indexOf("location_name");
    const neutralizedProduct = invCsv.rows
      .slice(1)
      .some((r) => (r[prodTitleIdx] ?? "").startsWith("'=HYPERLINK("));
    const neutralizedLocation = invCsv.rows
      .slice(1)
      .some((r) => (r[locNameIdx] ?? "").startsWith("'@SUM("));
    assert(neutralizedProduct, "Product title formula injection was NOT neutralized!");
    assert(neutralizedLocation, "Stock location formula injection was NOT neutralized!");

    const taxHeader = taxCsv.rows[0];
    const docTypeIdx = taxHeader.indexOf("document_type");
    const signedTotalPaiseIdx = taxHeader.indexOf("signed_total_paise");
    const taxNegativeCreditNote = taxCsv.rows
      .slice(1)
      .some((r) => r[docTypeIdx] === "CREDIT_NOTE" && Number(r[signedTotalPaiseIdx] ?? "0") < 0);
    assert(
      taxNegativeCreditNote,
      "TAX CSV must preserve un-prefixed signed negative numeric CREDIT_NOTE values!",
    );

    // Confirm zero signed URLs or secrets persisted in Web Storage or visible DOM
    const storageLen = await fin.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Expected empty Web Storage, got ${storageLen}`);
    assert(
      !(await fin.page.evaluate(() => document.body.innerText)).includes("X-Amz-Signature"),
      "Signed URL leaked into visible DOM!",
    );

    // Responsive check at 390px + 8 widths on ready exports page
    await checkResponsiveWidths(
      fin.page,
      "exports-9f4",
      path.join(evidenceDir, "9f4-export-mobile.png"),
    );

    // Force-expire SALES job via disposable DB clock skew -> verify UI hides Download button & API returns 409 + audit!
    disposable(
      `UPDATE export_jobs SET expires_at = now() - interval '2 minutes' WHERE id = '${salesJob.id}';`,
    );
    await fin.page.getByRole("button", { name: "Refresh" }).click();
    await fin.page.getByText("Expired (no download)").first().waitFor({ timeout: 10000 });
    assert(
      (await fin.page
        .getByRole("button", {
          name: new RegExp(`Download CSV for Sales export ${salesJob.id.slice(0, 8)}`, "i"),
        })
        .count()) === 0,
      "Expired export must NOT render a Download CSV button!",
    );
    const axeExpired = await runFiveTagAxe(fin.page, "export-expired-1440");
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9f4-export-expired.png"),
      fullPage: true,
    });

    fin.setAllowHttpError(true);
    const expiredApiRes = await apiFetchInPage(
      fin.page,
      `/merchant/exports/${salesJob.id}/download`,
      kitTenant,
    );
    // Simulate missing/cleaned artifact on INVENTORY
    disposable(
      `UPDATE export_jobs SET status = 'EXPIRED', object_key = NULL, artifact_cleanup_status = 'CLEANED', artifact_cleaned_at = now() WHERE id = '${invJob.id}';`,
    );
    const cleanedApiRes = await apiFetchInPage(
      fin.page,
      `/merchant/exports/${invJob.id}/download`,
      kitTenant,
    );
    fin.setAllowHttpError(false);
    assert(
      expiredApiRes.status === 409,
      `Expired download expected 409, got ${expiredApiRes.status}`,
    );
    assert(
      cleanedApiRes.status === 409,
      `Cleaned download expected 409, got ${cleanedApiRes.status}`,
    );

    assert(
      fin.consoleErrors.length === 0 && fin.pageErrors.length === 0,
      `Finance console/page errors: ${fin.consoleErrors.join("; ")} / ${fin.pageErrors.join("; ")}`,
    );
    await fin.context.close();

    // Verify audit logs emitted cleanly WITHOUT downloadUrl / signature / CSV content
    const auditRaw = disposable(
      `SELECT json_agg(json_build_object('action',action,'meta',safe_diff::text))::text FROM audit_logs WHERE tenant_id='${kitTenant}' AND action LIKE 'exports.%';`,
    );
    const audits = JSON.parse(auditRaw || "[]");
    assert(
      audits.some((a) => a.action === "exports.download_issued"),
      "Missing exports.download_issued audit event!",
    );
    assert(
      !auditRaw.includes("X-Amz-Signature") && !auditRaw.includes("downloadUrl"),
      "Audit metadata leaked signed URL or signature!",
    );

    // Full RBAC matrix + RESTRICTED / SUSPENDED tenant states
    const rbacStatuses = { owner: ownerDl.status };
    const mgrExtra = await loginMerchantBrowser(browser, origin, emails.mgrExtra, password);
    rbacStatuses.managerWithFinanceExport = (
      await apiFetchInPage(mgrExtra.page, `/merchant/exports/${taxJob.id}/download`, kitTenant)
    ).status;
    assert(
      rbacStatuses.managerWithFinanceExport === 200,
      `Expected MANAGER+FINANCE_EXPORT 200, got ${rbacStatuses.managerWithFinanceExport}`,
    );

    // RESTRICTED tenant allows read/download continuity; SUSPENDED tenant denies
    disposable(`UPDATE tenants SET status = 'RESTRICTED' WHERE id = '${kitTenant}';`);
    rbacStatuses.restrictedTenant = (
      await apiFetchInPage(mgrExtra.page, `/merchant/exports/${taxJob.id}/download`, kitTenant)
    ).status;
    disposable(`UPDATE tenants SET status = 'SUSPENDED' WHERE id = '${kitTenant}';`);
    mgrExtra.setAllowHttpError(true);
    rbacStatuses.suspendedTenant = (
      await apiFetchInPage(mgrExtra.page, `/merchant/exports/${taxJob.id}/download`, kitTenant)
    ).status;
    mgrExtra.setAllowHttpError(false);
    disposable(`UPDATE tenants SET status = 'ACTIVE' WHERE id = '${kitTenant}';`);
    await mgrExtra.context.close();
    assert(
      rbacStatuses.restrictedTenant === 200,
      `Expected RESTRICTED tenant download 200, got ${rbacStatuses.restrictedTenant}`,
    );
    assert(
      rbacStatuses.suspendedTenant === 403,
      `Expected SUSPENDED tenant download 403, got ${rbacStatuses.suspendedTenant}`,
    );

    for (const role of ["manager", "catalog", "fulfilment"]) {
      const ctx = await loginMerchantBrowser(browser, origin, emails[role], password);
      ctx.setAllowHttpError(true);
      rbacStatuses[role] = (
        await apiFetchInPage(ctx.page, `/merchant/exports/${taxJob.id}/download`, kitTenant)
      ).status;
      ctx.setAllowHttpError(false);
      await ctx.context.close();
      assert(rbacStatuses[role] === 403, `Expected ${role} 403, got ${rbacStatuses[role]}`);
    }

    const rev = await loginMerchantBrowser(browser, origin, emails.revoked, password);
    disposable(
      `UPDATE memberships SET status = 'REVOKED', revoked_at = now()
       WHERE tenant_id = '${kitTenant}'
         AND merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${emails.revoked}');`,
    );
    rev.setAllowHttpError(true);
    rbacStatuses.revoked = (
      await apiFetchInPage(rev.page, `/merchant/exports/${taxJob.id}/download`, kitTenant)
    ).status;
    rev.setAllowHttpError(false);
    await rev.context.close();
    assert(rbacStatuses.revoked === 403, `Expected revoked 403, got ${rbacStatuses.revoked}`);

    // Cross-tenant lookup, download, and forged X-Tenant-Id
    const loom = await loginMerchantBrowser(browser, origin, emails.loomOwner, password);
    loom.setAllowHttpError(true);
    const crossJobStatus = (
      await apiFetchInPage(loom.page, `/merchant/exports/${taxJob.id}`, loomTenant)
    ).status;
    const crossDownloadStatus = (
      await apiFetchInPage(loom.page, `/merchant/exports/${taxJob.id}/download`, loomTenant)
    ).status;
    const forgedTenantStatus = (
      await apiFetchInPage(loom.page, `/merchant/exports/${taxJob.id}/download`, kitTenant)
    ).status;
    loom.setAllowHttpError(false);
    await loom.context.close();
    assert(crossJobStatus === 404, `Cross-tenant job lookup expected 404, got ${crossJobStatus}`);
    assert(
      crossDownloadStatus === 404,
      `Cross-tenant download expected 404, got ${crossDownloadStatus}`,
    );
    assert(
      forgedTenantStatus === 403,
      `Forged X-Tenant-Id expected 403, got ${forgedTenantStatus}`,
    );

    const persistentAfter = analyticsPersistentSnapshot();
    assert(
      persistentBefore === persistentAfter,
      "Persistent Compose PostgreSQL mutated during 9F.4 acceptance!",
    );

    const summary = {
      marker: "LIVE_9F4_SECURE_EXPORT_DOWNLOADS_OK",
      columnCounts,
      suggestedFilenames: {
        SALES: salesCsv.suggestedFilename,
        INVENTORY: invCsv.suggestedFilename,
        TAX: taxCsv.suggestedFilename,
      },
      neutralizedProduct,
      neutralizedLocation,
      taxNegativeCreditNote,
      anonMinioStatus: anonStatus,
      signedTtlSecondsObserved: signedTtlSec,
      expiredApiStatus: expiredApiRes.status,
      cleanedApiStatus: cleanedApiRes.status,
      auditEventsCount: audits.length,
      rbacStatuses,
      crossJobStatus,
      crossDownloadStatus,
      forgedTenantStatus,
      axeChecks: [axeReady, axeMfa, axeDetail, axeExpired],
      widthsChecked: widths,
      webStorageLength: storageLen,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9f4-downloads-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9F4_SECURE_EXPORT_DOWNLOADS_OK");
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
