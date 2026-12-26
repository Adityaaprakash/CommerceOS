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

async function waitForDailyMetrics(expectedOrders) {
  const deadline = Date.now() + 90_000;
  while (Date.now() < deadline) {
    const raw = disposable(
      `SELECT coalesce(sum(eligible_order_count),0) || '|' || (SELECT count(*) FROM analytics_bucket_watermarks WHERE dirty_seq > aggregated_seq) FROM daily_metrics WHERE timezone='Asia/Kolkata';`,
    );
    const [orders, dirty] = raw.split("|").map(Number);
    if (orders >= expectedOrders && dirty === 0) {
      return;
    }
    await new Promise((r) => setTimeout(r, 1500));
  }
  const diag = disposable(
    `SELECT json_build_object('outbox',(SELECT count(*) FROM outbox_events),'events',(SELECT count(*) FROM commerce_events),'daily',(SELECT count(*) FROM daily_metrics),'watermarks',(SELECT count(*) FROM analytics_bucket_watermarks))::text;`,
  );
  throw new Error(`Timed out waiting for analytics worker aggregation: ${diag}`);
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9f1-${suffix}@commerceos.example`,
    manager: `mgr-9f1-${suffix}@commerceos.example`,
    finance: `fin-9f1-${suffix}@commerceos.example`,
    fulfilment: `ful-9f1-${suffix}@commerceos.example`,
    catalog: `cat-9f1-${suffix}@commerceos.example`,
    loomOwner: `loom-9f1-${suffix}@commerceos.example`,
  };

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
    assert(base64Secret, "Missing COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET");

    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const kitShellMVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-MTSJ-M' LIMIT 1;`,
    );
    disposable(
      `UPDATE inventory_items SET on_hand = 40, quarantine = 0 WHERE variant_id = '${kitShellMVar}';`,
    );

    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Store Owner");
    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Ops Manager");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Ops");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Fulfilment Ops");
    await registerMerchantUser(apiOrigin, origin, emails.catalog, password, "Catalog Editor");
    await registerMerchantUser(apiOrigin, origin, emails.loomOwner, password, "Loom Owner");

    disposable(
      `UPDATE merchant_users SET verified_at = now()
       WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}','${emails.fulfilment}','${emails.catalog}','${emails.loomOwner}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),
         CASE normalized_email WHEN '${emails.loomOwner}' THEN '${loomTenant}'::uuid ELSE '${kitTenant}'::uuid END,
         id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.manager}' THEN 'MANAGER'
           WHEN '${emails.finance}' THEN 'FINANCE'
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           WHEN '${emails.catalog}' THEN 'CATALOG'
           ELSE 'OWNER'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users
       WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}','${emails.fulfilment}','${emails.catalog}','${emails.loomOwner}');`,
    );

    const asha = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Asha Analytics ${suffix}`,
      email: `asha.9f1.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password);

    // 1. Real prepaid order (captured)
    const ordPrepaid = await placeShopperOrder(
      asha,
      [{ variantId: kitShellMVar, quantity: 1 }],
      "PREPAID",
    );
    await configureTestRazorpayAndCaptureOrder({
      ownerPage: own.page,
      tenantId: kitTenant,
      shopper: asha,
      orderId: ordPrepaid.orderId,
      mockRazorpay: stack.mockRazorpay,
      configureConnection: true,
    });

    // 2. Real COD order (confirmed, uncollected cash)
    await placeShopperOrder(asha, [{ variantId: kitShellMVar, quantity: 1 }], "COD");

    // 3. Real pending-payment order (NOT captured -> must be excluded from KPIs!)
    await placeShopperOrder(asha, [{ variantId: kitShellMVar, quantity: 1 }], "PREPAID");

    // Wait for real headless worker JVM to consume outbox events -> commerce_events -> daily_metrics
    await waitForDailyMetrics(2);

    const dbTotalsRaw = disposable(
      `SELECT json_build_object(
        'eligible', coalesce(sum(eligible_order_count),0),
        'prepaid', coalesce(sum(prepaid_order_count),0),
        'cod', coalesce(sum(cod_order_count),0),
        'gross', coalesce(sum(gross_sales_paise),0),
        'net', coalesce(sum(net_sales_paise),0),
        'captured', coalesce(sum(captured_payment_paise),0),
        'codCollected', coalesce(sum(cod_collected_paise),0)
      )::text FROM daily_metrics WHERE tenant_id='${kitTenant}' AND timezone='Asia/Kolkata';`,
    );
    const dbTotals = JSON.parse(dbTotalsRaw);
    assert(
      dbTotals.eligible === 2 && dbTotals.prepaid === 1 && dbTotals.cod === 1,
      `Expected 2 eligible (1 prepaid, 1 COD; pending excluded), got ${dbTotalsRaw}`,
    );
    assert(dbTotals.codCollected === 0, `COD due must not count as collected cash: ${dbTotalsRaw}`);

    await own.page.goto(`${origin}/analytics`);
    await own.page
      .getByRole("heading", { level: 1, name: "Analytics" })
      .waitFor({ timeout: 15000 });
    await own.page.getByTestId("kpi-eligibleOrders").waitFor({ timeout: 15000 });
    const eligibleUi = (await own.page.getByTestId("kpi-eligibleOrders").textContent())?.trim();
    assert(eligibleUi === "2", `Expected UI eligible orders '2', got '${eligibleUi}'`);

    const axePopulated = await runFiveTagAxe(own.page, "analytics-kpi-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f1-analytics-desktop.png"),
      fullPage: true,
    });
    await checkResponsiveWidths(
      own.page,
      "analytics-9f1",
      path.join(evidenceDir, "9f1-kpi-reporting-mobile.png"),
    );

    // Switch timezone to UTC and screenshot filters card
    await own.page.getByLabel("Reporting timezone").selectOption("UTC");
    await own.page
      .getByText(/\(UTC\)/)
      .first()
      .waitFor({ timeout: 15000 });
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f1-reporting-filters.png"),
      fullPage: false,
    });

    // Genuine empty historical window
    await own.page.getByLabel("Start date").fill("2025-01-01");
    await own.page.getByLabel("End date").fill("2025-01-07");
    await own.page.getByRole("button", { name: "Apply range" }).click();
    await own.page.getByText("No daily metrics for this period").waitFor({ timeout: 15000 });
    const emptyEligible = (await own.page.getByTestId("kpi-eligibleOrders").textContent())?.trim();
    assert(emptyEligible === "0", `Expected empty period '0', got '${emptyEligible}'`);
    const axeEmpty = await runFiveTagAxe(own.page, "analytics-empty-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9f1-empty-analytics.png"),
      fullPage: true,
    });

    // Verify inverted range blocked client-side
    await own.page.getByLabel("Start date").fill("2026-12-20");
    await own.page.getByLabel("End date").fill("2026-12-10");
    await own.page.getByRole("button", { name: "Apply range" }).click();
    await own.page
      .getByText(/Start date must be on or before end date/i)
      .waitFor({ timeout: 10000 });

    const storageLen = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Expected empty Web Storage, got ${storageLen}`);
    assert(
      own.consoleErrors.length === 0 && own.pageErrors.length === 0,
      `Owner console/page errors: ${own.consoleErrors.join("; ")} / ${own.pageErrors.join("; ")}`,
    );
    await own.context.close();

    // RBAC matrix for FINANCE_EXPORT analytics endpoint
    const rbacStatuses = {};
    for (const [role, expected] of Object.entries({
      finance: 200,
      manager: 403,
      fulfilment: 403,
      catalog: 403,
    })) {
      const ctx = await loginMerchantBrowser(browser, origin, emails[role], password);
      if (expected === 403) {
        await ctx.page.goto(`${origin}/analytics`);
        await ctx.page.getByText("Permission required").waitFor({ timeout: 15000 });
      }
      ctx.setAllowHttpError(true);
      const st = (await apiFetchInPage(ctx.page, "/merchant/analytics?timezone=UTC", kitTenant))
        .status;
      ctx.setAllowHttpError(false);
      await ctx.context.close();
      rbacStatuses[role] = st;
      assert(st === expected, `Analytics RBAC mismatch ${role}: expected ${expected}, got ${st}`);
    }

    // Loomcraft cross-tenant isolation
    const loom = await loginMerchantBrowser(browser, origin, emails.loomOwner, password);
    const loomRes = await apiFetchInPage(loom.page, "/merchant/analytics?timezone=UTC", loomTenant);
    assert(loomRes.status === 200, `Loomcraft analytics failed: ${loomRes.text}`);
    const loomData = JSON.parse(loomRes.text);
    assert(
      loomData.summary.eligibleOrderCount === 0 && loomData.summary.grossSalesPaise === 0,
      `Cross-tenant analytics leak: ${loomRes.text}`,
    );
    loom.setAllowHttpError(true);
    const idorStatus = (
      await apiFetchInPage(loom.page, "/merchant/analytics?timezone=UTC", kitTenant)
    ).status;
    loom.setAllowHttpError(false);
    assert(idorStatus === 403, `Expected Loomcraft X-Tenant-Id Kitroom 403, got ${idorStatus}`);
    await loom.context.close();

    const persistentAfter = analyticsPersistentSnapshot();
    assert(
      persistentBefore === persistentAfter,
      "Persistent Compose PostgreSQL mutated during 9F.1 acceptance!",
    );

    const summary = {
      marker: "LIVE_9F1_ANALYTICS_WORKSPACE_OK",
      dbTotals,
      uiEligibleOrders: eligibleUi,
      rbacStatuses,
      loomcraftEligibleOrders: loomData.summary.eligibleOrderCount,
      loomcraftKitroomIdorStatus: idorStatus,
      axeChecks: [axePopulated, axeEmpty],
      widthsChecked: widths,
      webStorageLength: storageLen,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9f1-analytics-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9F1_ANALYTICS_WORKSPACE_OK");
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
