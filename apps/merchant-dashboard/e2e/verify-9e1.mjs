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
  storefrontRequest,
  storefrontPort,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9e");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

async function createVerifiedShopper({
  apiOrigin,
  base64Secret,
  tenantHost,
  tenantSlug,
  displayName,
  email,
  password,
  phone,
  marketingConsent = true,
  address = {
    recipientName: displayName,
    phone,
    line1: "42 MG Road",
    line2: "Indiranagar",
    city: "Bengaluru",
    stateCode: "KA",
    postalCode: "560001",
    country: "IN",
  },
}) {
  const origin = `http://${tenantHost}:${storefrontPort}`;
  const cookieMap = new Map();

  let csrfRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "GET",
    requestPath: "/api/v1/auth/csrf",
    cookieMap,
  });
  assert(
    csrfRes.status === 200 && csrfRes.json?.csrfToken,
    `Initial CSRF failed: ${csrfRes.status}`,
  );

  const regRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "POST",
    requestPath: "/api/v1/auth/register",
    cookieMap,
    csrfToken: csrfRes.json.csrfToken,
    body: { displayName, email, password },
  });
  assert(regRes.status === 202, `Shopper register failed (${regRes.status}): ${regRes.text}`);

  disposable(
    `UPDATE shopper_identities si SET verified_at = now()
     FROM tenants t
     WHERE si.tenant_id = t.id AND t.slug = '${tenantSlug}' AND si.normalized_email = '${email.toLowerCase()}';`,
  );

  const loginRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "POST",
    requestPath: "/api/v1/auth/login",
    cookieMap,
    csrfToken: csrfRes.json.csrfToken,
    body: { email, password },
  });
  assert(loginRes.status === 200, `Shopper login failed (${loginRes.status}): ${loginRes.text}`);

  csrfRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "GET",
    requestPath: "/api/v1/auth/csrf",
    cookieMap,
  });
  assert(csrfRes.status === 200 && csrfRes.json?.csrfToken, "Post-login CSRF failed");
  const csrfToken = csrfRes.json.csrfToken;

  const profileRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "GET",
    requestPath: "/api/v1/account/profile",
    cookieMap,
  });
  assert(
    profileRes.status === 200 && profileRes.json?.id,
    `Get profile failed: ${profileRes.text}`,
  );
  const customerId = profileRes.json.id;

  const patchRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "PATCH",
    requestPath: "/api/v1/account/profile",
    cookieMap,
    csrfToken,
    extraHeaders: { "If-Match": String(profileRes.json.version) },
    body: { displayName, phone, marketingConsent },
  });
  assert(patchRes.status === 200, `Patch profile failed (${patchRes.status}): ${patchRes.text}`);

  const addrRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "POST",
    requestPath: "/api/v1/account/addresses",
    cookieMap,
    csrfToken,
    body: address,
  });
  assert(
    addrRes.status === 201 && addrRes.json?.id,
    `Create address failed (${addrRes.status}): ${addrRes.text}`,
  );

  return {
    customerId,
    addressId: addrRes.json.id,
    origin,
    cookieMap,
    csrfToken,
    tenantHost,
    apiOrigin,
    base64Secret,
  };
}

async function placeShopperOrder(shopper, items, paymentMethod = "COD") {
  let cartVersion = 0;
  for (const item of items) {
    const addRes = await storefrontRequest({
      apiOrigin: shopper.apiOrigin,
      base64Secret: shopper.base64Secret,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/cart/items",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: {
        variantId: item.variantId,
        quantity: item.quantity,
        selections: item.selections ?? [],
      },
    });
    assert(
      addRes.status === 200 && addRes.json?.version >= 1,
      `Shopper cart failed: ${addRes.text}`,
    );
    cartVersion = addRes.json.version;
  }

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
      paymentMethod,
    },
  });
  assert(
    quoteRes.status === 200 && quoteRes.json?.quoteId,
    `Shopper quote failed: ${quoteRes.text}`,
  );

  const orderRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: "/api/v1/checkout/orders",
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    extraHeaders: { "Idempotency-Key": `e2e-acct-ord-${crypto.randomUUID()}` },
    body: { quoteId: quoteRes.json.quoteId },
  });
  assert(
    orderRes.status === 201 && orderRes.json?.orderId,
    `Shopper order failed: ${orderRes.text}`,
  );
  return orderRes.json;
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

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9e1-${suffix}@commerceos.example`,
    manager: `mgr-9e1-${suffix}@commerceos.example`,
    finance: `fin-9e1-${suffix}@commerceos.example`,
    fulfilment: `ful-9e1-${suffix}@commerceos.example`,
    catalog: `cat-9e1-${suffix}@commerceos.example`,
  };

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
    const kitSockVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-EMCP-ONE' LIMIT 1;`,
    );
    const kitShortsVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-TWMS-M' LIMIT 1;`,
    );
    const loomApronVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='loomcraft' AND pv.sku='LC-IWUA-ONE' LIMIT 1;`,
    );

    const ashaName = `Asha Active ${suffix}`;
    const ashaEmail = `asha.active.${suffix}@commerceos.example`;
    const vikramName = `Vikram Erase ${suffix}`;
    const vikramEmail = `vikram.erase.${suffix}@commerceos.example`;
    const meeraName = `Meera Loom ${suffix}`;
    const meeraEmail = `meera.loom.${suffix}@commerceos.example`;

    // 1. Registered active Kitroom customer (2 real orders)
    const asha = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: ashaName,
      email: ashaEmail,
      password,
      phone: "9876543210",
    });
    const ashaOrder1 = await placeShopperOrder(
      asha,
      [{ variantId: kitSockVar, quantity: 1 }],
      "COD",
    );
    const ashaOrder2 = await placeShopperOrder(
      asha,
      [{ variantId: kitShortsVar, quantity: 1 }],
      "PREPAID",
    );

    // 2. Registered Kitroom customer submitting DELETE DPDP privacy request (1 order)
    const vikram = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: vikramName,
      email: vikramEmail,
      password,
      phone: "9811122334",
    });
    const vikramOrder = await placeShopperOrder(
      vikram,
      [{ variantId: kitSockVar, quantity: 1 }],
      "COD",
    );

    const privRes = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: vikram.origin,
      method: "POST",
      requestPath: "/api/v1/account/privacy-requests",
      cookieMap: vikram.cookieMap,
      csrfToken: vikram.csrfToken,
      body: {
        type: "DELETE",
        operationKey: `del-vikram-${suffix}`,
      },
    });
    assert(privRes.status === 201 && privRes.json?.id, `Privacy submit failed: ${privRes.text}`);

    // 3. Kitroom guest checkout order (never creates customer directory row)
    const guestOrder = await placeGuestOrder({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      items: [{ variantId: kitSockVar, quantity: 1 }],
      paymentMethod: "COD",
      contactEmail: `guest.only.${suffix}@commerceos.example`,
      contactPhone: "9822233445",
    });

    // 4. Registered Loomcraft customer (tenant isolation boundary)
    const loomCustomer = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "loomcraft.commerceos.local",
      tenantSlug: "loomcraft",
      displayName: meeraName,
      email: meeraEmail,
      password,
      phone: "9844455667",
    });
    const loomOrder = await placeShopperOrder(
      loomCustomer,
      [{ variantId: loomApronVar, quantity: 1 }],
      "COD",
    );

    // 5. Provision 5 merchant roles
    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Store Owner");
    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Ops Manager");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance Lead");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Fulfilment Staff");
    await registerMerchantUser(apiOrigin, origin, emails.catalog, password, "Catalog Editor");

    disposable(
      `UPDATE merchant_users SET verified_at = now()
       WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}','${emails.fulfilment}','${emails.catalog}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.manager}' THEN 'MANAGER'
           WHEN '${emails.finance}' THEN 'FINANCE'
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           ELSE 'CATALOG'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.finance}','${emails.fulfilment}','${emails.catalog}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email='${emails.owner}';`,
    );

    browser = await chromium.launch({ headless: true });

    // 6. RBAC negative boundary checks for FINANCE, FULFILMENT & CATALOG
    const roleApiMatrix = {};
    for (const [roleName, roleEmail] of [
      ["finance", emails.finance],
      ["fulfilment", emails.fulfilment],
      ["catalog", emails.catalog],
    ]) {
      const s = await loginMerchantBrowser(browser, origin, roleEmail, password);
      const nav = s.page.getByRole("navigation", { name: /merchant workspace navigation/i });
      assert(
        (await nav.getByRole("link", { name: "Customers" }).count()) === 0,
        `${roleName} saw Customers nav`,
      );
      await s.page.goto(`${origin}/customers`);
      await s.page.getByText("Permission required").waitFor();
      s.setAllowHttpError(true);
      const listCustRes = await apiFetchInPage(s.page, "/merchant/customers", kitTenant);
      const listPrivRes = await apiFetchInPage(s.page, "/merchant/privacy-requests", kitTenant);
      const filtOrdRes = await apiFetchInPage(
        s.page,
        `/merchant/orders?customerId=${asha.customerId}`,
        kitTenant,
      );
      s.setAllowHttpError(false);
      assert(
        listCustRes.status === 403,
        `${roleName} /merchant/customers expected 403, got ${listCustRes.status}`,
      );
      assert(
        listPrivRes.status === 403,
        `${roleName} /merchant/privacy-requests expected 403, got ${listPrivRes.status}`,
      );
      assert(
        filtOrdRes.status === 403,
        `${roleName} /merchant/orders?customerId expected 403, got ${filtOrdRes.status}`,
      );
      roleApiMatrix[roleName] = {
        customers: listCustRes.status,
        privacyRequests: listPrivRes.status,
        customerOrders: filtOrdRes.status,
      };
      assert(
        s.consoleErrors.length === 0 && s.pageErrors.length === 0,
        `${roleName} console errors`,
      );
      await s.context.close();
    }

    // 7. Single-workspace MANAGER read/access confirmation
    const mgr = await loginMerchantBrowser(browser, origin, emails.manager, password);
    await mgr.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Customers" })
      .click();
    await mgr.page.getByRole("heading", { level: 1, name: "Customers" }).waitFor();
    await mgr.page.getByText(ashaName).waitFor();
    await mgr.page.getByText(`a***@commerceos.example`).first().waitFor();
    assert((await mgr.page.getByText(meeraName).count()) === 0, "MANAGER saw Loomcraft customer");
    assert(mgr.consoleErrors.length === 0 && mgr.pageErrors.length === 0, "MANAGER console errors");
    await mgr.context.close();

    // 8. Multi-workspace OWNER journey: search, zero PII in URL, detail, DPDP erasure, anonymized inspection, axe & 8/8 viewports
    const owner = await loginMerchantBrowser(browser, origin, emails.owner, password, /kitroom/i);
    await owner.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Customers" })
      .click();
    await owner.page.getByRole("heading", { level: 1, name: "Customers" }).waitFor();
    await owner.page.getByText(ashaName).waitFor();
    await owner.page.getByText(vikramName).waitFor();

    // Unmasked email must never appear in list directory DOM
    assert((await owner.page.getByText(ashaEmail).count()) === 0, "List exposed unmasked email");
    assert(
      (await owner.page.getByText("******3210").count()) >= 1,
      "List did not show masked phone",
    );

    const axeChecks = [];
    axeChecks.push(await runFiveTagAxe(owner.page, "customers-directory-1440"));
    await owner.page.screenshot({
      path: path.join(evidenceDir, "9e1-customers-directory.png"),
      fullPage: true,
    });

    // Short search validation (<3 chars) does not pollute URL or succeed against API
    const searchInput = owner.page.getByPlaceholder(/Search name \(3\+\)/i);
    await searchInput.fill("as");
    await owner.page.getByText(/Search needs at least 3 characters/i).waitFor();

    // Search guest email -> 0 customer matches (guest order separation)
    await searchInput.fill(`guest.only.${suffix}@commerceos.example`);
    await owner.page.getByText("No matching customers").waitFor();
    assert(!owner.page.url().includes("guest.only"), "Search PII leaked into browser URL");

    // Search last 4 phone digits -> isolates Asha without URL PII
    await searchInput.fill("3210");
    await owner.page.getByText(ashaName).waitFor();
    assert((await owner.page.getByText(vikramName).count()) === 0, "Search 3210 included Vikram");
    assert(!owner.page.url().includes("3210"), "Phone digits leaked into browser URL");

    await owner.page.getByRole("button", { name: "Clear search" }).click();
    await owner.page.getByText(vikramName).waitFor();

    // Open active customer detail (Asha)
    await owner.page
      .locator("tr", { hasText: ashaName })
      .getByRole("link", { name: "View profile" })
      .click();
    await owner.page.getByRole("heading", { level: 1, name: ashaName }).waitFor();
    await owner.page.getByText(ashaEmail).waitFor();
    await owner.page.getByText("9876543210").waitFor();
    await owner.page.getByText(ashaOrder1.orderNumber).waitFor();
    await owner.page.getByText(ashaOrder2.orderNumber).waitFor();
    assert(
      (await owner.page.getByText(guestOrder.orderNumber).count()) === 0,
      "Guest order appeared in Asha history",
    );
    axeChecks.push(await runFiveTagAxe(owner.page, "customer-detail-active-1440"));
    await owner.page.screenshot({
      path: path.join(evidenceDir, "9e1-customer-detail-active.png"),
      fullPage: true,
    });

    // Return to Customers & complete Vikram's DELETE DPDP privacy request
    await owner.page.getByRole("link", { name: "Back to customers" }).click();
    await owner.page.getByRole("heading", { level: 1, name: "Customers" }).waitFor();

    const deleteRow = owner.page.locator("tr", { hasText: privRes.json.id.slice(0, 8) });
    await deleteRow.getByRole("button", { name: "Complete erasure" }).click();
    const dialog = owner.page.getByRole("dialog");
    await dialog.getByText(/Irreversible customer anonymization/i).waitFor();
    await dialog.getByRole("button", { name: "Confirm erasure" }).click();
    await owner.page.getByText(/Privacy request updated/i).waitFor();

    // Post-erasure searches for old email & unique name return 0 matches
    await owner.page.getByPlaceholder(/Search name \(3\+\)/i).fill(vikramEmail);
    await owner.page.getByText("No matching customers").waitFor();
    await owner.page.getByPlaceholder(/Search name \(3\+\)/i).fill(`Erase ${suffix}`);
    await owner.page.getByText("No matching customers").waitFor();
    await owner.page.getByRole("button", { name: "Clear search" }).click();

    // Open erased customer profile from privacy table Subject link
    await owner.page
      .locator("tr", { hasText: privRes.json.id.slice(0, 8) })
      .getByRole("link", { name: /Subject /i })
      .click();
    await owner.page.getByRole("heading", { level: 1, name: "Deleted Customer" }).waitFor();
    await owner.page.getByText(/Customer anonymized under DPDP erasure/i).waitFor();
    await owner.page.getByText(/Historical order links removed on erasure/i).waitFor();
    assert((await owner.page.getByText(vikramEmail).count()) === 0, "Erased email still displayed");
    assert(
      (await owner.page.getByText("9811122334").count()) === 0,
      "Erased phone still displayed",
    );
    axeChecks.push(await runFiveTagAxe(owner.page, "customer-detail-anonymized-1440"));
    await owner.page.screenshot({
      path: path.join(evidenceDir, "9e1-customer-detail-anonymized.png"),
      fullPage: true,
    });

    // Check Vikram's archived order detail STILL shows anonymized snapshot cleanly
    await owner.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Orders" })
      .click();
    await owner.page.getByRole("link", { name: vikramOrder.orderNumber }).click();
    await owner.page.getByText(/Customer personal details have been anonymized/i).waitFor();

    // Navigate back to /customers and verify 8/8 responsive viewports + mobile 390px axe
    await owner.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Customers" })
      .click();
    await owner.page.getByRole("heading", { level: 1, name: "Customers" }).waitFor();
    const overflowWidths = [];
    for (const width of widths) {
      await owner.page.setViewportSize({ width, height: 900 });
      await owner.page.waitForTimeout(150);
      const overflows = await owner.page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth + 1,
      );
      if (overflows) overflowWidths.push(width);
      if (width === 390) {
        axeChecks.push(await runFiveTagAxe(owner.page, "customers-mobile-390"));
        await owner.page.screenshot({
          path: path.join(evidenceDir, "9e1-customers-mobile.png"),
          fullPage: true,
        });
      }
    }
    assert(
      overflowWidths.length === 0,
      `Horizontal overflow at widths: ${overflowWidths.join(", ")}`,
    );
    await owner.page.setViewportSize({ width: 1440, height: 900 });

    // Switch workspace -> Loomcraft Goods and verify cross-tenant customer + API isolation
    await owner.page
      .locator("tr", { hasText: ashaName })
      .getByRole("link", { name: "View profile" })
      .click();
    await owner.page.getByRole("heading", { level: 1, name: ashaName }).waitFor();

    await owner.page.getByRole("button", { name: /switch workspace/i }).click();
    await owner.page.getByRole("menuitemradio", { name: /loomcraft goods/i }).click();
    await owner.page.getByRole("heading", { level: 1, name: "Customers" }).waitFor();
    await owner.page.getByText(meeraName).waitFor();
    assert(
      (await owner.page.getByText(ashaName).count()) === 0,
      "Kitroom customer leaked into Loomcraft",
    );
    assert(
      (await owner.page.getByText(loomOrder.orderNumber).count()) === 0,
      "Unexpected order leak in list",
    );

    owner.setAllowHttpError(true);
    const crossCustomerRes = await apiFetchInPage(
      owner.page,
      `/merchant/customers/${asha.customerId}`,
      loomTenant,
    );
    owner.setAllowHttpError(false);
    assert(
      crossCustomerRes.status === 404,
      `Cross-tenant customer probe expected 404, got ${crossCustomerRes.status}`,
    );

    await owner.page.screenshot({
      path: path.join(evidenceDir, "9e1-loomcraft-customers.png"),
      fullPage: true,
    });

    const webStorageLen = await owner.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(webStorageLen === 0, `Expected empty web storage, got ${webStorageLen}`);
    assert(
      owner.consoleErrors.length === 0 && owner.pageErrors.length === 0,
      "OWNER console errors",
    );
    await owner.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9E.1 acceptance!",
    );

    const verification = {
      marker: "LIVE_9E1_CUSTOMER_WORKSPACE_OK",
      roleApiMatrix,
      ashaOrderNumbers: [ashaOrder1.orderNumber, ashaOrder2.orderNumber],
      vikramOrderNumber: vikramOrder.orderNumber,
      guestOrderExcludedFromDirectory: guestOrder.orderNumber,
      crossTenantCustomerProbeStatus: crossCustomerRes.status,
      webStorageLen,
      axeChecks,
      widthsChecked: widths,
      overflowWidths,
      persistentBefore,
      persistentAfter,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9e1-customers-verification.json"),
      `${JSON.stringify(verification, null, 2)}\n`,
    );
    console.log("LIVE_9E1_CUSTOMER_WORKSPACE_OK");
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
