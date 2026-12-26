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
  placeShopperOrder,
  storefrontRequest,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9f");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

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
  assert(overflowWidths.length === 0, `Horizontal overflow detected: ${overflowWidths.join(", ")}`);
  return overflowWidths;
}

async function waitForAggregatedState(expectedOrders, expectedRefunds) {
  const deadline = Date.now() + 90_000;
  while (Date.now() < deadline) {
    const raw = disposable(
      `SELECT coalesce(sum(eligible_order_count),0) || '|' || coalesce(sum(refund_count),0) || '|' || (SELECT count(*) FROM analytics_bucket_watermarks WHERE dirty_seq > aggregated_seq) FROM daily_metrics WHERE timezone='Asia/Kolkata';`,
    );
    const [orders, refunds, dirty] = raw.split("|").map(Number);
    if (orders >= expectedOrders && refunds >= expectedRefunds && dirty === 0) {
      return;
    }
    await new Promise((r) => setTimeout(r, 1500));
  }
  throw new Error(
    `Timed out waiting for worker aggregation: ${disposable("SELECT json_build_object('events',(SELECT count(*) FROM commerce_events),'daily',(SELECT count(*) FROM daily_metrics),'watermarks',(SELECT count(*) FROM analytics_bucket_watermarks))::text;")}`,
  );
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
  assert(addRes.status === 200 || addRes.status === 201, `Add cart failed: ${addRes.text}`);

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
    `Apply coupon failed: ${couponRes.text}`,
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
    extraHeaders: { "Idempotency-Key": `ord-9f2-${suffix}` },
    body: { quoteId: quoteRes.json.quoteId },
  });
  assert(orderRes.status === 201 && orderRes.json?.orderId, `Order failed: ${orderRes.text}`);
  return orderRes.json;
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const ownerEmail = `own-9f2-${suffix}@commerceos.example`;
  const promoCode = `F2PR${suffix.slice(0, 4).toUpperCase()}`;

  let stack;
  let browser;
  const persistentBefore = analyticsPersistentSnapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableOrdersStack({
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
    const kitShellMVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-MTSJ-M' LIMIT 1;`,
    );
    disposable(
      `UPDATE inventory_items SET on_hand = 40, quarantine = 0 WHERE variant_id = '${kitShellMVar}';`,
    );

    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Store Owner");
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email='${ownerEmail}';`,
    );

    const shopper = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Meera Trends ${suffix}`,
      email: `meera.9f2.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });
    const own = await loginMerchantBrowser(browser, origin, ownerEmail, password);

    // Create active coupon, place discounted prepaid order + capture + partial refund ₹1,000 + COD order + pending order (excluded)
    const cpnRes = await apiFetchInPage(own.page, "/merchant/coupons", kitTenant, {
      method: "POST",
      body: {
        code: promoCode,
        name: "Analytics ₹200 Off",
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

    const refRes = await apiFetchInPage(
      own.page,
      `/merchant/orders/${ordDisc.orderId}/refunds`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `ref-9f2-${suffix}` },
        body: {
          refundChannel: "GATEWAY",
          amountPaise: 100000,
          reasonCode: "SERVICE_ADJUSTMENT",
          reason: "Partial refund for trend reconciliation",
        },
      },
    );
    assert(refRes.status === 200, `Refund failed: ${refRes.text}`);

    await placeShopperOrder(shopper, [{ variantId: kitShellMVar, quantity: 1 }], "COD");
    await placeShopperOrder(shopper, [{ variantId: kitShellMVar, quantity: 1 }], "PREPAID"); // pending -> excluded

    await waitForAggregatedState(2, 1);

    const apiRaw = await apiFetchInPage(
      own.page,
      "/merchant/analytics?timezone=Asia/Kolkata",
      kitTenant,
    );
    assert(apiRaw.status === 200, `Analytics GET failed: ${apiRaw.text}`);
    const apiData = JSON.parse(apiRaw.text);
    assert(
      apiData.summary.eligibleOrderCount === 2 &&
        apiData.summary.discountsPaise === 20000 &&
        apiData.summary.successfulRefundPaise === 100000,
      `Unexpected summary reconciliation: ${JSON.stringify(apiData.summary)}`,
    );

    // Navigate to /analytics and verify Recharts Chart view, series switch, HTML Table parity & Metric Definitions
    await own.page.goto(`${origin}/analytics`);
    await own.page
      .getByRole("img", { name: /Net sales daily bar chart/i })
      .waitFor({ timeout: 15000 });
    const axeChart = await runFiveTagAxe(own.page, "analytics-trend-chart-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f2-sales-trend.png"),
      fullPage: true,
    });
    await checkResponsiveWidths(
      own.page,
      "analytics-9f2",
      path.join(evidenceDir, "9f2-analytics-mobile.png"),
    );

    // Switch to Table view and confirm exact row count & KPI parity
    await own.page.getByRole("button", { name: "Table" }).click();
    const table = own.page.getByRole("table");
    await table.waitFor({ timeout: 10000 });
    const tableRows = await table.locator("tbody tr").count();
    assert(
      tableRows === apiData.dailyTrend.length,
      `Table rows (${tableRows}) != dailyTrend (${apiData.dailyTrend.length})`,
    );
    const axeTable = await runFiveTagAxe(own.page, "analytics-trend-table-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f2-analytics-table.png"),
      fullPage: true,
    });

    // Scroll to metric definitions and verify formula verbatim
    await own.page.getByText(apiData.netSalesFormula).scrollIntoViewIfNeeded();
    const axeDefs = await runFiveTagAxe(own.page, "analytics-definitions-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f2-metric-definitions.png"),
      fullPage: false,
    });

    const storageLen = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Expected empty Web Storage, got ${storageLen}`);
    assert(
      own.consoleErrors.length === 0 && own.pageErrors.length === 0,
      `Console/page errors: ${own.consoleErrors.join("; ")} / ${own.pageErrors.join("; ")}`,
    );
    await own.context.close();

    const persistentAfter = analyticsPersistentSnapshot();
    assert(
      persistentBefore === persistentAfter,
      "Persistent Compose PostgreSQL mutated during 9F.2 acceptance!",
    );

    const summary = {
      marker: "LIVE_9F2_ANALYTICS_TRENDS_ACCESSIBILITY_OK",
      reconciledSummary: {
        eligibleOrderCount: apiData.summary.eligibleOrderCount,
        discountsPaise: apiData.summary.discountsPaise,
        grossSalesPaise: apiData.summary.grossSalesPaise,
        successfulRefundPaise: apiData.summary.successfulRefundPaise,
        recognizedProductRefundPaise: apiData.summary.recognizedProductRefundPaise,
        netSalesPaise: apiData.summary.netSalesPaise,
        dailyTrendCount: apiData.dailyTrend.length,
      },
      tableRowCount: tableRows,
      axeChecks: [axeChart, axeTable, axeDefs],
      widthsChecked: widths,
      webStorageLength: storageLen,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9f2-trends-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9F2_ANALYTICS_TRENDS_ACCESSIBILITY_OK");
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
