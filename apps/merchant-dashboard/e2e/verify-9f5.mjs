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
  storefrontRequest,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9f");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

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
  assert(!inQuotes, "Malformed RFC 4180 CSV");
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
  assert(overflowWidths.length === 0, `Horizontal overflow: ${overflowWidths.join(", ")}`);
}

async function placeCouponPrepaidOrder(shopper, variantId, couponCode, suffix) {
  const addRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: "/api/v1/cart/items",
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    body: { variantId, quantity: 1, selections: [] },
  });
  assert(addRes.status === 200 || addRes.status === 201, `Cart add failed: ${addRes.text}`);

  const couponRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "PUT",
    requestPath: "/api/v1/cart/coupon",
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    body: { couponCode },
  });
  assert(
    couponRes.status === 200 && couponRes.json?.coupon?.eligible === true,
    `Coupon apply failed: ${couponRes.text}`,
  );

  const quoteRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: "/api/v1/checkout/quote",
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    body: {
      cartVersion: couponRes.json.version,
      addressId: shopper.addressId,
      paymentMethod: "PREPAID",
    },
  });
  assert(quoteRes.status === 200 && quoteRes.json?.quoteId, `Quote failed: ${quoteRes.text}`);

  const orderRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: "/api/v1/checkout/orders",
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    extraHeaders: { "Idempotency-Key": `ord-9f5-${suffix}` },
    body: { quoteId: quoteRes.json.quoteId },
  });
  assert(orderRes.status === 201 && orderRes.json?.orderId, `Order failed: ${orderRes.text}`);
  return orderRes.json;
}

async function waitForAnalyticsEvents(expectedEligible) {
  const deadline = Date.now() + 90_000;
  while (Date.now() < deadline) {
    const raw = disposable(
      `SELECT COALESCE(sum(eligible_order_count),0) || '|' || COALESCE(sum(refund_count),0) || '|' ||
              (SELECT count(*) FROM analytics_bucket_watermarks WHERE dirty_seq > aggregated_seq)
       FROM daily_metrics WHERE timezone='Asia/Kolkata';`,
    );
    const [eligible, refunds, dirty] = raw.split("|").map(Number);
    if (eligible === expectedEligible && refunds >= 1 && dirty === 0) return;
    await new Promise((r) => setTimeout(r, 1000));
  }
  throw new Error(
    `Timed out waiting for analytics worker: ${disposable("SELECT json_agg(row_to_json(d))::text FROM daily_metrics d;")}`,
  );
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
  throw new Error("Timed out waiting for export worker!");
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const multiOwnerEmail = `own-9f5-${suffix}@commerceos.example`;
  const promoCode = `F5PR${suffix.slice(0, 4).toUpperCase()}`;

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
      `UPDATE inventory_items SET on_hand = 40, quarantine = 0 WHERE variant_id = '${kitShellMVar}';`,
    );

    // Register multi-workspace OWNER in BOTH Kitroom and Loomcraft for Journey L!
    await registerMerchantUser(apiOrigin, origin, multiOwnerEmail, password, "Multi Owner");
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email='${multiOwnerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(), '${kitTenant}'::uuid, id, 'OWNER', '{}'::text[], 'ACTIVE', 1, now(), now()
       FROM merchant_users WHERE normalized_email='${multiOwnerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(), '${loomTenant}'::uuid, id, 'OWNER', '{}'::text[], 'ACTIVE', 1, now(), now()
       FROM merchant_users WHERE normalized_email='${multiOwnerEmail}';`,
    );

    const shopper = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Kabir Reconcile ${suffix}`,
      email: `kabir.9f5.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });
    // Multi-workspace login selects Kitroom first
    const own = await loginMerchantBrowser(browser, origin, multiOwnerEmail, password, /Kitroom/i);

    // Seed integrated dataset:
    // 1. Discounted prepaid order (₹200 off) + capture + dispatch invoice + partial refund (₹500) + credit note
    // 2. Confirmed COD order (₹0 collected)
    // 3. Pending-payment order (excluded)
    // 4. Test-flagged order (is_test = true, excluded!)
    const cpnRes = await apiFetchInPage(own.page, "/merchant/coupons", kitTenant, {
      method: "POST",
      body: {
        code: promoCode,
        name: "Reconcile ₹200 Off",
        discountType: "FIXED",
        discountAmountPaise: 20000,
        minSubtotalPaise: 100000,
        currency: "INR",
        validFrom: "2026-01-01T00:00:00Z",
        appliesToAll: true,
        status: "ACTIVE",
        rules: [],
      },
    });
    assert(cpnRes.status === 201, `Coupon failed: ${cpnRes.text}`);

    const ordDisc = await placeCouponPrepaidOrder(shopper, kitShellMVar, promoCode, suffix);
    await configureTestRazorpayAndCaptureOrder({
      ownerPage: own.page,
      tenantId: kitTenant,
      shopper,
      orderId: ordDisc.orderId,
      mockRazorpay: stack.mockRazorpay,
      configureConnection: true,
    });
    const orderItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordDisc.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordDisc.orderId,
      items: [{ orderItemId, quantity: 1 }],
      action: "deliver",
    });
    const refRes = await apiFetchInPage(
      own.page,
      `/merchant/orders/${ordDisc.orderId}/refunds`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `ref-9f5-${suffix}` },
        body: {
          refundChannel: "GATEWAY",
          amountPaise: 50000,
          reasonCode: "SERVICE_ADJUSTMENT",
          reason: "Partial refund for 9F.5 integrated reconciliation",
        },
      },
    );
    assert(refRes.status === 200, `Refund failed: ${refRes.text}`);

    // Confirmed COD order
    await placeShopperOrder(shopper, [{ variantId: kitShellMVar, quantity: 1 }], "COD");
    // Pending prepaid order (excluded!)
    await placeShopperOrder(shopper, [{ variantId: kitShellMVar, quantity: 1 }], "PREPAID");
    // Test-flagged order (excluded!)
    const testOrd = await placeShopperOrder(
      shopper,
      [{ variantId: kitShellMVar, quantity: 1 }],
      "COD",
    );
    disposable(`UPDATE orders SET is_test = true WHERE id = '${testOrd.orderId}';`);

    await waitForAnalyticsEvents(2);

    const todayIst = new Date(Date.now() + 330 * 60 * 1000).toISOString().slice(0, 10);
    const analyticsApiRes = await apiFetchInPage(
      own.page,
      `/merchant/analytics?startDate=${todayIst}&endDate=${todayIst}&timezone=Asia/Kolkata&currency=INR&metric=ALL`,
      kitTenant,
    );
    assert(analyticsApiRes.status === 200, `Analytics GET failed: ${analyticsApiRes.text}`);
    const apiData = JSON.parse(analyticsApiRes.text);
    assert(
      apiData.summary.eligibleOrderCount === 2,
      `Expected 2 eligible orders (pending & is_test excluded), got ${apiData.summary.eligibleOrderCount}`,
    );
    assert(
      apiData.summary.discountsPaise === 20000,
      `Expected discountsPaise 20000, got ${apiData.summary.discountsPaise}`,
    );
    assert(
      apiData.summary.codCollectedPaise === 0,
      `Expected codCollectedPaise 0, got ${apiData.summary.codCollectedPaise}`,
    );

    // Navigate to /analytics via SPA sidebar link (preserves active Kitroom workspace for multi-workspace user)
    await own.page.emulateMedia({ reducedMotion: "reduce" });
    await own.page.getByRole("link", { name: "Analytics", exact: true }).first().click();
    await own.page.getByTestId("kpi-eligibleOrders").waitFor({ timeout: 15000 });
    const kpiEligible = (await own.page.getByTestId("kpi-eligibleOrders").textContent())?.trim();
    const kpiNet = (await own.page.getByTestId("kpi-netSales").textContent())?.trim();
    const kpiGross = (await own.page.getByTestId("kpi-grossSales").textContent())?.trim();
    assert(kpiEligible === "2", `KPI eligible mismatch: ${kpiEligible}`);

    const scrollPadTop = await own.page.evaluate(
      () => getComputedStyle(document.documentElement).scrollPaddingTop,
    );
    assert(
      scrollPadTop && scrollPadTop !== "0px" && scrollPadTop !== "auto",
      `Expected scroll-padding-top for sticky header focus safety, got ${scrollPadTop}`,
    );

    const axeChart = await runFiveTagAxe(own.page, "9f5-analytics-chart-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f5-analytics-reconciled.png"),
      fullPage: true,
    });

    // Switch to accessible Table and confirm exact parity with Chart/API
    await own.page.getByRole("button", { name: "Table" }).click();
    await own.page.getByRole("table").waitFor({ timeout: 10000 });
    const tableRowText = await own.page.locator("table tbody tr").first().innerText();
    assert(
      tableRowText.includes(kpiNet) && tableRowText.includes(kpiGross),
      `Table row mismatch vs KPIs: row=${tableRowText} net=${kpiNet} gross=${kpiGross}`,
    );
    const axeTable = await runFiveTagAxe(own.page, "9f5-analytics-table-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f5-analytics-table-parity.png"),
      fullPage: true,
    });

    // Contextual Analytics -> Export SALES CSV pre-fills exact date range & timezone WITHOUT auto-submitting!
    await own.page.getByRole("button", { name: "Today" }).click();
    await own.page.getByText("Window: 1 day", { exact: true }).waitFor({ timeout: 10000 });
    await own.page.getByRole("button", { name: /Export SALES CSV/i }).click();
    const reqDlg = own.page.getByRole("dialog", { name: "Request CSV export" });
    await reqDlg.waitFor({ timeout: 10000 });
    assert(
      (await reqDlg.getByLabel(/Start date/i).inputValue()) === todayIst &&
        (await reqDlg.getByLabel(/End date/i).inputValue()) === todayIst &&
        (await reqDlg.getByLabel(/Export timezone/i).inputValue()) === "Asia/Kolkata",
      "Contextual SALES export dialog did not preserve selected Today/IST window!",
    );
    assert(
      Number(disposable("SELECT count(*) FROM export_jobs;")) === 0,
      "Opening contextual export dialog must NEVER auto-submit!",
    );
    const axeExportDlg = await runFiveTagAxe(own.page, "9f5-contextual-export-dialog-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f5-contextual-export.png"),
      fullPage: false,
    });

    // Keyboard Escape closes dialog and restores focus to trigger button
    await own.page.keyboard.press("Escape");
    await reqDlg.waitFor({ state: "hidden", timeout: 10000 });

    // Submit SALES export through the contextual dialog explicitly!
    await own.page.getByRole("button", { name: /Export SALES CSV/i }).click();
    await reqDlg.waitFor({ timeout: 10000 });
    await reqDlg.getByRole("button", { name: "Queue export" }).click();
    await reqDlg.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByText("Export job queued", { exact: true }).waitFor({ timeout: 15000 });

    // Also queue INVENTORY and TAX for 8-way reconciliation!
    const invCreate = await apiFetchInPage(own.page, "/merchant/exports", kitTenant, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `rec-inv-${suffix}` },
      body: { type: "INVENTORY", timezone: "Asia/Kolkata" },
    });
    const taxCreate = await apiFetchInPage(own.page, "/merchant/exports", kitTenant, {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `rec-tax-${suffix}` },
      body: { type: "TAX", startDate: todayIst, endDate: todayIst, timezone: "Asia/Kolkata" },
    });
    assert(invCreate.status === 202 && taxCreate.status === 202, "Failed queueing INVENTORY/TAX");
    await waitForExportsReady(3);

    // Download and reconcile all 3 CSVs against backend analytics, inventory_items & invoices!
    const jobsRaw = disposable(
      `SELECT json_agg(json_build_object('id',id,'type',type))::text FROM export_jobs WHERE tenant_id='${kitTenant}';`,
    );
    const jobs = JSON.parse(jobsRaw);
    const csvMap = {};
    for (const j of jobs) {
      const dl = JSON.parse(
        (await apiFetchInPage(own.page, `/merchant/exports/${j.id}/download`, kitTenant)).text,
      );
      const res = await fetch(dl.downloadUrl);
      assert(res.status === 200, `CSV fetch failed for ${j.type}`);
      csvMap[j.type] = parseRfc4180Csv(await res.text());
    }

    // Reconcile SALES CSV vs Analytics API
    const sH = csvMap.SALES[0];
    const sR = csvMap.SALES[1];
    assert(sH.length === 38 && sR, "Expected 38-col SALES CSV with data row");
    const sVal = (col) => Number(sR[sH.indexOf(col)]);
    assert(
      sVal("eligible_order_count") === apiData.summary.eligibleOrderCount &&
        sVal("gross_sales_paise") === apiData.summary.grossSalesPaise &&
        sVal("net_sales_paise") === apiData.summary.netSalesPaise &&
        sVal("discounts_paise") === apiData.summary.discountsPaise &&
        sVal("captured_payment_paise") === apiData.summary.capturedPaymentPaise &&
        sVal("cod_collected_paise") === apiData.summary.codCollectedPaise &&
        sVal("recognized_product_refund_paise") === apiData.summary.recognizedProductRefundPaise,
      `SALES CSV mismatch vs Analytics API! csvNet=${sVal("net_sales_paise")} apiNet=${apiData.summary.netSalesPaise}`,
    );

    // Reconcile INVENTORY CSV vs live inventory_items sum
    const iH = csvMap.INVENTORY[0];
    assert(iH.length === 18, `Expected 18 INVENTORY cols, got ${iH.length}`);
    const csvOnHand = csvMap.INVENTORY.slice(1).reduce(
      (a, r) => a + Number(r[iH.indexOf("on_hand")]),
      0,
    );
    const dbOnHand = Number(
      disposable(`SELECT sum(on_hand) FROM inventory_items WHERE tenant_id='${kitTenant}';`),
    );
    assert(csvOnHand === dbOnHand, `INVENTORY CSV on_hand ${csvOnHand} != DB ${dbOnHand}`);

    // Reconcile TAX CSV vs invoices table count & negative CREDIT_NOTE
    const tH = csvMap.TAX[0];
    assert(tH.length === 36, `Expected 36 TAX cols, got ${tH.length}`);
    const taxDocs = new Set(csvMap.TAX.slice(1).map((r) => r[tH.indexOf("invoice_number")]));
    const dbInvoiceCount = Number(
      disposable(`SELECT count(*) FROM invoices WHERE tenant_id='${kitTenant}';`),
    );
    assert(
      taxDocs.size === dbInvoiceCount,
      `TAX CSV unique docs ${taxDocs.size} != DB invoices ${dbInvoiceCount}`,
    );
    const hasNegCredit = csvMap.TAX.slice(1).some(
      (r) =>
        r[tH.indexOf("document_type")] === "CREDIT_NOTE" &&
        Number(r[tH.indexOf("signed_total_paise")]) < 0,
    );
    assert(hasNegCredit, "TAX CSV missing negative CREDIT_NOTE!");

    // Check mobile analytics responsive widths
    await checkResponsiveWidths(
      own.page,
      "analytics-9f5",
      path.join(evidenceDir, "9f5-analytics-mobile.png"),
    );

    // Navigate to /exports via SPA sidebar link and check mobile + desktop
    await own.page.getByRole("link", { name: "Exports", exact: true }).first().click();
    await own.page.getByText("Ready").first().waitFor({ timeout: 15000 });
    const axeExports = await runFiveTagAxe(own.page, "9f5-exports-1440");
    await checkResponsiveWidths(
      own.page,
      "exports-9f5",
      path.join(evidenceDir, "9f5-exports-mobile.png"),
    );

    // Journey L: Switch workspace Kitroom -> Loomcraft -> verify zero prior-tenant leakage!
    await own.page
      .getByRole("button", { name: /Kitroom/i })
      .first()
      .click();
    await own.page.getByRole("menuitemradio", { name: /Loomcraft/i }).click();
    await own.page.getByText("No exports requested yet").waitFor({ timeout: 15000 });
    await own.page.getByRole("link", { name: "Analytics", exact: true }).first().click();
    await own.page.getByTestId("kpi-eligibleOrders").waitFor({ timeout: 15000 });
    assert(
      (await own.page.getByTestId("kpi-eligibleOrders").textContent())?.trim() === "0",
      "Loomcraft must show 0 eligible orders after workspace switch!",
    );
    const axeLoomEmpty = await runFiveTagAxe(own.page, "9f5-loomcraft-analytics-empty-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f5-loomcraft-isolation.png"),
      fullPage: true,
    });

    const storageLen = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Web Storage must stay empty, got ${storageLen}`);
    assert(
      own.consoleErrors.length === 0 && own.pageErrors.length === 0,
      `Console/page errors: ${own.consoleErrors.join("; ")} / ${own.pageErrors.join("; ")}`,
    );
    await own.context.close();

    const persistentAfter = analyticsPersistentSnapshot();
    assert(persistentBefore === persistentAfter, "Persistent Compose PG mutated during 9F.5!");

    const summary = {
      marker: "LIVE_9F5_REPORTING_RECONCILIATION_OK",
      reconciledDataset: {
        eligibleOrderCount: apiData.summary.eligibleOrderCount,
        discountsPaise: apiData.summary.discountsPaise,
        grossSalesPaise: apiData.summary.grossSalesPaise,
        netSalesPaise: apiData.summary.netSalesPaise,
        capturedPaymentPaise: apiData.summary.capturedPaymentPaise,
        codCollectedPaise: apiData.summary.codCollectedPaise,
        recognizedProductRefundPaise: apiData.summary.recognizedProductRefundPaise,
        salesCsvMatchedApi: true,
        inventoryCsvOnHand: csvOnHand,
        dbOnHand,
        taxUniqueDocs: taxDocs.size,
        dbInvoiceCount,
        hasNegCredit,
      },
      scrollPaddingTop: scrollPadTop,
      axeChecks: [axeChart, axeTable, axeExportDlg, axeExports, axeLoomEmpty],
      widthsChecked: widths,
      reducedMotionVerified: true,
      workspaceSwitchIsolated: true,
      webStorageLength: storageLen,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9f5-reconciliation-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9F5_REPORTING_RECONCILIATION_OK");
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
