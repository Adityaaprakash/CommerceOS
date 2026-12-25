import { execSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  apiPort,
  assert,
  disposable,
  docker,
  envFile,
  evidenceDir,
  pg,
  pgPort,
  redis,
  redisPort,
  root,
  serve,
  snapshot,
  spaPort,
  waitFor,
  widths,
} from "./verify-9c2.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");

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
  return String(code).padStart(6, "0");
}

async function registerMerchantUser(apiOrigin, origin, email, password, displayName) {
  const response = await fetch(`${apiOrigin}/api/v1/auth/csrf`, { headers: { Origin: origin } });
  const csrf = await response.json();
  const cookies = response.headers
    .getSetCookie()
    .map((c) => c.split(";")[0])
    .join("; ");
  const reg = await fetch(`${apiOrigin}/api/v1/auth/register`, {
    method: "POST",
    headers: {
      Origin: origin,
      Cookie: cookies,
      "Content-Type": "application/json",
      "X-CSRF-Token": csrf.csrfToken,
    },
    body: JSON.stringify({
      email,
      password,
      displayName,
    }),
  });
  assert(
    [200, 201, 202].includes(reg.status),
    `Merchant register failed for ${email}: ${reg.status}`,
  );
}

async function loginMerchantBrowser(browser, origin, email, password, workspaceRegex = null) {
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

  try {
    await page.waitForFunction(
      () => {
        const h = document.querySelector("h1")?.textContent?.toLowerCase() ?? "";
        return (
          h.includes("merchant workspace") ||
          h.includes("select a workspace") ||
          h.includes("set up two-step verification") ||
          h.includes("mfa enrollment required")
        );
      },
      { timeout: 12000 },
    );
  } catch (err) {
    const diag = await page.evaluate(() => ({
      url: location.href,
      h1: document.querySelector("h1")?.textContent ?? null,
      body: document.body.innerText.slice(0, 400),
    }));
    throw new Error(`Login post-submit timeout for ${email}: ${JSON.stringify(diag)}`, {
      cause: err,
    });
  }

  const heading = (await page.locator("h1").textContent())?.toLowerCase() ?? "";
  if (heading.includes("two-step verification") || heading.includes("mfa enrollment")) {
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
    await page.waitForFunction(() => {
      const h = document.querySelector("h1")?.textContent?.toLowerCase() ?? "";
      return h.includes("merchant workspace") || h.includes("select a workspace");
    });
  }

  if (workspaceRegex) {
    const selectHeading = await page.locator("h1").textContent();
    if (selectHeading?.toLowerCase().includes("select a workspace")) {
      await page.getByRole("button", { name: workspaceRegex }).click();
    }
  }

  await page.getByRole("heading", { name: /merchant workspace/i }).waitFor();
  return { context, page, consoleErrors, pageErrors, setAllowHttpError };
}

async function bootDisposableStack() {
  const containers = [];
  const config = envFile();
  const origin = `http://localhost:${spaPort}`;
  const apiOrigin = `http://127.0.0.1:${apiPort}`;

  for (const existing of [pg, redis]) {
    try {
      docker(["rm", "-f", existing], { stdio: "ignore" });
    } catch {
      /* ignore */
    }
  }

  docker(
    [
      "run",
      "-d",
      "--name",
      pg,
      "-e",
      "POSTGRES_USER=commerceos_admin",
      "-e",
      "POSTGRES_PASSWORD",
      "-e",
      "POSTGRES_DB=commerceos",
      "-p",
      `127.0.0.1:${pgPort}:5432`,
      "postgres:16.15-alpine",
    ],
    {
      env: { ...process.env, POSTGRES_PASSWORD: config.POSTGRES_BOOTSTRAP_PASSWORD },
      stdio: "ignore",
    },
  );
  containers.push(pg);
  await waitFor(() => {
    docker(["exec", pg, "pg_isready", "-h", "127.0.0.1", "-U", "commerceos_admin"], {
      stdio: "ignore",
    });
    return true;
  }, "isolated PostgreSQL");

  const rolesSql = docker([
    "compose",
    "exec",
    "-T",
    "postgres",
    "pg_dumpall",
    "--roles-only",
    "-U",
    "commerceos_admin",
  ])
    .split(/\r?\n/)
    .filter(
      (line) =>
        line.trim() &&
        !line.includes("CREATE ROLE commerceos_admin") &&
        !line.includes("ALTER ROLE commerceos_admin"),
    )
    .join("\n");
  execSync(`docker exec -i ${pg} psql -U commerceos_admin -d commerceos -v ON_ERROR_STOP=1`, {
    cwd: root,
    input: rolesSql,
    stdio: ["pipe", "pipe", "pipe"],
  });

  const dumpSql = docker(
    ["compose", "exec", "-T", "postgres", "pg_dump", "-U", "commerceos_admin", "-d", "commerceos"],
    { maxBuffer: 64 * 1024 * 1024 },
  );
  execSync(`docker exec -i ${pg} psql -U commerceos_admin -d commerceos -v ON_ERROR_STOP=1`, {
    cwd: root,
    input: dumpSql,
    maxBuffer: 64 * 1024 * 1024,
    stdio: ["pipe", "pipe", "pipe"],
  });

  docker(
    ["run", "-d", "--name", redis, "-p", `127.0.0.1:${redisPort}:6379`, "redis:7.4.12-alpine"],
    {
      stdio: "ignore",
    },
  );
  containers.push(redis);
  await waitFor(() => {
    docker(["exec", redis, "redis-cli", "ping"], { stdio: "ignore" });
    return true;
  }, "isolated Redis");

  const env = {
    ...process.env,
    ...config,
    COMMERCEOS_DB_URL: `jdbc:postgresql://127.0.0.1:${pgPort}/commerceos`,
    COMMERCEOS_REDIS_HOST: "127.0.0.1",
    COMMERCEOS_REDIS_PORT: String(redisPort),
    COMMERCEOS_REDIS_PASSWORD: "",
    COMMERCEOS_TENANCY_SEED_DEMO_TENANTS: "false",
    COMMERCEOS_AUTH_TRUSTED_ORIGINS_MERCHANT: origin,
  };

  const backend = spawn(
    "java",
    [
      "-jar",
      path.join(root, "apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar"),
      "--spring.profiles.active=local",
      `--server.port=${apiPort}`,
    ],
    { cwd: root, env, stdio: "ignore" },
  );
  await waitFor(async () => (await fetch(`${apiOrigin}/actuator/health`)).status < 500, "backend");
  const server = await serve();

  return { containers, backend, server, origin, apiOrigin };
}

function disposeContainers(containers) {
  for (const container of [...containers].reverse()) {
    try {
      docker(["rm", "-f", container], { stdio: "ignore" });
    } catch {
      /* ignore */
    }
  }
}

async function apiFetchInPage(page, apiPath, tenantId, opts = {}) {
  return page.evaluate(
    async ({ path: reqPath, tenant, method, body, extraHeaders }) => {
      const s = await (await fetch("/api/v1/auth/session", { credentials: "include" })).json();
      const headers = { "X-Tenant-Id": tenant, ...extraHeaders };
      if (method && method !== "GET") {
        headers["Content-Type"] = "application/json";
        headers["X-CSRF-Token"] = s.csrfToken;
      }
      const res = await fetch(`/api/v1${reqPath}`, {
        method: method ?? "GET",
        credentials: "include",
        headers,
        body: body ? JSON.stringify(body) : undefined,
      });
      return { status: res.status, text: await res.text() };
    },
    { path: apiPath, tenant: tenantId, ...opts },
  );
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const emails = {
    owner: `owner-9c5-${suffix}@commerceos.example`,
    fulfilment: `fulfil-9c5-${suffix}@commerceos.example`,
    catalog: `catalog-9c5-${suffix}@commerceos.example`,
    finance: `finance-9c5-${suffix}@commerceos.example`,
    multiOps: `multi-9c5-${suffix}@commerceos.example`,
  };

  let stack, browser;
  const persistentBefore = snapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    stack = await bootDisposableStack();
    const { origin, apiOrigin } = stack;

    const kitRow = disposable(
      "SELECT t.id || '|' || i.id || '|' || i.variant_id || '|' || p.id || '|' || v.sku FROM tenants t JOIN inventory_items i ON i.tenant_id=t.id JOIN product_variants v ON v.id=i.variant_id AND v.tenant_id=t.id JOIN products p ON p.id=v.product_id AND p.tenant_id=t.id WHERE t.slug='kitroom' AND v.active AND p.status='PUBLISHED' ORDER BY i.id LIMIT 1;",
    ).split("|");
    const [kitTenant, kitInvId, kitVarId, kitProdId, kitSku] = kitRow;

    const archRow = disposable(
      `SELECT p.id || '|' || v.id || '|' || i.id || '|' || v.sku FROM products p JOIN product_variants v ON v.product_id=p.id AND v.tenant_id=p.tenant_id JOIN inventory_items i ON i.variant_id=v.id AND i.tenant_id=p.tenant_id WHERE p.tenant_id='${kitTenant}' AND p.id <> '${kitProdId}' ORDER BY p.id LIMIT 1;`,
    ).split("|");
    const [archProdId, archVarId, archInvId] = archRow;
    disposable(`UPDATE products SET status='ARCHIVED', updated_at=now() WHERE id='${archProdId}';`);

    const loomRow = disposable(
      "SELECT t.id || '|' || i.id || '|' || i.variant_id || '|' || l.name FROM tenants t JOIN inventory_items i ON i.tenant_id=t.id JOIN stock_locations l ON l.id=i.location_id AND l.tenant_id=t.id WHERE t.slug='loomcraft' ORDER BY i.id LIMIT 1;",
    ).split("|");
    const [loomTenant, loomInvId, loomVarId, loomLocName] = loomRow;

    // Assign identical SKU to Loomcraft variant in disposable DB to verify cross-tenant isolation
    disposable(
      `UPDATE product_variants SET sku='${kitSku}', updated_at=now() WHERE id='${loomVarId}' AND tenant_id='${loomTenant}';`,
    );

    await registerMerchantUser(apiOrigin, origin, emails.owner, password, "Kitroom Owner");
    await registerMerchantUser(apiOrigin, origin, emails.fulfilment, password, "Kitroom Fulfil");
    await registerMerchantUser(apiOrigin, origin, emails.catalog, password, "Kitroom Catalog");
    await registerMerchantUser(apiOrigin, origin, emails.finance, password, "Kitroom Finance");
    await registerMerchantUser(apiOrigin, origin, emails.multiOps, password, "Multi Ops");

    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email IN ('${emails.owner}','${emails.fulfilment}','${emails.catalog}','${emails.finance}','${emails.multiOps}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,
         CASE normalized_email
           WHEN '${emails.owner}' THEN 'OWNER'
           WHEN '${emails.fulfilment}' THEN 'FULFILMENT'
           WHEN '${emails.catalog}' THEN 'CATALOG'
           WHEN '${emails.finance}' THEN 'FINANCE'
           ELSE 'MANAGER'
         END,
         '{}'::text[],
         'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email IN ('${emails.owner}','${emails.fulfilment}','${emails.catalog}','${emails.finance}','${emails.multiOps}');
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'MANAGER','{}'::text[],'ACTIVE',1,now(),now()
       FROM merchant_users WHERE normalized_email='${emails.multiOps}';`,
    );

    browser = await chromium.launch({ headless: true });

    // 1. CATALOG role: nav hidden, /inventory blocked, API 403, no Inventory link on variant row
    const cat = await loginMerchantBrowser(browser, origin, emails.catalog, password);
    const catNav = cat.page.getByRole("navigation", { name: /merchant workspace navigation/i });
    assert(
      (await catNav.getByRole("link", { name: "Inventory" }).count()) === 0,
      "CATALOG saw Inventory nav",
    );
    await cat.page.goto(`${origin}/inventory`);
    await cat.page.getByText("Permission required").waitFor();
    await cat.page.goto(`${origin}/inventory/${kitInvId}`);
    await cat.page.getByText("Permission required").waitFor();
    await cat.page.goto(`${origin}/products/${kitProdId}`);
    await cat.page.getByRole("tab", { name: "Variants & SKUs" }).click();
    await cat.page.getByText(kitSku).waitFor();
    assert(
      (await cat.page.locator("main").getByRole("link", { name: "Inventory" }).count()) === 0,
      "CATALOG saw variant Inventory link",
    );
    cat.setAllowHttpError(true);
    const catApiList = await apiFetchInPage(cat.page, "/merchant/inventory", kitTenant);
    const catApiDetail = await apiFetchInPage(
      cat.page,
      `/merchant/inventory/${kitInvId}`,
      kitTenant,
    );
    const catApiAdjust = await apiFetchInPage(
      cat.page,
      "/merchant/inventory/adjustments",
      kitTenant,
      {
        method: "POST",
        body: {
          inventoryId: kitInvId,
          reasonCode: "RESTOCK",
          quantityDelta: 1,
          reason: "Unauthorized catalog test",
          operationKey: crypto.randomUUID(),
        },
      },
    );
    const catApiThresh = await apiFetchInPage(
      cat.page,
      `/merchant/inventory/${kitInvId}/threshold`,
      kitTenant,
      { method: "PATCH", body: { threshold: 2 }, extraHeaders: { "If-Match": '"1"' } },
    );
    cat.setAllowHttpError(false);
    assert(
      catApiList.status === 403 && catApiDetail.status === 403,
      `CATALOG GET inventory must 403, got list=${catApiList.status} detail=${catApiDetail.status}`,
    );
    assert(
      catApiAdjust.status === 403 && catApiThresh.status === 403,
      `CATALOG writes must 403, got adjust=${catApiAdjust.status} thresh=${catApiThresh.status}`,
    );
    assert(cat.consoleErrors.length === 0 && cat.pageErrors.length === 0, "CATALOG errors logged");
    await cat.context.close();

    // 2. FINANCE + extra grants: nav hidden, /inventory blocked, API 403
    const fin = await loginMerchantBrowser(browser, origin, emails.finance, password);
    const finNav = fin.page.getByRole("navigation", { name: /merchant workspace navigation/i });
    assert(
      (await finNav.getByRole("link", { name: "Inventory" }).count()) === 0,
      "FINANCE saw Inventory nav",
    );
    await fin.page.goto(`${origin}/inventory`);
    await fin.page.getByText("Permission required").waitFor();
    fin.setAllowHttpError(true);
    const finApiList = await apiFetchInPage(fin.page, "/merchant/inventory", kitTenant);
    const finApiThresh = await apiFetchInPage(
      fin.page,
      `/merchant/inventory/${kitInvId}/threshold`,
      kitTenant,
      { method: "PATCH", body: { threshold: 2 }, extraHeaders: { "If-Match": '"1"' } },
    );
    fin.setAllowHttpError(false);
    assert(
      finApiList.status === 403 && finApiThresh.status === 403,
      `FINANCE must get 403 on inventory, got list=${finApiList.status} thresh=${finApiThresh.status}`,
    );
    assert(fin.consoleErrors.length === 0 && fin.pageErrors.length === 0, "FINANCE errors logged");
    await fin.context.close();

    // 3. FULFILMENT: can view inventory + View product, Adjust stock (DAMAGE_WRITE_OFF only), NO Edit threshold
    const ful = await loginMerchantBrowser(browser, origin, emails.fulfilment, password);
    await ful.page.goto(`${origin}/inventory/${kitInvId}`);
    await ful.page.getByRole("heading", { name: "Current balance" }).waitFor();
    assert(
      (await ful.page.getByRole("button", { name: "Edit threshold" }).count()) === 0,
      "FULFILMENT saw Edit threshold",
    );
    await ful.page.getByRole("button", { name: "Adjust stock" }).click();
    const fulDialog = ful.page.getByRole("dialog", { name: "Adjust stock" });
    await fulDialog.getByLabel(/^Adjustment reason/i).waitFor();
    const reasonOpts = await fulDialog
      .getByLabel(/^Adjustment reason/i)
      .locator("option")
      .allTextContents();
    assert(
      !reasonOpts.includes("Restock") && !reasonOpts.includes("Count correction"),
      `FULFILMENT saw manage-only options: ${JSON.stringify(reasonOpts)}`,
    );
    await ful.page.screenshot({
      path: path.join(evidenceDir, "9c5-inventory-permissions.png"),
      fullPage: true,
    });
    // Keyboard Escape closes dialog cleanly
    await ful.page.keyboard.press("Escape");
    await ful.page.waitForFunction(() => !document.querySelector('[role="dialog"]'));
    ful.setAllowHttpError(true);
    const fulApiRestock = await apiFetchInPage(
      ful.page,
      "/merchant/inventory/adjustments",
      kitTenant,
      {
        method: "POST",
        body: {
          inventoryId: kitInvId,
          reasonCode: "RESTOCK",
          quantityDelta: 1,
          reason: "Unauthorized fulfilment restock",
          operationKey: crypto.randomUUID(),
        },
      },
    );
    const fulApiThresh = await apiFetchInPage(
      ful.page,
      `/merchant/inventory/${kitInvId}/threshold`,
      kitTenant,
      { method: "PATCH", body: { threshold: 2 }, extraHeaders: { "If-Match": '"1"' } },
    );
    ful.setAllowHttpError(false);
    assert(
      fulApiRestock.status === 403 && fulApiThresh.status === 403,
      `FULFILMENT forbidden writes must 403, got restock=${fulApiRestock.status} thresh=${fulApiThresh.status}`,
    );
    assert(
      ful.consoleErrors.length === 0 && ful.pageErrors.length === 0,
      "FULFILMENT errors logged",
    );
    await ful.context.close();

    // 4. OWNER: Catalog <-> Inventory bi-directional navigation, archived product link, responsive & axe
    const own = await loginMerchantBrowser(browser, origin, emails.owner, password);
    await own.page.goto(`${origin}/products/${kitProdId}`);
    await own.page.getByRole("tab", { name: "Variants & SKUs" }).click();
    const variantInvLink = own.page
      .locator(`main a[href="/inventory?variantId=${kitVarId}"]`)
      .first();
    await variantInvLink.waitFor();
    await variantInvLink.click();
    await own.page.getByText("Filtered to a specific SKU variant").waitFor();
    await own.page.locator(`a[href="/inventory/${kitInvId}"]`).waitFor();
    await own.page.screenshot({
      path: path.join(evidenceDir, "9c5-inventory-catalog-integration.png"),
      fullPage: true,
    });

    // Responsive 8/8 viewports & mobile screenshot on filtered list
    for (const width of widths) {
      await own.page.setViewportSize({ width, height: 860 });
      const overflow = await own.page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth,
      );
      assert(!overflow, `Horizontal overflow at width ${width}`);
    }
    await own.page.setViewportSize({ width: 360, height: 800 });
    await own.page.screenshot({
      path: path.join(evidenceDir, "9c5-inventory-mobile.png"),
      fullPage: true,
    });
    await own.page.setViewportSize({ width: 1440, height: 900 });

    const listAxe = await new AxeBuilder({ page: own.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      listAxe.violations.filter((v) => v.impact === "critical" || v.impact === "serious").length ===
        0,
      "Axe critical/serious violations on catalog-filtered inventory",
    );

    // Navigate back from Inventory detail -> Catalog Product ("View product")
    await own.page.locator(`a[href="/inventory/${kitInvId}"]`).click();
    await own.page.getByRole("heading", { name: "Current balance" }).waitFor();
    const backProdLink = own.page.getByRole("link", { name: "View product" });
    await backProdLink.click();
    await own.page.waitForURL(new RegExp(`/products/${kitProdId}$`));

    // Archived product keeps read-only Variants while Inventory link works
    await own.page.goto(`${origin}/products/${archProdId}`);
    await own.page.getByRole("tab", { name: "Variants & SKUs" }).click();
    const archInvLink = own.page
      .locator(`main a[href="/inventory?variantId=${archVarId}"]`)
      .first();
    await archInvLink.waitFor();
    assert(
      (await own.page.locator("main").getByRole("button", { name: "Edit" }).count()) === 0,
      "Archived product variant Edit button should be hidden",
    );
    await archInvLink.click();
    await own.page.locator(`a[href="/inventory/${archInvId}"]`).waitFor();
    assert(own.consoleErrors.length === 0 && own.pageErrors.length === 0, "OWNER errors logged");
    await own.context.close();

    // 5. Same-SKU Multi-Tenant Isolation, Workspace Switch URL Sanitization, Revoked Membership & Session Expiry
    const multi = await loginMerchantBrowser(
      browser,
      origin,
      emails.multiOps,
      password,
      /kitroom/i,
    );
    await multi.page
      .getByRole("navigation", { name: /merchant workspace navigation/i })
      .getByRole("link", { name: "Products" })
      .click();
    await multi.page.locator(`main a[href="/products/${kitProdId}"]`).first().click();
    await multi.page.getByRole("tab", { name: "Variants & SKUs" }).click();
    await multi.page.locator(`main a[href="/inventory?variantId=${kitVarId}"]`).first().click();
    await multi.page.getByText("Filtered to a specific SKU variant").waitFor();
    await multi.page.locator(`a[href="/inventory/${kitInvId}"]`).waitFor();

    // Switch via WorkspaceSwitcher -> Loomcraft Goods
    await multi.page.getByRole("button", { name: /switch workspace/i }).click();
    await multi.page.getByRole("menuitemradio", { name: /loomcraft goods/i }).click();
    await multi.page.getByText(loomLocName).first().waitFor();
    await multi.page.locator(`a[href="/inventory/${loomInvId}"]`).waitFor();
    assert(
      !multi.page.url().includes(kitVarId),
      "Kitroom variantId survived workspace switch in URL",
    );
    assert(
      (await multi.page.locator(`a[href="/inventory/${kitInvId}"]`).count()) === 0,
      "Kitroom inventory row leaked into Loomcraft workspace",
    );

    // Revoke Loomcraft membership in disposable DB, refresh -> Workspace access removed
    disposable(
      `UPDATE memberships SET status='REVOKED', revoked_at=now(), updated_at=now() WHERE tenant_id='${loomTenant}' AND merchant_user_id=(SELECT id FROM merchant_users WHERE normalized_email='${emails.multiOps}');`,
    );
    multi.setAllowHttpError(true);
    await multi.page.getByRole("button", { name: "Refresh" }).click();
    await multi.page
      .getByRole("heading", { level: 1, name: /workspace access removed/i })
      .waitFor();
    multi.setAllowHttpError(false);
    assert(
      (await multi.page.locator(`a[href="/inventory/${loomInvId}"]`).count()) === 0,
      "Stale Loomcraft row remained after revocation",
    );

    // Re-enter remaining Kitroom workspace, expire session cookie, refresh -> Sign in (reason=expired)
    await multi.page.getByRole("button", { name: /kitroom/i }).click();
    await multi.page.locator(`a[href="/inventory/${kitInvId}"]`).waitFor();
    await multi.context.clearCookies();
    multi.setAllowHttpError(true);
    await multi.page.getByRole("button", { name: "Refresh" }).click();
    await multi.page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();
    await multi.page.getByText("Session expired").first().waitFor();
    multi.setAllowHttpError(false);
    assert(
      multi.consoleErrors.length === 0 && multi.pageErrors.length === 0,
      "MULTI errors logged",
    );
    await multi.context.close();

    const persistentAfter = snapshot();
    assert(
      JSON.stringify(persistentBefore) === JSON.stringify(persistentAfter),
      "Persistent Compose PostgreSQL mutated during 9C.5 acceptance!",
    );

    const verification = {
      marker: "LIVE_9C5_INVENTORY_INTEGRATION_SECURITY_OK",
      rolesVerified: ["OWNER", "MANAGER", "FULFILMENT", "CATALOG", "FINANCE"],
      catalogApiStatus: {
        list: catApiList.status,
        detail: catApiDetail.status,
        adjust: catApiAdjust.status,
        threshold: catApiThresh.status,
      },
      financeApiStatus: { list: finApiList.status, threshold: finApiThresh.status },
      fulfilmentApiStatus: { restock: fulApiRestock.status, threshold: fulApiThresh.status },
      sharedSkuTested: kitSku,
      crossTenantSwitchStrippedVariantId: true,
      archivedVariantInventoryLinkVerified: true,
      revokedMembershipClearedWorkspace: true,
      sessionExpiryRedirectedToLogin: true,
      widthsChecked: widths,
      axeListViolations: listAxe.violations.length,
      persistentBefore,
      persistentAfter,
    };

    fs.writeFileSync(
      path.join(evidenceDir, "9c5-integration-security-verification.json"),
      `${JSON.stringify(verification, null, 2)}\n`,
    );
    console.log("LIVE_9C5_INVENTORY_INTEGRATION_SECURITY_OK");
    console.log(JSON.stringify(verification, null, 2));
  } finally {
    if (browser) await browser.close();
    if (stack?.server) await new Promise((resolve) => stack.server.close(resolve));
    if (stack?.backend) stack.backend.kill();
    if (stack?.containers) disposeContainers(stack.containers);
  }
}

export { bootDisposableStack, disposeContainers, loginMerchantBrowser, registerMerchantUser };

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    console.error(error);
    process.exit(1);
  });
}
