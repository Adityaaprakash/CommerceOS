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
  placeGuestOrder,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9d");

function decodeBase32(input) {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  const cleaned = input.replace(/=+$/g, "").replace(/\s+/g, "").toUpperCase();
  let bits = 0;
  let value = 0;
  const bytes = [];
  for (const ch of cleaned) {
    const idx = alphabet.indexOf(ch);
    if (idx < 0) continue;
    value = (value << 5) | idx;
    bits += 5;
    if (bits >= 8) {
      bytes.push((value >>> (bits - 8)) & 0xff);
      bits -= 8;
    }
  }
  return Buffer.from(bytes);
}

function generateTotp(base32Secret, timestampMs = Date.now()) {
  const key = decodeBase32(base32Secret);
  const counter = Math.floor(timestampMs / 1000 / 30);
  const buf = Buffer.alloc(8);
  buf.writeBigUInt64BE(BigInt(counter), 0);
  const hmac = crypto.createHmac("sha1", key).update(buf).digest();
  const offset = hmac[hmac.length - 1] & 0x0f;
  const code =
    (((hmac[offset] & 0x7f) << 24) |
      ((hmac[offset + 1] & 0xff) << 16) |
      ((hmac[offset + 2] & 0xff) << 8) |
      (hmac[offset + 3] & 0xff)) %
    1_000_000;
  return { code: String(code).padStart(6, "0"), counter };
}

async function loginCapturingTotp(browser, origin, email, password) {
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
  await page.getByRole("button", { name: /start authenticator setup/i }).waitFor({
    timeout: 15000,
  });
  await page.getByRole("button", { name: /start authenticator setup/i }).click();
  await page.getByRole("heading", { level: 1, name: /scan authenticator qr code/i }).waitFor();
  const totpSecret = (await page.locator("code").textContent())?.trim() ?? "";
  assert(totpSecret.length >= 16, "Missing TOTP setup key");
  const enrollTotp = generateTotp(totpSecret);
  await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
  await page.getByLabel(/6-digit verification code/i).fill(enrollTotp.code);
  await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
  await page.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
  await page.getByLabel(/i have saved these recovery codes/i).check();
  await page.getByRole("button", { name: /finish & open workspace/i }).click();
  await page.getByRole("heading", { name: /merchant workspace/i }).waitFor();
  return {
    context,
    page,
    totpSecret,
    enrollCounter: enrollTotp.counter,
    consoleErrors,
    pageErrors,
    setAllowHttpError,
  };
}

async function waitForNextTotp(secret, lastCounter) {
  let next = generateTotp(secret);
  if (next.counter <= lastCounter) {
    const waitMs = 30_000 - (Date.now() % 30_000) + 1_000;
    await new Promise((r) => setTimeout(r, waitMs));
    next = generateTotp(secret);
  }
  return next;
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9d5-${suffix}@commerceos.example`,
    manager: `mgr-9d5-${suffix}@commerceos.example`,
    finance: `fin-9d5-${suffix}@commerceos.example`,
    fulfilment: `ful-9d5-${suffix}@commerceos.example`,
  };

  let stack;
  let browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableOrdersStack({
      withMinio: true,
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
    const kitTopVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-ATKT-M' LIMIT 1;`,
    );

    const orderA = await placeGuestOrder({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      items: [{ variantId: kitTopVar, quantity: 1 }],
      paymentMethod: "COD",
      contactEmail: "asha.cod@commerceos.example",
    });

    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Kitroom Owner");
    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Ops Manager");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Lead");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Fulfilment Ops");

    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}','${emails.fulfilment}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.finance}' THEN 'FINANCE'
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           ELSE 'MANAGER'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}','${emails.fulfilment}');`,
    );

    browser = await chromium.launch({ headless: true });

    // 1. OWNER: complete full delivery -> verify COD stays DUE -> expire step-up -> prove 403 -> collect via Step-Up MFA modal!
    const own = await loginCapturingTotp(browser, origin, emails.owner, password);
    await own.page.goto(`${origin}/orders/${orderA.orderId}`);
    await own.page.getByRole("heading", { level: 1, name: orderA.orderNumber }).waitFor();

    // Deliver order via UI
    await own.page.getByRole("button", { name: /create shipment/i }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Create shipment" }).click();
    await own.page.getByRole("button", { name: /pack shipment/i }).waitFor();
    await own.page.getByRole("button", { name: /pack shipment/i }).click();
    await own.page.getByRole("button", { name: "Confirm packed" }).click();
    await own.page.getByRole("button", { name: /dispatch shipment/i }).waitFor();
    await own.page.getByRole("button", { name: /dispatch shipment/i }).click();
    await own.page.getByRole("button", { name: "Confirm dispatch" }).click();
    await own.page.getByRole("button", { name: /mark delivered/i }).waitFor();
    await own.page.getByRole("button", { name: /mark delivered/i }).click();
    await own.page.getByRole("button", { name: "Confirm delivered" }).click();
    await own.page.getByText("COD due", { exact: true }).waitFor();

    const expectedPaise = Number(
      disposable(
        `SELECT expected_amount_paise FROM cod_collections WHERE order_id='${orderA.orderId}' LIMIT 1;`,
      ),
    );
    assert(expectedPaise > 0, "Expected positive COD obligation");

    // Force step-up expiry in disposable DB to prove live MFA_STEP_UP_REQUIRED + modal recovery
    disposable(
      `UPDATE merchant_sessions SET mfa_verified_at = now() - interval '20 minutes'
       WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email='${emails.owner}');`,
    );

    own.setAllowHttpError(true);
    const staleRes = await apiFetchInPage(
      own.page,
      `/merchant/orders/${orderA.orderId}/cod-collect`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `stale-check-${suffix}` },
        body: {
          collectedAmountPaise: expectedPaise,
          currency: "INR",
          collectionSource: "COURIER",
          collectionEvidence: "PRECHECK",
        },
      },
    );
    assert(
      staleRes.status === 403 && staleRes.text.includes("MFA_STEP_UP_REQUIRED"),
      `Expected 403 MFA_STEP_UP_REQUIRED, got ${staleRes.status}: ${staleRes.text}`,
    );

    // Collect via UI -> triggers real Step-Up MFA modal -> enters fresh TOTP -> COLLECTED
    await own.page.getByRole("button", { name: "Record cash collected" }).click();
    const collectDlg = own.page.getByRole("dialog", { name: /Record COD cash collected/i });
    await collectDlg.getByLabel(/Collection evidence/i).fill("MANIFEST-BLR-9D5 / RCPT-104");
    await collectDlg.screenshot({ path: path.join(evidenceDir, "9d5-cod-collection.png") });
    await collectDlg.getByRole("button", { name: "Confirm cash collected" }).click();

    const stepUpDlg = own.page.getByRole("dialog", { name: /Verify your identity/i });
    await stepUpDlg.waitFor({ timeout: 15000 });
    const nextTotp = await waitForNextTotp(own.totpSecret, own.enrollCounter);
    await stepUpDlg.getByLabel(/6-digit authenticator code/i).fill(nextTotp.code);
    await stepUpDlg.getByRole("button", { name: /Verify & continue/i }).click();

    await collectDlg.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByText(/COD cash collection recorded/i).waitFor({ timeout: 15000 });
    await own.page.getByText("Cash collected", { exact: true }).waitFor();
    own.setAllowHttpError(false);

    // Duplicate transition with a fresh key must return 409
    own.setAllowHttpError(true);
    const dupCollectRes = await apiFetchInPage(
      own.page,
      `/merchant/orders/${orderA.orderId}/cod-collect`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `dup-fresh-${suffix}` },
        body: {
          collectedAmountPaise: expectedPaise,
          currency: "INR",
          collectionSource: "COURIER",
          collectionEvidence: "DUPLICATE_ATTEMPT",
        },
      },
    );
    assert(
      dupCollectRes.status === 409,
      `Expected duplicate cod-collect 409, got ${dupCollectRes.status}: ${dupCollectRes.text}`,
    );

    // Cross-tenant Loomcraft probe -> 403/404
    const crossCodRes = await apiFetchInPage(
      own.page,
      `/merchant/orders/${orderA.orderId}/cod-collection`,
      loomTenant,
    );
    assert(
      crossCodRes.status === 403 || crossCodRes.status === 404,
      `Unexpected cross-tenant COD status: ${crossCodRes.status}`,
    );
    own.setAllowHttpError(false);
    await own.context.close();

    // 2. Plain MANAGER (no FINANCE_EXPORT): sees note, no Reconcile button, 403 direct API
    const mgr = await loginMerchantBrowser(browser, origin, emails.manager, password);
    await mgr.page.goto(`${origin}/orders/${orderA.orderId}`);
    await mgr.page
      .getByText("Remittance reconciliation requires FINANCE_EXPORT permission.")
      .waitFor();
    assert(
      (await mgr.page.getByRole("button", { name: "Reconcile remittance" }).count()) === 0,
      "Plain MANAGER should not see Reconcile remittance button",
    );
    mgr.setAllowHttpError(true);
    const mgrRecRes = await apiFetchInPage(
      mgr.page,
      `/merchant/orders/${orderA.orderId}/cod-reconcile`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `mgr-deny-${suffix}` },
        body: {
          reconciledAmountPaise: expectedPaise,
          currency: "INR",
          remittanceRef: "UTR-DENIED",
        },
      },
    );
    assert(mgrRecRes.status === 403, `Expected MANAGER cod-reconcile 403, got ${mgrRecRes.status}`);
    mgr.setAllowHttpError(false);
    await mgr.context.close();

    // 3. FINANCE (ORDER_VIEW + FINANCE_EXPORT): reconciles from /orders/reconciliation queue
    const fin = await loginMerchantBrowser(browser, origin, emails.finance, password);
    await fin.page.goto(`${origin}/orders/reconciliation`);
    await fin.page
      .getByRole("heading", { level: 1, name: "COD & payment reconciliation" })
      .waitFor();
    await fin.page.getByText("No unresolved payment exceptions").waitFor();
    await fin.page.getByRole("button", { name: "Reconcile" }).click();
    const recDlg = fin.page.getByRole("dialog", { name: /Reconcile COD remittance/i });
    await recDlg.getByLabel(/Bank remittance reference/i).fill("UTR-HDFC-20261225-001");
    await recDlg.getByRole("button", { name: "Confirm remittance reconciliation" }).click();
    await recDlg.waitFor({ state: "hidden", timeout: 15000 });
    await fin.page.getByText(/reconciled against remittance UTR-HDFC-20261225-001/i).waitFor({
      timeout: 15000,
    });
    await fin.page.evaluate(() => window.scrollTo(0, 0));
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9d5-payment-reconciliation-queue.png"),
      fullPage: true,
    });

    const axe = await new AxeBuilder({ page: fin.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(axe.violations.length === 0, `9D.5 axe violations: ${JSON.stringify(axe.violations)}`);

    const overflowWidths = [];
    for (const width of widths) {
      await fin.page.setViewportSize({ width, height: 900 });
      await fin.page.waitForTimeout(150);
      const overflows = await fin.page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth + 1,
      );
      if (overflows) overflowWidths.push(width);
      if (width === 390) {
        await fin.page.screenshot({
          path: path.join(evidenceDir, "9d5-financial-mobile.png"),
          fullPage: true,
        });
      }
    }
    assert(overflowWidths.length === 0, `Overflow widths: ${overflowWidths.join(", ")}`);

    // Check Order Detail reconciled card screenshot + FINANCE denied ship mutation
    await fin.page.setViewportSize({ width: 1440, height: 900 });
    await fin.page.goto(`${origin}/orders/${orderA.orderId}`);
    await fin.page.getByText("UTR-HDFC-20261225-001").waitFor();
    await fin.page.evaluate(() => window.scrollTo(0, 0));
    await fin.page.screenshot({
      path: path.join(evidenceDir, "9d5-cod-reconciliation.png"),
      fullPage: true,
    });

    fin.setAllowHttpError(true);
    const anyOrderItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${orderA.orderId}' LIMIT 1;`,
    );
    const finShipRes = await apiFetchInPage(
      fin.page,
      `/merchant/orders/${orderA.orderId}/shipments`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `fin-ship-deny-${suffix}` },
        body: { items: [{ orderItemId: anyOrderItemId, quantity: 1 }] },
      },
    );
    assert(finShipRes.status === 403, `Expected FINANCE shipment 403, got ${finShipRes.status}`);
    fin.setAllowHttpError(false);

    const storageCount = await fin.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageCount === 0, `Expected empty web storage, got ${storageCount}`);
    await fin.context.close();

    // 4. FULFILMENT: 0 financial queue requests on /orders/reconciliation
    const ful = await loginMerchantBrowser(browser, origin, emails.fulfilment, password);
    const fulFinReqs = [];
    ful.page.on("request", (req) => {
      if (req.url().includes("/cod-collections") || req.url().includes("/merchant/refunds")) {
        fulFinReqs.push(req.url());
      }
    });
    await ful.page.goto(`${origin}/orders/reconciliation`);
    await ful.page.getByRole("heading", { name: "Access restricted", exact: true }).waitFor();
    assert(fulFinReqs.length === 0, `FULFILMENT hit financial queue APIs: ${fulFinReqs.join(",")}`);
    await ful.context.close();

    const dbCodStatus = disposable(
      `SELECT status FROM cod_collections WHERE order_id='${orderA.orderId}' LIMIT 1;`,
    );
    assert(dbCodStatus === "RECONCILED", `Expected DB COD RECONCILED, got ${dbCodStatus}`);

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9D.5 acceptance!",
    );

    const verification = {
      marker: "LIVE_9D5_COD_PAYMENT_RECONCILIATION_OK",
      expectedPaise,
      staleStepUpStatus: staleRes.status,
      duplicateCollectStatus: dupCollectRes.status,
      managerReconcileStatus: mgrRecRes.status,
      financeShipStatus: finShipRes.status,
      crossTenantCodStatus: crossCodRes.status,
      fulfilmentFinancialQueueRequests: fulFinReqs.length,
      dbCodStatus,
      webStorageLen: storageCount,
      axeViolations: axe.violations.length,
      widthsChecked: widths,
      overflowWidths,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9d5-financial-verification.json"),
      `${JSON.stringify(verification, null, 2)}\n`,
    );
    console.log("LIVE_9D5_COD_PAYMENT_RECONCILIATION_OK");
    console.log(JSON.stringify(verification, null, 2));
  } finally {
    if (browser) await browser.close();
    if (stack?.server) await new Promise((resolve) => stack.server.close(resolve));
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
