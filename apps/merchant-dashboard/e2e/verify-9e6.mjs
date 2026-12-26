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
  storefrontRequest,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9e");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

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

async function placePrepaidOrderWithCoupon(shopper, variantId, couponCode, idempotencySuffix) {
  const addRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: "/api/v1/cart/items",
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    body: { variantId, quantity: 2, selections: [] },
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
    `Apply coupon failed (${couponRes.status}): ${couponRes.text}`,
  );
  const cartVersion = couponRes.json.version;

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
      cartVersion,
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
    extraHeaders: { "Idempotency-Key": `ord-9e6-${idempotencySuffix}` },
    body: { quoteId: quoteRes.json.quoteId },
  });
  assert(
    orderRes.status === 201 && orderRes.json?.orderId,
    `Place order failed (${orderRes.status}): ${orderRes.text}`,
  );
  return orderRes.json;
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9e6-${suffix}@commerceos.example`,
    manager: `mgr-9e6-${suffix}@commerceos.example`,
    finance: `fin-9e6-${suffix}@commerceos.example`,
    fulfilment: `ful-9e6-${suffix}@commerceos.example`,
    catalog: `cat-9e6-${suffix}@commerceos.example`,
    loomOwner: `loom-9e6-${suffix}@commerceos.example`,
  };
  const promoCode = `E6CL${suffix.slice(0, 4).toUpperCase()}`;

  let stack;
  let browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableOrdersStack({
      withMinio: true,
      withRazorpay: true,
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
    const kitLocId = disposable(
      `SELECT id FROM stock_locations WHERE tenant_id='${kitTenant}' AND active=true LIMIT 1;`,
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

    const shopper = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Priya Closure ${suffix}`,
      email: `priya.9e6.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });

    // Cross-checkpoint lifecycle: Coupon (9E.5) -> Order -> Capture -> Deliver + Invoice -> Return (9E.2) -> Receipt + Inspect (9E.3) -> Partial Refund + Credit Note PDF (9E.4) -> Customer Directory/Detail (9E.1)
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password);

    const createCouponRes = await apiFetchInPage(own.page, "/merchant/coupons", kitTenant, {
      method: "POST",
      body: {
        code: promoCode,
        name: "Closure Integrated ₹200 Off",
        discountType: "FIXED",
        discountAmountPaise: 20000,
        minSubtotalPaise: 100000,
        currency: "INR",
        validFrom: "2026-01-01T00:00:00Z",
        usageCap: 1,
        perCustomerCap: 1,
        appliesToAll: true,
        verifiedCustomerRequired: true,
        status: "ACTIVE",
        rules: [],
      },
    });
    assert(
      createCouponRes.status === 201,
      `Coupon create failed (${createCouponRes.status}): ${createCouponRes.text}`,
    );
    const coupon = JSON.parse(createCouponRes.text);

    const ord = await placePrepaidOrderWithCoupon(shopper, kitShellMVar, promoCode, suffix);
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
      items: [{ orderItemId, quantity: 2 }],
      action: "deliver",
    });

    const retRes = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: shopper.origin,
      method: "POST",
      requestPath: `/api/v1/account/returns/orders/${ord.orderId}`,
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      extraHeaders: { "Idempotency-Key": `ret-9e6-${suffix}` },
      body: {
        reason: "DEFECTIVE",
        requestedResolution: "REFUND",
        items: [{ orderItemId, quantity: 1 }],
      },
    });
    assert(retRes.status === 200 && retRes.json?.id, `Return create failed: ${retRes.text}`);
    const retId = retRes.json.id;
    const retItemId = retRes.json.items[0].id;

    const appRes = await apiFetchInPage(own.page, `/merchant/returns/${retId}/approve`, kitTenant, {
      method: "POST",
      body: { reason: "Approved for closure QC" },
    });
    assert(appRes.status === 200, `Return approve failed: ${appRes.text}`);

    const recRes = await apiFetchInPage(own.page, `/merchant/returns/${retId}/receive`, kitTenant, {
      method: "POST",
      body: {
        returnItemId: retItemId,
        stockLocationId: kitLocId,
        quantity: 1,
        operationKey: `recv-9e6-${suffix}`,
      },
    });
    assert(recRes.status === 200, `Return receive failed: ${recRes.text}`);

    const invBeforeInspect = disposable(
      `SELECT on_hand || '|' || quarantine FROM inventory_items WHERE variant_id='${kitShellMVar}';`,
    );
    assert(invBeforeInspect === "38|0", `Expected 38|0 before inspect, got ${invBeforeInspect}`);

    const inspRes = await apiFetchInPage(
      own.page,
      `/merchant/returns/${retId}/inspect`,
      kitTenant,
      {
        method: "POST",
        body: {
          returnItemId: retItemId,
          stockLocationId: kitLocId,
          restockQuantity: 0,
          quarantineQuantity: 1,
          reason: "Defective unit quarantined",
          operationKey: `insp-9e6-${suffix}`,
        },
      },
    );
    assert(inspRes.status === 200, `Return inspect failed: ${inspRes.text}`);

    const invAfterInspect = disposable(
      `SELECT on_hand || '|' || quarantine FROM inventory_items WHERE variant_id='${kitShellMVar}';`,
    );
    assert(invAfterInspect === "38|1", `Expected 38|1 after inspect, got ${invAfterInspect}`);

    const obligationsRes = await apiFetchInPage(
      own.page,
      `/merchant/orders/${ord.orderId}/refunds`,
      kitTenant,
    );
    assert(obligationsRes.status === 200, `Refund summary failed: ${obligationsRes.text}`);
    const refSummaryBefore = JSON.parse(obligationsRes.text);
    const refundAmount = Math.min(100000, refSummaryBefore.remainingRefundablePaise);
    const refRes = await apiFetchInPage(
      own.page,
      `/merchant/orders/${ord.orderId}/refunds`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `ref-9e6-${suffix}` },
        body: {
          refundChannel: "GATEWAY",
          amountPaise: refundAmount,
          reasonCode: "SERVICE_ADJUSTMENT",
          reason: "Integrated closure partial refund",
        },
      },
    );
    assert(refRes.status === 200, `Refund create failed (${refRes.status}): ${refRes.text}`);
    const refDetail = JSON.parse(refRes.text);

    // Check credit notes generated and PDF starts with %PDF-
    const cnRes = await apiFetchInPage(
      own.page,
      `/merchant/orders/${ord.orderId}/credit-notes`,
      kitTenant,
    );
    assert(cnRes.status === 200, `Credit notes list failed: ${cnRes.text}`);
    const cnList = JSON.parse(cnRes.text);
    const creditNotes = cnList.creditNotes ?? cnList.items ?? [];
    assert(creditNotes.length >= 1, `Expected >=1 credit note, got ${cnRes.text}`);
    const cnDetailRes = await apiFetchInPage(
      own.page,
      `/merchant/credit-notes/${creditNotes[0].id}`,
      kitTenant,
    );
    assert(cnDetailRes.status === 200, `Credit note detail failed: ${cnDetailRes.text}`);
    const cnDetail = JSON.parse(cnDetailRes.text);
    const pdfRes = await fetch(cnDetail.downloadUrl);
    const pdfBytes = Buffer.from(await pdfRes.arrayBuffer());
    assert(
      pdfRes.status === 200 && pdfBytes.subarray(0, 5).toString("utf8") === "%PDF-",
      `Expected valid credit note %PDF-, got status=${pdfRes.status}`,
    );

    // Archive coupon and assert historical order discount stays 20000 immutable!
    const archRes = await apiFetchInPage(own.page, `/merchant/coupons/${coupon.id}`, kitTenant, {
      method: "PATCH",
      extraHeaders: { "If-Match": `"${coupon.version}"` },
      body: { status: "ARCHIVED" },
    });
    assert(archRes.status === 200, `Archive coupon failed: ${archRes.text}`);

    // Inspect integrated OrderDetailPage (coupon discount + return + refund + credit note ALL live together!)
    await own.page.goto(`${origin}/orders/${ord.orderId}`);
    await own.page
      .getByRole("heading", { name: "Refunds & cumulative capacity" })
      .waitFor({ timeout: 15000 });
    await own.page
      .getByRole("heading", { name: "Credit notes & invoice reconciliation" })
      .waitFor({ timeout: 15000 });
    await own.page
      .getByText(/₹200\.00/)
      .first()
      .waitFor({ timeout: 15000 });
    const axeOrder = await runFiveTagAxe(own.page, "closure-order-detail-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9e6-post-purchase-closure-desktop.png"),
      fullPage: true,
    });
    await checkResponsiveWidths(
      own.page,
      "closure-order-detail",
      path.join(evidenceDir, "9e6-post-purchase-closure-mobile.png"),
    );

    await own.page.goto(`${origin}/customers`);
    await own.page
      .getByRole("heading", { level: 1, name: "Customers" })
      .waitFor({ timeout: 15000 });
    const axeCustomers = await runFiveTagAxe(own.page, "closure-customers-1440");

    await own.page.goto(`${origin}/returns`);
    await own.page.getByRole("heading", { level: 1, name: "Returns" }).waitFor({ timeout: 15000 });
    const axeReturns = await runFiveTagAxe(own.page, "closure-returns-1440");

    await own.page.goto(`${origin}/discounts`);
    await own.page
      .getByRole("heading", { level: 1, name: "Discounts & coupons" })
      .waitFor({ timeout: 15000 });
    const axeDiscounts = await runFiveTagAxe(own.page, "closure-discounts-1440");

    const paths = {
      customers: "/merchant/customers",
      privacy: "/merchant/privacy-requests",
      returns: "/merchant/returns",
      exchanges: "/merchant/exchanges",
      refunds: `/merchant/orders/${ord.orderId}/refunds`,
      creditNotes: `/merchant/orders/${ord.orderId}/credit-notes`,
      coupons: "/merchant/coupons",
    };
    const roleProbes = {};
    const ownerActual = {};
    own.setAllowHttpError(true);
    for (const [k, p] of Object.entries(paths)) {
      ownerActual[k] = (await apiFetchInPage(own.page, p, kitTenant)).status;
    }
    own.setAllowHttpError(false);
    roleProbes.owner = ownerActual;
    for (const [k, code] of Object.entries({
      customers: 200,
      privacy: 200,
      returns: 200,
      exchanges: 200,
      refunds: 200,
      creditNotes: 200,
      coupons: 200,
    })) {
      assert(
        ownerActual[k] === code,
        `RBAC mismatch role=owner path=${k}: expected ${code}, got ${ownerActual[k]}`,
      );
    }

    const storageLen = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Expected empty Web Storage, got ${storageLen}`);
    assert(
      own.consoleErrors.length === 0 && own.pageErrors.length === 0,
      `Owner console/page errors: ${own.consoleErrors.join("; ")} / ${own.pageErrors.join("; ")}`,
    );
    await own.context.close();

    // Remaining 4 roles RBAC matrix probe across all Phase 9E endpoints!
    for (const [roleKey, expected] of Object.entries({
      manager: {
        customers: 200,
        privacy: 200,
        returns: 200,
        exchanges: 200,
        refunds: 200,
        creditNotes: 200,
        coupons: 200,
      },
      finance: {
        customers: 403,
        privacy: 403,
        returns: 200,
        exchanges: 200,
        refunds: 200,
        creditNotes: 200,
        coupons: 403,
      },
      fulfilment: {
        customers: 403,
        privacy: 403,
        returns: 200,
        exchanges: 403,
        refunds: 403,
        creditNotes: 403,
        coupons: 403,
      },
      catalog: {
        customers: 403,
        privacy: 403,
        returns: 403,
        exchanges: 403,
        refunds: 403,
        creditNotes: 403,
        coupons: 403,
      },
    })) {
      const ctx = await loginMerchantBrowser(browser, origin, emails[roleKey], password);
      ctx.setAllowHttpError(true);
      const actual = {};
      for (const [k, p] of Object.entries(paths)) {
        actual[k] = (await apiFetchInPage(ctx.page, p, kitTenant)).status;
      }
      ctx.setAllowHttpError(false);
      await ctx.context.close();
      roleProbes[roleKey] = actual;
      for (const [k, code] of Object.entries(expected)) {
        assert(
          actual[k] === code,
          `RBAC mismatch role=${roleKey} path=${k}: expected ${code}, got ${actual[k]}`,
        );
      }
    }

    // Cross-tenant Loomcraft isolation probes (404 across every Phase 9E resource)
    const loom = await loginMerchantBrowser(browser, origin, emails.loomOwner, password);
    loom.setAllowHttpError(true);
    const crossTenant = {
      customer: (
        await apiFetchInPage(loom.page, `/merchant/customers/${shopper.customerId}`, loomTenant)
      ).status,
      returnReq: (await apiFetchInPage(loom.page, `/merchant/returns/${retId}`, loomTenant)).status,
      refund: (
        await apiFetchInPage(
          loom.page,
          `/merchant/refunds/${refDetail.refundId ?? refDetail.id}`,
          loomTenant,
        )
      ).status,
      creditNote: (
        await apiFetchInPage(loom.page, `/merchant/credit-notes/${creditNotes[0].id}`, loomTenant)
      ).status,
      coupon: (await apiFetchInPage(loom.page, `/merchant/coupons/${coupon.id}`, loomTenant))
        .status,
    };
    loom.setAllowHttpError(false);
    await loom.context.close();
    for (const [k, st] of Object.entries(crossTenant)) {
      assert(st === 404, `Cross-tenant isolation breach (${k}): expected 404, got ${st}`);
    }

    // Financial, coupon, inventory & audit SQL reconciliation on disposable DB
    const reconciliationRaw = disposable(
      `SELECT json_build_object(
        'orderDiscountPaise', (SELECT discount_paise FROM orders WHERE id='${ord.orderId}'),
        'capturedPaise', (SELECT coalesce(sum(amount_paise),0) FROM payment_transactions WHERE order_id='${ord.orderId}' AND type='CAPTURE'),
        'succeededRefundPaise', (SELECT coalesce(sum(amount_paise),0) FROM refunds WHERE order_id='${ord.orderId}' AND status='SUCCEEDED'),
        'couponRedeemedCounter', (SELECT redeemed_count FROM coupon_counters WHERE coupon_id='${coupon.id}' AND counter_scope='GLOBAL'),
        'couponRedeemedRows', (SELECT count(*) FROM coupon_redemptions WHERE coupon_id='${coupon.id}' AND state='REDEEMED'),
        'couponReservedCounter', (SELECT reserved_count FROM coupon_counters WHERE coupon_id='${coupon.id}' AND counter_scope='GLOBAL'),
        'negativeStockRows', (SELECT count(*) FROM inventory_items WHERE on_hand < 0 OR reserved < 0 OR allocated < 0 OR quarantine < 0),
        'variantOnHand', (SELECT on_hand FROM inventory_items WHERE variant_id='${kitShellMVar}'),
        'variantAllocated', (SELECT allocated FROM inventory_items WHERE variant_id='${kitShellMVar}'),
        'variantQuarantine', (SELECT quarantine FROM inventory_items WHERE variant_id='${kitShellMVar}'),
        'auditEvents', (SELECT count(*) FROM audit_logs WHERE tenant_id='${kitTenant}')
      )::text;`,
    );
    const recon = JSON.parse(reconciliationRaw);
    assert(
      recon.orderDiscountPaise === 20000,
      `Discount immutability broken: ${reconciliationRaw}`,
    );
    assert(
      recon.succeededRefundPaise === refundAmount,
      `Refund sum mismatch: ${reconciliationRaw}`,
    );
    assert(
      recon.succeededRefundPaise <= recon.capturedPaise,
      `Refund exceeded capture: ${reconciliationRaw}`,
    );
    assert(
      recon.couponRedeemedCounter === 1 &&
        recon.couponRedeemedRows === 1 &&
        recon.couponReservedCounter === 0,
      `Coupon counter drift: ${reconciliationRaw}`,
    );
    assert(recon.negativeStockRows === 0, `Negative inventory detected: ${reconciliationRaw}`);
    assert(
      recon.variantOnHand === 38 && recon.variantAllocated === 0 && recon.variantQuarantine === 1,
      `Inventory invariant broken: ${reconciliationRaw}`,
    );

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9E.6 closure acceptance!",
    );

    const summary = {
      marker: "LIVE_9E6_POST_PURCHASE_CLOSURE_OK",
      integratedOrder: {
        orderId: ord.orderId,
        promoCode,
        orderDiscountPaise: recon.orderDiscountPaise,
        refundAmountPaise: refundAmount,
        creditNoteCount: creditNotes.length,
        creditNotePdfMagic: "%PDF-",
        invBeforeInspect,
        invAfterInspect,
      },
      reconciliation: recon,
      rbacMatrix: roleProbes,
      crossTenantStatuses: crossTenant,
      axeChecks: [axeOrder, axeCustomers, axeReturns, axeDiscounts],
      widthsChecked: widths,
      webStorageLength: storageLen,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9e6-post-purchase-closure.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9E6_POST_PURCHASE_CLOSURE_OK");
    console.log(JSON.stringify(summary, null, 2));
  } finally {
    if (browser) await browser.close();
    if (stack?.server) await new Promise((resolve) => stack.server.close(resolve));
    if (stack?.mockRazorpay) await stack.mockRazorpay.close();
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
