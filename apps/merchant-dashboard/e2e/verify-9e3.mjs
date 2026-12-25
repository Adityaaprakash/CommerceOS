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
  fulfilOrderViaMerchantApi,
  placeShopperOrder,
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
    if (hasOverflow) {
      overflowWidths.push(`${label}@${width}`);
    }
    if (width === 390 && mobileScreenshotPath) {
      await page.evaluate(() => window.scrollTo(0, 0));
      await page.screenshot({ path: mobileScreenshotPath, fullPage: true });
    }
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  assert(overflowWidths.length === 0, `Horizontal overflow detected: ${overflowWidths.join(", ")}`);
  return overflowWidths;
}

function readVariantInv(variantId) {
  const row = disposable(
    `SELECT COALESCE(sum(on_hand),0) || '|' || COALESCE(sum(reserved),0) || '|' || COALESCE(sum(allocated),0) || '|' || COALESCE(sum(quarantine),0)
     FROM inventory_items WHERE variant_id='${variantId}';`,
  );
  const [onHand, reserved, allocated, quarantine] = row.split("|").map(Number);
  return { onHand, reserved, allocated, quarantine };
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `own-9e3-${suffix}@commerceos.example`,
    manager: `mgr-9e3-${suffix}@commerceos.example`,
    fulfilment: `ful-9e3-${suffix}@commerceos.example`,
    finance: `fin-9e3-${suffix}@commerceos.example`,
    catalog: `cat-9e3-${suffix}@commerceos.example`,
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
    assert(base64Secret, "Missing COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET");

    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const shellInfo = disposable(
      `SELECT pv.id || '|' || pv.product_id || '|' || pv.price_paise
       FROM product_variants pv
       JOIN tenants t ON t.id=pv.tenant_id
       WHERE t.slug='kitroom' AND pv.sku='KR-MTSJ-M'
       LIMIT 1;`,
    );
    const [kitShellMVar, shellProdId, shellPriceRaw] = shellInfo.split("|");
    const shellPricePaise = Number(shellPriceRaw);
    assert(kitShellMVar && shellProdId && shellPricePaise > 0, "Missing KR-MTSJ-M seed variant");

    const siblingRows = disposable(
      `SELECT pv.id || '|' || pv.sku || '|' || pv.version
       FROM product_variants pv
       WHERE pv.product_id = '${shellProdId}'
         AND pv.active = true
         AND pv.id <> '${kitShellMVar}'
       ORDER BY pv.sku;`,
    )
      .split(/\r?\n/)
      .filter(Boolean)
      .map((r) => {
        const [id, sku, version] = r.split("|");
        return { id, sku, version: Number(version) };
      });
    assert(
      siblingRows.length >= 2,
      `Expected 2 sibling variants for KR-MTSJ-M, got ${siblingRows.length}`,
    );
    const replSuccessVar = siblingRows[0];
    const replFallbackVar = siblingRows[1];

    const kitTopVar = disposable(
      `SELECT pv.id FROM product_variants pv JOIN tenants t ON t.id=pv.tenant_id WHERE t.slug='kitroom' AND pv.sku='KR-ATKT-M' LIMIT 1;`,
    );
    const addonNumId = disposable(
      `SELECT a.id FROM addon_definitions a JOIN tenants t ON t.id=a.tenant_id WHERE t.slug='kitroom' AND a.code='print_number' LIMIT 1;`,
    );

    // Ensure plentiful inventory on seeded source & sibling variants cleanly
    disposable(
      `UPDATE inventory_items
       SET on_hand = 100, quarantine = 0
       WHERE variant_id IN ('${kitShellMVar}','${replSuccessVar.id}','${replFallbackVar.id}','${kitTopVar}');`,
    );

    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Store Owner");
    await registerMerchantUser(apiOrigin, origin, emails.manager, password, "Ops Manager");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Fulfilment Ops");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Finance View");
    await registerMerchantUser(apiOrigin, origin, emails.catalog, password, "Catalog Role");

    disposable(
      `UPDATE merchant_users SET verified_at = now()
       WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.fulfilment}','${emails.finance}','${emails.catalog}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.manager}' THEN 'MANAGER'
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           WHEN '${emails.finance}' THEN 'FINANCE'
           ELSE 'CATALOG'
         END,
         '{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email IN ('${emails.owner}','${emails.manager}','${emails.fulfilment}','${emails.finance}','${emails.catalog}');`,
    );

    const asha = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Asha Exchange ${suffix}`,
      email: `asha.exch.${suffix}@commerceos.example`,
      password,
      phone: "9876543210",
      runSql: disposable,
    });
    const rohan = await createVerifiedShopper({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      tenantSlug: "kitroom",
      displayName: `Rohan Rto ${suffix}`,
      email: `rohan.rto.${suffix}@commerceos.example`,
      password,
      phone: "9811122334",
      runSql: disposable,
    });

    browser = await chromium.launch({ headless: true });

    // Owner/setup browser fulfills & approves initial returns
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password);

    // Align seeded sibling variants (KR-MTSJ-L, KR-MTSJ-SLATE-M) via real If-Match PATCH to match KR-MTSJ-M pricePaise
    for (const targetVar of [replSuccessVar, replFallbackVar]) {
      const patchRes = await apiFetchInPage(
        own.page,
        `/merchant/products/${shellProdId}/variants/${targetVar.id}`,
        kitTenant,
        {
          method: "PATCH",
          extraHeaders: { "If-Match": `"${targetVar.version}"` },
          body: { pricePaise: shellPricePaise },
        },
      );
      assert(
        patchRes.status === 200,
        `Failed aligning equal-price variant ${targetVar.sku}: ${patchRes.status} ${patchRes.text}`,
      );
    }

    // Order A (Standard EXCHANGE qty 2 -> split restock 1 + quarantine 1 -> ReplacementCreated!)
    const ordA = await placeShopperOrder(asha, [{ variantId: kitShellMVar, quantity: 2 }], "COD");
    const ordAItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordA.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordA.orderId,
      items: [{ orderItemId: ordAItemId, quantity: 2 }],
      action: "deliver",
    });
    const retStdCreate = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: asha.origin,
      method: "POST",
      requestPath: `/api/v1/account/returns/orders/${ordA.orderId}`,
      cookieMap: asha.cookieMap,
      csrfToken: asha.csrfToken,
      extraHeaders: { "Idempotency-Key": `ret-std-${suffix}` },
      body: {
        reason: "DEFECTIVE",
        requestedResolution: "EXCHANGE",
        items: [{ orderItemId: ordAItemId, quantity: 2 }],
      },
    });
    assert(
      retStdCreate.status === 200 && retStdCreate.json?.id,
      `retStd failed: ${retStdCreate.text}`,
    );
    const retStdId = retStdCreate.json.id;
    const apprStd = await apiFetchInPage(
      own.page,
      `/merchant/returns/${retStdId}/approve`,
      kitTenant,
      {
        method: "POST",
        body: { reason: "Exchange authorized pending intake inspection" },
      },
    );
    assert(apprStd.status === 200, `Approve retStd failed: ${apprStd.text}`);

    // Order B (Customized REFUND qty 1 -> quarantine-only disposition!)
    const ordB = await placeShopperOrder(
      asha,
      [
        {
          variantId: kitTopVar,
          quantity: 1,
          selections: [{ addonId: addonNumId, inputValue: "07" }],
        },
      ],
      "COD",
    );
    const ordBItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordB.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordB.orderId,
      items: [{ orderItemId: ordBItemId, quantity: 1 }],
      action: "deliver",
    });
    const retCustCreate = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: asha.origin,
      method: "POST",
      requestPath: `/api/v1/account/returns/orders/${ordB.orderId}`,
      cookieMap: asha.cookieMap,
      csrfToken: asha.csrfToken,
      extraHeaders: { "Idempotency-Key": `ret-cust-${suffix}` },
      body: {
        reason: "DAMAGED",
        requestedResolution: "REFUND",
        items: [{ orderItemId: ordBItemId, quantity: 1 }],
      },
    });
    assert(
      retCustCreate.status === 200 && retCustCreate.json?.id,
      `retCust failed: ${retCustCreate.text}`,
    );
    const retCustomId = retCustCreate.json.id;
    const retCustomItemId = retCustCreate.json.items[0].id;
    const apprCust = await apiFetchInPage(
      own.page,
      `/merchant/returns/${retCustomId}/approve`,
      kitTenant,
      { method: "POST", body: { reason: "Damaged print confirmed" } },
    );
    assert(apprCust.status === 200, `Approve retCust failed: ${apprCust.text}`);

    // Order C (Exchange fallback when target variant stock = 0!)
    const ordC = await placeShopperOrder(rohan, [{ variantId: kitShellMVar, quantity: 1 }], "COD");
    const ordCItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordC.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordC.orderId,
      items: [{ orderItemId: ordCItemId, quantity: 1 }],
      action: "deliver",
    });
    const retFallCreate = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost: "kitroom.commerceos.local",
      origin: rohan.origin,
      method: "POST",
      requestPath: `/api/v1/account/returns/orders/${ordC.orderId}`,
      cookieMap: rohan.cookieMap,
      csrfToken: rohan.csrfToken,
      extraHeaders: { "Idempotency-Key": `ret-fall-${suffix}` },
      body: {
        reason: "INCORRECT_ITEM",
        requestedResolution: "EXCHANGE",
        items: [{ orderItemId: ordCItemId, quantity: 1 }],
      },
    });
    assert(
      retFallCreate.status === 200 && retFallCreate.json?.id,
      `retFall failed: ${retFallCreate.text}`,
    );
    const retFallId = retFallCreate.json.id;
    await apiFetchInPage(own.page, `/merchant/returns/${retFallId}/approve`, kitTenant, {
      method: "POST",
      body: { reason: "Wrong size sent; eligible for exchange" },
    });

    // Order D (Dispatched only -> UI Initiate RTO -> Confirm RTO receipt -> auto RECEIVED return!)
    const ordD = await placeShopperOrder(rohan, [{ variantId: kitTopVar, quantity: 1 }], "COD");
    const ordDItemId = disposable(
      `SELECT id FROM order_items WHERE order_id='${ordD.orderId}' LIMIT 1;`,
    );
    await fulfilOrderViaMerchantApi({
      merchantPage: own.page,
      tenantId: kitTenant,
      orderId: ordD.orderId,
      items: [{ orderItemId: ordDItemId, quantity: 1 }],
      action: "dispatch",
    });

    await own.context.close();

    // 1. FULFILMENT role: physical receipt + split inspection + customized quarantine enforcement, ZERO /exchanges!
    const ful = await loginMerchantBrowser(browser, origin, emails.fulfilment, password);
    const fulRequests = [];
    ful.page.on("request", (req) => fulRequests.push(req.url()));

    const invStdBeforeRecv = readVariantInv(kitShellMVar);
    await ful.page.goto(`${origin}/returns/${retStdId}`);
    await ful.page.getByRole("button", { name: "Record physical receipt" }).waitFor();
    assert(
      !fulRequests.some((u) => u.includes("/merchant/exchanges")),
      "FULFILMENT unexpectedly requested /merchant/exchanges",
    );
    assert(
      (await ful.page.getByRole("button", { name: /Create equal-price exchange/i }).count()) === 0,
      "FULFILMENT saw Create equal-price exchange",
    );

    // Physical receipt of 2 units -> return RECEIVED, sellable stock UNCHANGED!
    await ful.page.getByRole("button", { name: "Record physical receipt" }).click();
    const recvDlg = ful.page.getByRole("dialog", { name: /Record physical return receipt/i });
    await recvDlg.getByText(/Intake boundary/i).waitFor();
    const axeReceiptModal = await runFiveTagAxe(ful.page, "receipt-modal-1440");
    await ful.page.screenshot({
      path: path.join(evidenceDir, "9e3-return-receipt-modal.png"),
      fullPage: false,
    });
    await recvDlg.getByRole("button", { name: "Confirm receipt" }).click();
    await recvDlg.waitFor({ state: "hidden", timeout: 15000 });
    await ful.page.getByText(/Physical intake recorded cleanly/i).waitFor();
    const invStdAfterRecv = readVariantInv(kitShellMVar);
    assert(
      invStdAfterRecv.onHand === invStdBeforeRecv.onHand &&
        invStdAfterRecv.quarantine === invStdBeforeRecv.quarantine,
      `Physical receipt unexpectedly altered inventory! before=${JSON.stringify(invStdBeforeRecv)} after=${JSON.stringify(invStdAfterRecv)}`,
    );

    // Inspect retStd: 1 restockable + 1 quarantine -> verifies both ledger rows & +1/+1 balances!
    await ful.page.getByRole("button", { name: "Inspect & dispose" }).click();
    const inspDlg = ful.page.getByRole("dialog", {
      name: /Inspect return & record inventory disposition/i,
    });
    await inspDlg.getByLabel("Restockable quantity").fill("1");
    await inspDlg.getByLabel("Quarantine quantity").fill("1");
    await inspDlg
      .getByLabel(/Inspection disposition note/i)
      .fill("1 unworn sellable unit restocked, 1 stained unit quarantined");
    const axeInspectSplit = await runFiveTagAxe(ful.page, "inspect-split-modal-1440");
    await ful.page.screenshot({
      path: path.join(evidenceDir, "9e3-return-inspect-split.png"),
      fullPage: false,
    });
    await inspDlg.getByRole("button", { name: "Confirm disposition" }).click();
    await inspDlg.waitFor({ state: "hidden", timeout: 15000 });
    await ful.page.getByText(/Inspection disposition recorded cleanly/i).waitFor();

    const invStdAfterInsp = readVariantInv(kitShellMVar);
    assert(
      invStdAfterInsp.onHand === invStdAfterRecv.onHand + 1 &&
        invStdAfterInsp.quarantine === invStdAfterRecv.quarantine + 1,
      `Split inspection stock delta mismatch! recv=${JSON.stringify(invStdAfterRecv)} insp=${JSON.stringify(invStdAfterInsp)}`,
    );
    assert(
      disposable(`SELECT status FROM return_requests WHERE id='${retStdId}';`) ===
        "RESOLUTION_PENDING",
      "retStd did not transition to RESOLUTION_PENDING after full inspection",
    );

    // Receive & inspect customized item -> restock locked at 0 & disabled + backend 409 check!
    await ful.page.goto(`${origin}/returns/${retCustomId}`);
    await ful.page.getByRole("button", { name: "Record physical receipt" }).click();
    const recvCustDlg = ful.page.getByRole("dialog", { name: /Record physical return receipt/i });
    await recvCustDlg.getByRole("button", { name: "Confirm receipt" }).click();
    await recvCustDlg.waitFor({ state: "hidden", timeout: 15000 });

    const invTopBeforeCustInsp = readVariantInv(kitTopVar);
    // Probe backend rejection if customized item is ever sent with restockQuantity=1
    ful.setAllowHttpError(true);
    const kitLocId = disposable(
      `SELECT id FROM stock_locations WHERE tenant_id='${kitTenant}' AND active=true LIMIT 1;`,
    );
    const customRestockProbe = await apiFetchInPage(
      ful.page,
      `/merchant/returns/${retCustomId}/inspect`,
      kitTenant,
      {
        method: "POST",
        body: {
          returnItemId: retCustomItemId,
          stockLocationId: kitLocId,
          restockQuantity: 1,
          quarantineQuantity: 0,
          reason: "Should be blocked by customized policy",
          operationKey: `cust-deny-${suffix}`,
        },
      },
    );
    assert(
      customRestockProbe.status === 409,
      `Expected customized restock backend 409, got ${customRestockProbe.status}`,
    );
    ful.setAllowHttpError(false);

    await ful.page.getByRole("button", { name: "Inspect & dispose" }).click();
    const inspCustDlg = ful.page.getByRole("dialog", {
      name: /Inspect return & record inventory disposition/i,
    });
    await inspCustDlg.getByText(/Customized item — quarantine disposition only/i).waitFor();
    const restockField = inspCustDlg.getByLabel("Restockable quantity");
    assert(await restockField.isDisabled(), "Customized item restock input was not disabled!");
    assert((await restockField.inputValue()) === "0", "Customized item restock value was not 0!");
    await inspCustDlg
      .getByLabel(/Inspection disposition note/i)
      .fill("Personalized back number item moved to quarantine");
    await ful.page.screenshot({
      path: path.join(evidenceDir, "9e3-customized-quarantine-lock.png"),
      fullPage: false,
    });
    await inspCustDlg.getByRole("button", { name: "Confirm disposition" }).click();
    await inspCustDlg.waitFor({ state: "hidden", timeout: 15000 });
    await ful.page.getByText(/Inspection disposition recorded cleanly/i).waitFor();
    const invTopAfterCustInsp = readVariantInv(kitTopVar);
    assert(
      invTopAfterCustInsp.onHand === invTopBeforeCustInsp.onHand &&
        invTopAfterCustInsp.quarantine === invTopBeforeCustInsp.quarantine + 1,
      "Customized item inspection unexpectedly restocked or failed to quarantine!",
    );

    // FULFILMENT blocked from /exchange & /exchanges
    ful.setAllowHttpError(true);
    const fulExchPost = await apiFetchInPage(
      ful.page,
      `/merchant/returns/${retStdId}/exchange`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "Idempotency-Key": `ful-ex-${suffix}` },
        body: {
          returnItemId: disposable(
            `SELECT id FROM return_items WHERE return_request_id='${retStdId}' LIMIT 1;`,
          ),
          targetVariantId: replSuccessVar.id,
          quantity: 2,
          addonSelections: [],
        },
      },
    );
    const fulExchList = await apiFetchInPage(ful.page, "/merchant/exchanges", kitTenant);
    ful.setAllowHttpError(false);
    assert(
      fulExchPost.status === 403 && fulExchList.status === 403,
      `Expected FULFILMENT 403 on exchanges, got ${fulExchPost.status}/${fulExchList.status}`,
    );
    await ful.context.close();

    // 2. FINANCE & CATALOG RBAC negative checks on receipt/inspection/exchange
    const fin = await loginMerchantBrowser(browser, origin, emails.finance, password);
    await fin.page.goto(`${origin}/returns/${retStdId}`);
    await fin.page.getByRole("link", { name: "Back to returns" }).waitFor();
    await fin.page.getByRole("heading", { name: "Return summary & eligibility" }).waitFor();
    assert(
      (await fin.page.getByRole("button", { name: "Record physical receipt" }).count()) === 0,
      "FINANCE saw receipt CTA",
    );
    assert(
      (await fin.page.getByRole("button", { name: "Inspect & dispose" }).count()) === 0,
      "FINANCE saw inspect CTA",
    );
    assert(
      (await fin.page.getByRole("button", { name: /Create equal-price exchange/i }).count()) === 0,
      "FINANCE saw exchange CTA",
    );
    fin.setAllowHttpError(true);
    const finRecvRes = await apiFetchInPage(
      fin.page,
      `/merchant/returns/${retFallId}/receive`,
      kitTenant,
      {
        method: "POST",
        body: {
          returnItemId: disposable(
            `SELECT id FROM return_items WHERE return_request_id='${retFallId}' LIMIT 1;`,
          ),
          stockLocationId: kitLocId,
          quantity: 1,
          operationKey: `fin-recv-${suffix}`,
        },
      },
    );
    fin.setAllowHttpError(false);
    assert(finRecvRes.status === 403, `Expected FINANCE /receive 403, got ${finRecvRes.status}`);
    await fin.context.close();

    const cat = await loginMerchantBrowser(browser, origin, emails.catalog, password);
    cat.setAllowHttpError(true);
    const catLocsRes = await apiFetchInPage(cat.page, "/merchant/stock-locations", kitTenant);
    const catExchRes = await apiFetchInPage(cat.page, "/merchant/exchanges", kitTenant);
    cat.setAllowHttpError(false);
    assert(
      catLocsRes.status === 403 && catExchRes.status === 403,
      `Expected CATALOG 403 on stock-locations/exchanges, got ${catLocsRes.status}/${catExchRes.status}`,
    );
    await cat.context.close();

    // 3. MANAGER: Journey D (RTO continuity) & Journey C (Replacement Exchange + Fallback)
    const mgr = await loginMerchantBrowser(browser, origin, emails.manager, password);

    // 3A. Journey D: Order D -> Initiate RTO -> Confirm physical RTO receipt -> immediate RTO row appears without reload -> Open return -> Inspect!
    await mgr.page.goto(`${origin}/orders/${ordD.orderId}`);
    await mgr.page.getByRole("heading", { level: 1, name: ordD.orderNumber }).waitFor();
    await mgr.page.getByRole("button", { name: /initiate rto/i }).click();
    await mgr.page.getByRole("dialog").getByRole("button", { name: "Mark RTO" }).click();
    await mgr.page.getByRole("button", { name: /confirm rto receipt/i }).waitFor();
    await mgr.page.getByRole("button", { name: /confirm rto receipt/i }).click();
    await mgr.page
      .getByRole("dialog")
      .getByRole("button", { name: "Confirm physical receipt" })
      .click();
    await mgr.page.getByText(/Physical RTO received/i).waitFor({ timeout: 15000 });
    // Continuous cache invalidation check: RTO badge & Open return link appear immediately!
    const rtoCard = mgr.page
      .locator("section")
      .filter({ has: mgr.page.getByRole("heading", { name: "Returns & exchanges on this order" }) })
      .first();
    await rtoCard.getByText("RTO", { exact: true }).waitFor({ timeout: 15000 });
    await mgr.page.evaluate(() => window.scrollTo(0, 0));
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9e3-rto-return-continuity.png"),
      fullPage: true,
    });
    await rtoCard.getByRole("link", { name: "Open return" }).click();
    await mgr.page.getByText(/RTO-originated return/i).waitFor();
    await mgr.page.getByRole("button", { name: "Inspect & dispose" }).click();
    const rtoInspDlg = mgr.page.getByRole("dialog", {
      name: /Inspect return & record inventory disposition/i,
    });
    await rtoInspDlg.getByLabel("Restockable quantity").fill("1");
    await rtoInspDlg.getByLabel("Quarantine quantity").fill("0");
    await rtoInspDlg
      .getByLabel(/Inspection disposition note/i)
      .fill("RTO parcel returned sealed in good condition; restocked");
    await rtoInspDlg.getByRole("button", { name: "Confirm disposition" }).click();
    await rtoInspDlg.waitFor({ state: "hidden", timeout: 15000 });
    await mgr.page
      .getByText(/Refund resolution pending \(Phase 9E\.4\)/i)
      .waitFor({ timeout: 15000 });

    // 3B. Journey C Success: retStd -> Create equal-price exchange -> REPLACEMENT_CREATED + ₹0 replacement order link + fresh stock allocation!
    const replInvBefore = readVariantInv(replSuccessVar.id);
    await mgr.page.goto(`${origin}/returns/${retStdId}`);
    await mgr.page.getByRole("button", { name: "Create equal-price exchange" }).click();
    const exchDlg = mgr.page.getByRole("dialog", {
      name: /Create equal-price replacement exchange/i,
    });
    await exchDlg.getByLabel("Replacement variant").selectOption(replSuccessVar.id);
    const axeExchangeModal = await runFiveTagAxe(mgr.page, "exchange-modal-1440");
    await exchDlg.getByRole("button", { name: "Confirm replacement exchange" }).click();
    await exchDlg.getByText(/Zero-total replacement order created/i).waitFor({ timeout: 15000 });
    const replLinkText = (await exchDlg.locator("a").textContent())?.trim() ?? "";
    assert(replLinkText.length > 0, "Expected replacement order link inside exchange modal");
    await exchDlg.getByRole("link", { name: replLinkText }).click();

    await mgr.page
      .getByRole("heading", { level: 1, name: replLinkText })
      .waitFor({ timeout: 15000 });
    await mgr.page.getByText(/Zero-total replacement exchange order/i).waitFor();
    const replInvAfter = readVariantInv(replSuccessVar.id);
    assert(
      replInvAfter.allocated === replInvBefore.allocated + 2,
      `Expected fresh replacement allocation +2 on ${replSuccessVar.sku}, before=${replInvBefore.allocated}, after=${replInvAfter.allocated}`,
    );
    await mgr.page.evaluate(() => window.scrollTo(0, 0));
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9e3-replacement-order.png"),
      fullPage: true,
    });

    // Return back to retStdId to inspect Resolution card & run responsive + 5-tag axe
    await mgr.page.goto(`${origin}/returns/${retStdId}`);
    await mgr.page.getByText("Replacement created").waitFor();
    const axeReturnResolved = await runFiveTagAxe(mgr.page, "return-detail-exchange-1440");
    await mgr.page.evaluate(() => window.scrollTo(0, 0));
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9e3-exchange-created-detail.png"),
      fullPage: true,
    });
    await checkResponsiveWidths(
      mgr.page,
      "return-detail-9e3",
      path.join(evidenceDir, "9e3-return-detail-mobile-390.png"),
    );

    // 3C. Journey C Stock-Unavailable Fallback: retFall -> receive 1, inspect 1 restock, zero out replFallbackVar.id on_hand -> exchange returns STOCK_UNAVAILABLE_REFUND_FALLBACK!
    await mgr.page.goto(`${origin}/returns/${retFallId}`);
    await mgr.page.getByRole("button", { name: "Record physical receipt" }).click();
    await mgr.page.getByRole("dialog").getByRole("button", { name: "Confirm receipt" }).click();
    await mgr.page.getByRole("dialog").waitFor({ state: "hidden", timeout: 15000 });
    await mgr.page.getByRole("button", { name: "Inspect & dispose" }).click();
    const fbInspDlg = mgr.page.getByRole("dialog", {
      name: /Inspect return & record inventory disposition/i,
    });
    await fbInspDlg
      .getByLabel(/Inspection disposition note/i)
      .fill("Inspected good for restock before exchange");
    await fbInspDlg.getByRole("button", { name: "Confirm disposition" }).click();
    await fbInspDlg.waitFor({ state: "hidden", timeout: 15000 });

    // Reduce target replacement SKU available stock to 0 while respecting chk_inventory_items_commitment_floor
    disposable(
      `UPDATE inventory_items SET on_hand = reserved + allocated WHERE variant_id = '${replFallbackVar.id}';`,
    );
    await mgr.page.getByRole("button", { name: "Create equal-price exchange" }).click();
    const fbExchDlg = mgr.page.getByRole("dialog", {
      name: /Create equal-price replacement exchange/i,
    });
    await fbExchDlg.getByLabel("Replacement variant").selectOption(replFallbackVar.id);
    await fbExchDlg.getByRole("button", { name: "Confirm replacement exchange" }).click();
    await fbExchDlg
      .getByText(/Replacement stock unavailable — refund fallback pending/i)
      .waitFor({ timeout: 15000 });
    await mgr.page.screenshot({
      path: path.join(evidenceDir, "9e3-exchange-fallback-modal.png"),
      fullPage: false,
    });
    await fbExchDlg.getByRole("button", { name: "Done" }).click();

    const fallbackExStatus = disposable(
      `SELECT status FROM exchanges WHERE return_request_id='${retFallId}' LIMIT 1;`,
    );
    assert(
      fallbackExStatus === "STOCK_UNAVAILABLE_REFUND_FALLBACK",
      `Expected STOCK_UNAVAILABLE_REFUND_FALLBACK in DB, got ${fallbackExStatus}`,
    );

    const storageLen = await mgr.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, `Expected empty Web Storage, got ${storageLen}`);
    assert(
      mgr.consoleErrors.length === 0 && mgr.pageErrors.length === 0,
      `Manager console/page errors: ${mgr.consoleErrors.join("; ")} / ${mgr.pageErrors.join("; ")}`,
    );
    await mgr.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9E.3 acceptance!",
    );

    const summary = {
      marker: "LIVE_9E3_RETURN_INSPECTION_EXCHANGE_OK",
      receiptBoundary: {
        before: invStdBeforeRecv,
        afterReceipt: invStdAfterRecv,
        afterSplitInspect: invStdAfterInsp,
      },
      customizedLock: {
        directRestockProbeStatus: customRestockProbe.status,
        beforeInspect: invTopBeforeCustInsp,
        afterQuarantineInspect: invTopAfterCustInsp,
      },
      exchanges: {
        replacementOrderNumber: replLinkText,
        replInvBefore,
        replInvAfter,
        fallbackDbStatus: fallbackExStatus,
      },
      rtoContinuity: {
        rtoOrderNumber: ordD.orderNumber,
      },
      rbac: {
        fulfilmentExchangeStatuses: [fulExchPost.status, fulExchList.status],
        financeReceiveStatus: finRecvRes.status,
        catalogStatuses: [catLocsRes.status, catExchRes.status],
      },
      axeChecks: [axeReceiptModal, axeInspectSplit, axeExchangeModal, axeReturnResolved],
      widthsChecked: widths,
      webStorageLength: storageLen,
      persistentBefore,
      persistentAfter,
    };

    fs.writeFileSync(
      path.join(evidenceDir, "9e3-return-inspection-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9E3_RETURN_INSPECTION_EXCHANGE_OK");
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
