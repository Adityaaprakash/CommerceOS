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
  createVerifiedShopper,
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

async function placeCodOrderWithCoupon(shopper, variantId, couponCode, idempotencySuffix) {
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
  if (couponRes.status !== 200 || couponRes.json?.coupon?.eligible === false) {
    return {
      couponStatus: couponRes.status,
      couponEligible: couponRes.json?.coupon?.eligible ?? false,
      couponRejection: couponRes.json?.coupon?.rejectionReason ?? null,
      couponText: couponRes.text,
    };
  }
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
      paymentMethod: "COD",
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
    extraHeaders: { "Idempotency-Key": `ord-cpn-${idempotencySuffix}` },
    body: { quoteId: quoteRes.json.quoteId },
  });
  assert(
    orderRes.status === 201 && orderRes.json?.orderId,
    `Place order failed: ${orderRes.status} ${orderRes.text}`,
  );
  return {
    couponStatus: 200,
    couponEligible: true,
    orderId: orderRes.json.orderId,
    orderNumber: orderRes.json.orderNumber,
  };
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9e5-${suffix}@commerceos.example`,
    finance: `fin-9e5-${suffix}@commerceos.example`,
    loomOwner: `loom-9e5-${suffix}@commerceos.example`,
  };
  const welcomeCode = `WLCM${suffix.slice(0, 4).toUpperCase()}`;
  const pctCode = `PCT${suffix.slice(0, 4).toUpperCase()}`;

  let stack;
  let browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableOrdersStack({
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
      `UPDATE inventory_items SET on_hand = 50, quarantine = 0 WHERE variant_id = '${kitShellMVar}';`,
    );

    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Store Owner");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Ops");
    await registerMerchantUser(apiOrigin, origin, emails.loomOwner, password, "Loom Owner");

    disposable(
      `UPDATE merchant_users SET verified_at = now()
       WHERE normalized_email IN ('${emails.owner}','${emails.finance}','${emails.loomOwner}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),
         CASE normalized_email WHEN '${emails.loomOwner}' THEN '${loomTenant}'::uuid ELSE '${kitTenant}'::uuid END,
         id,
         CASE normalized_email WHEN '${emails.finance}' THEN 'FINANCE' ELSE 'OWNER' END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users
       WHERE normalized_email IN ('${emails.owner}','${emails.finance}','${emails.loomOwner}');`,
    );

    const asha = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Asha Coupon ${suffix}`,
      email: `asha.cpn.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });
    const rohan = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Rohan Cap ${suffix}`,
      email: `rohan.cpn.${suffix}@commerceos.example`,
      password,
      phone: "9811122334",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });

    // 1. OWNER: Create FIXED coupon (WELCOME..., cap 1, verified customer required, ACTIVE) & PERCENTAGE DRAFT coupon via UI!
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password);
    await own.page.goto(`${origin}/discounts`);
    await own.page
      .getByRole("heading", { level: 1, name: "Discounts & coupons" })
      .waitFor({ timeout: 15000 });

    await own.page.getByRole("button", { name: "Create coupon" }).first().click();
    const dlg1 = own.page.getByRole("dialog", { name: "Create coupon" });
    await dlg1.getByLabel(/Coupon code/i).fill(welcomeCode);
    await dlg1.getByLabel(/Lifecycle status/i).selectOption("ACTIVE");
    await dlg1.getByLabel(/Display name/i).fill("Welcome ₹200 Off");
    await dlg1.getByLabel(/Fixed discount amount/i).fill("200.00");
    await dlg1.getByLabel(/Minimum subtotal/i).fill("1000.00");
    await dlg1.getByLabel(/Global usage cap/i).fill("1");
    await dlg1.getByLabel(/Per-customer cap/i).fill("1");
    await dlg1.getByLabel(/Valid from/i).fill("2026-01-01T00:00");
    await dlg1.evaluate((el) => {
      const scrollable = el.querySelector(".overflow-y-auto");
      if (scrollable) scrollable.scrollTop = 0;
    });
    const axeEditor = await runFiveTagAxe(own.page, "coupon-editor-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9e5-coupon-editor.png"),
      fullPage: false,
    });
    await dlg1.getByRole("button", { name: "Create coupon" }).click();
    await dlg1.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByRole("link", { name: welcomeCode }).waitFor({ timeout: 15000 });

    // Create percentage DRAFT coupon
    await own.page.getByRole("button", { name: "Create coupon" }).first().click();
    const dlg2 = own.page.getByRole("dialog", { name: "Create coupon" });
    await dlg2.getByLabel(/Coupon code/i).fill(pctCode);
    await dlg2.getByLabel(/Display name/i).fill("Seasonal 10% Off");
    await dlg2.getByLabel(/Discount type/i).selectOption("PERCENTAGE");
    await dlg2.getByLabel(/Percentage off/i).fill("10");
    await dlg2.getByLabel(/Max discount cap/i).fill("500.00");
    await dlg2.getByLabel(/Valid from/i).fill("2026-01-01T00:00");
    await dlg2.getByRole("button", { name: "Create coupon" }).click();
    await dlg2.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByRole("link", { name: pctCode }).waitFor({ timeout: 15000 });

    const axeList = await runFiveTagAxe(own.page, "discounts-list-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9e5-discounts-workspace.png"),
      fullPage: true,
    });
    await checkResponsiveWidths(
      own.page,
      "discounts-9e5",
      path.join(evidenceDir, "9e5-discounts-mobile.png"),
    );

    // Duplicate code rejection check
    own.setAllowHttpError(true);
    const dupRes = await apiFetchInPage(own.page, "/merchant/coupons", kitTenant, {
      method: "POST",
      body: {
        code: welcomeCode,
        name: "Duplicate",
        discountType: "FIXED",
        discountAmountPaise: 10000,
        currency: "INR",
        validFrom: "2026-01-01T00:00:00Z",
        status: "DRAFT",
      },
    });
    own.setAllowHttpError(false);
    assert(dupRes.status === 409, `Expected duplicate coupon 409, got ${dupRes.status}`);

    // Real checkout integration: Asha applies welcomeCode -> exact ₹200.00 discount!
    const ashaOrder = await placeCodOrderWithCoupon(asha, kitShellMVar, welcomeCode, suffix);
    assert(ashaOrder.couponStatus === 200, `Asha coupon failed: ${ashaOrder.couponText}`);
    const savedDiscount = Number(
      disposable(`SELECT discount_paise FROM orders WHERE id='${ashaOrder.orderId}';`),
    );
    assert(savedDiscount === 20000, `Expected order discount 20000 paise, got ${savedDiscount}`);

    // Second shopper Rohan tries same capped-at-1 coupon -> rejected!
    const rohanAttempt = await placeCodOrderWithCoupon(
      rohan,
      kitShellMVar,
      welcomeCode,
      `${suffix}-2`,
    );
    assert(
      rohanAttempt.couponStatus !== 200 || rohanAttempt.couponEligible === false,
      `Expected Rohan cap-1 rejection, got eligible=true`,
    );

    // Check authoritative usage counters on CouponDetailPage!
    const welcomeId = disposable(
      `SELECT id FROM coupons WHERE tenant_id='${kitTenant}' AND normalized_code='${welcomeCode}' LIMIT 1;`,
    );
    await own.page.goto(`${origin}/discounts/${welcomeId}`);
    await own.page
      .getByRole("heading", { level: 1, name: welcomeCode })
      .waitFor({ timeout: 15000 });
    const detailText = await own.page.locator("main").innerText();
    assert(
      detailText.includes("Redeemed") && detailText.includes("Remaining ordinary cap"),
      "Missing authoritative usage counter cards",
    );
    const axeDetail = await runFiveTagAxe(own.page, "coupon-detail-1440");
    await own.page.screenshot({
      path: path.join(evidenceDir, "9e5-coupon-usage.png"),
      fullPage: true,
    });

    // Verify stale ETag 412 conflict check on PATCH
    own.setAllowHttpError(true);
    const stalePatch = await apiFetchInPage(own.page, `/merchant/coupons/${welcomeId}`, kitTenant, {
      method: "PATCH",
      extraHeaders: { "If-Match": '"999"' },
      body: { name: "Stale update" },
    });
    own.setAllowHttpError(false);
    assert(stalePatch.status === 412, `Expected stale If-Match 412, got ${stalePatch.status}`);

    // Edit welcomeCode name via UI -> verify historical order discount stays 20000 immutable!
    await own.page.getByRole("button", { name: "Edit coupon" }).click();
    const editDlg = own.page.getByRole("dialog", {
      name: new RegExp(`Edit coupon ${welcomeCode}`),
    });
    await editDlg.getByLabel(/Display name/i).fill("Welcome ₹200 Off (Renamed)");
    await editDlg.getByRole("button", { name: "Save changes" }).click();
    await editDlg.waitFor({ state: "hidden", timeout: 15000 });
    await own.page.getByText(/Coupon updated/i).waitFor({ timeout: 15000 });
    const savedDiscountAfterEdit = Number(
      disposable(`SELECT discount_paise FROM orders WHERE id='${ashaOrder.orderId}';`),
    );
    assert(
      savedDiscountAfterEdit === 20000,
      `Coupon edit mutated historical order discount: ${savedDiscountAfterEdit}`,
    );

    // Archive welcomeCode -> immutable record!
    await own.page.getByRole("button", { name: "Archive coupon" }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Archive coupon" }).click();
    await own.page.getByText(/Immutable historical record/i).waitFor({ timeout: 15000 });
    const archivedVersion = Number(
      disposable(`SELECT version FROM coupons WHERE id='${welcomeId}';`),
    );
    own.setAllowHttpError(true);
    const archivedMutate = await apiFetchInPage(
      own.page,
      `/merchant/coupons/${welcomeId}`,
      kitTenant,
      {
        method: "PATCH",
        extraHeaders: { "If-Match": `"${archivedVersion}"` },
        body: { name: "Try mutate archived" },
      },
    );
    own.setAllowHttpError(false);
    assert(
      archivedMutate.status >= 400,
      `Expected archived mutation rejection, got ${archivedMutate.status}`,
    );

    const storageLen = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Expected empty Web Storage, got ${storageLen}`);
    assert(
      own.consoleErrors.length === 0 && own.pageErrors.length === 0,
      `Owner console/page errors: ${own.consoleErrors.join("; ")} / ${own.pageErrors.join("; ")}`,
    );
    await own.context.close();

    // 2. FINANCE without COUPON_MANAGE: nav hidden, route blocked, API 403
    const fin = await loginMerchantBrowser(browser, origin, emails.finance, password);
    await fin.page.goto(`${origin}/discounts`);
    await fin.page.getByText("Permission required").waitFor({ timeout: 15000 });
    fin.setAllowHttpError(true);
    const finGet = await apiFetchInPage(fin.page, "/merchant/coupons", kitTenant);
    const finPost = await apiFetchInPage(fin.page, "/merchant/coupons", kitTenant, {
      method: "POST",
      body: {
        code: `DENY${suffix.slice(0, 4).toUpperCase()}`,
        name: "Unauthorized",
        discountType: "FIXED",
        discountAmountPaise: 5000,
        currency: "INR",
        validFrom: "2026-01-01T00:00:00Z",
        status: "DRAFT",
      },
    });
    fin.setAllowHttpError(false);
    assert(
      finGet.status === 403 && finPost.status === 403,
      `Expected FINANCE 403 on coupons, got ${finGet.status}/${finPost.status}`,
    );
    await fin.context.close();

    // 3. Cross-tenant Loomcraft isolation: 404 on Kitroom coupon
    const loom = await loginMerchantBrowser(browser, origin, emails.loomOwner, password);
    loom.setAllowHttpError(true);
    const crossGet = await apiFetchInPage(loom.page, `/merchant/coupons/${welcomeId}`, loomTenant);
    loom.setAllowHttpError(false);
    assert(
      crossGet.status === 404,
      `Expected Loomcraft 404 on Kitroom coupon, got ${crossGet.status}`,
    );
    await loom.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9E.5 acceptance!",
    );

    const summary = {
      marker: "LIVE_9E5_COUPONS_PROMOTIONS_OK",
      coupons: {
        welcomeCode,
        pctCode,
        duplicateStatus: dupRes.status,
        stalePatchStatus: stalePatch.status,
        archivedMutateStatus: archivedMutate.status,
        ashaOrderDiscountPaise: savedDiscount,
        ashaOrderDiscountAfterEditPaise: savedDiscountAfterEdit,
        rohanCapRejectedStatus: rohanAttempt.couponStatus,
        rohanCapRejectedEligible: rohanAttempt.couponEligible ?? false,
        rohanCapRejectionReason: rohanAttempt.couponRejection ?? null,
      },
      rbac: {
        financeStatuses: [finGet.status, finPost.status],
        crossTenantStatus: crossGet.status,
      },
      axeChecks: [axeEditor, axeList, axeDetail],
      widthsChecked: widths,
      webStorageLength: storageLen,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9e5-coupons-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9E5_COUPONS_PROMOTIONS_OK");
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
