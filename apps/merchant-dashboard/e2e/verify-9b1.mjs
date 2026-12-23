import { execSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const ROOT = path.resolve(__dirname, "../../..");
const require = createRequire(path.join(ROOT, "package.json"));
const { chromium } = require("@playwright/test");
const AxeBuilder = require("@axe-core/playwright").default;

const DIST_DIR = path.join(ROOT, "apps/merchant-dashboard/dist");
const EVIDENCE_DIR = path.join(ROOT, "docs/evidence/phase-9b");
const DISP_PG_CONTAINER = "cos-verify-9b1-pg";
const DISP_PG_PORT = 55447;
const BACKEND_PORT = 18094;
const MERCHANT_PORT = 5173;
const REDIS_DB = 13;
const VIEWPORTS = [
  { width: 320, height: 640 },
  { width: 360, height: 800 },
  { width: 390, height: 844 },
  { width: 768, height: 1024 },
  { width: 1024, height: 768 },
  { width: 1280, height: 800 },
  { width: 1440, height: 900 },
  { width: 1920, height: 1080 },
];

fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".ico": "image/x-icon",
};

function loadDotEnv(filePath) {
  const out = {};
  const raw = fs.readFileSync(filePath, "utf8");
  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const eq = trimmed.indexOf("=");
    if (eq <= 0) continue;
    const key = trimmed.slice(0, eq).trim();
    let val = trimmed.slice(eq + 1).trim();
    if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
      val = val.slice(1, -1);
    }
    out[key] = val;
  }
  return out;
}

function assert(cond, msg) {
  if (!cond) throw new Error(`ASSERTION_FAILED: ${msg}`);
}

function persistentPsqlQuery(sql) {
  return execSync(
    `docker compose exec -T postgres psql -U commerceos_admin -d commerceos -t -A -c ${JSON.stringify(sql)}`,
    { cwd: ROOT, encoding: "utf8" },
  ).trim();
}

function dispPsqlQuery(bootUser, dbName, sql) {
  return execSync(
    `docker exec -i ${DISP_PG_CONTAINER} psql -v ON_ERROR_STOP=1 -U ${bootUser} -d ${dbName} -t -A`,
    { cwd: ROOT, input: sql, encoding: "utf8" },
  ).trim();
}

async function waitForHttp(url, timeoutMs = 90_000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(url);
      if (res.status < 500) return res.status;
    } catch {
      // retry
    }
    await new Promise((r) => setTimeout(r, 500));
  }
  throw new Error(`Timed out waiting for ${url}`);
}

async function startDisposablePostgresClone(dotEnv) {
  const bootUser = dotEnv.POSTGRES_BOOTSTRAP_USER || "commerceos_admin";
  const bootPw = dotEnv.POSTGRES_BOOTSTRAP_PASSWORD;
  const dbName = dotEnv.COMMERCEOS_DB_NAME || "commerceos";
  try {
    execSync(`docker rm -f ${DISP_PG_CONTAINER}`, { stdio: "ignore" });
  } catch {
    // ignore
  }
  execSync(
    `docker run -d --name ${DISP_PG_CONTAINER} --rm -e POSTGRES_USER=${bootUser} -e POSTGRES_PASSWORD=${bootPw} -e POSTGRES_DB=${dbName} -p 127.0.0.1:${DISP_PG_PORT}:5432 postgres:16.15-alpine`,
    { cwd: ROOT, stdio: "ignore" },
  );
  for (let i = 0; i < 60; i++) {
    try {
      execSync(
        `docker exec ${DISP_PG_CONTAINER} psql -h 127.0.0.1 -U ${bootUser} -d ${dbName} -t -A -c "SELECT 1;"`,
        { stdio: "ignore" },
      );
      break;
    } catch {
      if (i === 59) throw new Error("Timed out waiting for disposable PostgreSQL");
      await new Promise((r) => setTimeout(r, 500));
    }
  }
  const rolesSql = execSync(
    `docker compose exec -T postgres pg_dumpall --roles-only -U ${bootUser}`,
    { cwd: ROOT, encoding: "utf8" },
  )
    .split(/\r?\n/)
    .filter((l) => !l.includes(`CREATE ROLE ${bootUser}`) && !l.includes(`ALTER ROLE ${bootUser}`))
    .join("\n");
  execSync(`docker exec -i ${DISP_PG_CONTAINER} psql -U ${bootUser} -d postgres`, {
    cwd: ROOT,
    input: rolesSql,
    stdio: ["pipe", "ignore", "pipe"],
  });
  const dbDump = execSync(`docker compose exec -T postgres pg_dump -U ${bootUser} -d ${dbName}`, {
    cwd: ROOT,
    maxBuffer: 64 * 1024 * 1024,
    encoding: "utf8",
  });
  execSync(
    `docker exec -i ${DISP_PG_CONTAINER} psql -v ON_ERROR_STOP=1 -U ${bootUser} -d ${dbName}`,
    {
      cwd: ROOT,
      input: dbDump,
      stdio: ["pipe", "ignore", "inherit"],
    },
  );
}

function startMerchantSpaProxy(distDir, apiPort, listenPort) {
  const resolvedDist = path.resolve(distDir);
  const server = http.createServer((req, res) => {
    const reqUrl = req.url || "/";
    const reqPath = reqUrl.split("?")[0];

    if (reqPath.startsWith("/api/")) {
      const upstreamReq = http.request(
        {
          hostname: "127.0.0.1",
          port: apiPort,
          method: req.method,
          path: reqUrl,
          headers: { ...req.headers, host: `localhost:${listenPort}` },
        },
        (upstreamRes) => {
          res.writeHead(upstreamRes.statusCode || 502, upstreamRes.headers);
          upstreamRes.pipe(res);
        },
      );
      upstreamReq.on("error", (err) => {
        if (!res.headersSent) res.writeHead(502, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ code: "UPSTREAM_ERROR", detail: err.message }));
      });
      req.pipe(upstreamReq);
      return;
    }

    const safeRel = path.normalize(reqPath).replace(/^(\.\.(\/|\\|$))+/, "");
    const candidate = path.join(resolvedDist, safeRel === "/" ? "index.html" : safeRel);
    const isFile =
      candidate.startsWith(resolvedDist) &&
      fs.existsSync(candidate) &&
      fs.statSync(candidate).isFile();

    if (isFile) {
      const ext = path.extname(candidate).toLowerCase();
      res.writeHead(200, {
        "Content-Type": MIME_TYPES[ext] || "application/octet-stream",
        "X-Content-Type-Options": "nosniff",
      });
      fs.createReadStream(candidate).pipe(res);
      return;
    }

    res.writeHead(200, {
      "Content-Type": "text/html; charset=utf-8",
      "X-Content-Type-Options": "nosniff",
      "Cache-Control": "no-store",
    });
    fs.createReadStream(path.join(resolvedDist, "index.html")).pipe(res);
  });

  return new Promise((resolve) => {
    server.listen(listenPort, "127.0.0.1", () => resolve(server));
  });
}

async function runAxe(page, label) {
  const results = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
    .analyze();
  const critical = results.violations.filter((v) => v.impact === "critical");
  const serious = results.violations.filter((v) => v.impact === "serious");
  assert(
    critical.length === 0 && serious.length === 0,
    `Axe violations on ${label}: ${JSON.stringify(
      [...critical, ...serious].map((v) => ({ id: v.id, impact: v.impact, nodes: v.nodes.length })),
    )}`,
  );
  return {
    label,
    critical: critical.length,
    serious: serious.length,
    total: results.violations.length,
  };
}

function extractCookieHeader(setCookieHeaders) {
  return setCookieHeaders.map((h) => h.split(";")[0]).join("; ");
}

async function registerMerchant(backendOrigin, merchantOrigin, email, password, displayName) {
  const csrfRes = await fetch(`${backendOrigin}/api/v1/auth/csrf`, {
    headers: { Origin: merchantOrigin },
  });
  const csrfJson = await csrfRes.json();
  const cookies = csrfRes.headers.getSetCookie ? csrfRes.headers.getSetCookie() : [];
  const res = await fetch(`${backendOrigin}/api/v1/auth/register`, {
    method: "POST",
    headers: {
      Origin: merchantOrigin,
      "Content-Type": "application/json",
      "X-CSRF-Token": csrfJson.csrfToken,
      Cookie: extractCookieHeader(cookies),
    },
    body: JSON.stringify({ email, password, displayName }),
  });
  assert(res.status === 202, `Register failed for ${email}: ${res.status}`);
}

async function main() {
  assert(fs.existsSync(path.join(DIST_DIR, "index.html")), "dist/index.html missing — run build");
  const dotEnv = loadDotEnv(path.join(ROOT, ".env"));
  const bootUser = dotEnv.POSTGRES_BOOTSTRAP_USER || "commerceos_admin";
  const dbName = dotEnv.COMMERCEOS_DB_NAME || "commerceos";

  const readPersist = () => ({
    tenants: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM tenants;"), 10),
    publishedProducts: Number.parseInt(
      persistentPsqlQuery("SELECT count(*) FROM products WHERE status='PUBLISHED';"),
      10,
    ),
    orders: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM orders;"), 10),
    carts: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM carts;"), 10),
    shoppers: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM shopper_identities;"), 10),
    merchantUsers: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM merchant_users;"), 10),
    memberships: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM memberships;"), 10),
    flywayOk: Number.parseInt(
      persistentPsqlQuery("SELECT count(*) FROM flyway_schema_history WHERE success=true;"),
      10,
    ),
    flywayFailed: Number.parseInt(
      persistentPsqlQuery("SELECT count(*) FROM flyway_schema_history WHERE NOT success;"),
      10,
    ),
    forceRls: Number.parseInt(
      persistentPsqlQuery(
        "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relrowsecurity AND c.relforcerowsecurity;",
      ),
      10,
    ),
  });
  const persistInitial = readPersist();
  await startDisposablePostgresClone(dotEnv);

  const backendOrigin = `http://127.0.0.1:${BACKEND_PORT}`;
  const merchantOrigin = `http://localhost:${MERCHANT_PORT}`;
  const dispDbUrl = `jdbc:postgresql://127.0.0.1:${DISP_PG_PORT}/${dbName}`;
  const backendProc = spawn(
    "java",
    [
      "-jar",
      path.join(ROOT, "apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar"),
      "--spring.profiles.active=local",
      `--server.port=${BACKEND_PORT}`,
      `--spring.data.redis.database=${REDIS_DB}`,
    ],
    {
      cwd: ROOT,
      env: {
        ...process.env,
        ...dotEnv,
        COMMERCEOS_DB_URL: dispDbUrl,
        COMMERCEOS_TENANCY_SEED_DEMO_TENANTS: "false",
        COMMERCEOS_AUTH_TRUSTED_ORIGINS_MERCHANT: merchantOrigin,
      },
      stdio: ["ignore", "pipe", "pipe"],
    },
  );
  backendProc.stderr.on("data", (d) => process.stderr.write(`[api-err] ${d}`));

  const catalogEmail = "verify-catalog-9b1@commerceos.example";
  const fulfilmentEmail = "verify-readonly-9b1@commerceos.example";
  const testPassword = `Ephemeral#${crypto.randomBytes(10).toString("hex")}`;

  let spaServer = null;
  let browser = null;
  const axeChecks = [];
  const viewportChecks = [];
  const consoleErrors = [];
  const expectedSecurityProbe403s = [];
  let allowExpected403 = false;
  const pageErrors = [];
  const checks = [];

  try {
    await waitForHttp(`${backendOrigin}/actuator/health`, 90_000);
    spaServer = await startMerchantSpaProxy(DIST_DIR, BACKEND_PORT, MERCHANT_PORT);

    const tenantsRaw = dispPsqlQuery(
      bootUser,
      dbName,
      "SELECT id || '|' || slug || '|' || name FROM tenants ORDER BY slug;",
    );
    const tenants = tenantsRaw
      .split(/\r?\n/)
      .filter(Boolean)
      .map((line) => {
        const [id, slug, name] = line.split("|");
        return { id, slug, name };
      });
    const kitroom = tenants.find((t) => t.slug.includes("kitroom")) ?? tenants[0];
    const loomcraft = tenants.find((t) => t.slug.includes("loomcraft")) ?? tenants[1];

    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      catalogEmail,
      testPassword,
      "Catalog Writer",
    );
    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      fulfilmentEmail,
      testPassword,
      "Fulfilment Reader",
    );

    dispPsqlQuery(
      bootUser,
      dbName,
      `
      UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN ('${catalogEmail}', '${fulfilmentEmail}');

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${catalogEmail}';

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${loomcraft.id}', id, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${catalogEmail}';

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'FULFILMENT', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${fulfilmentEmail}';
      `,
    );

    // Count seeded products per tenant in disposable PG
    const kitroomCount = Number.parseInt(
      dispPsqlQuery(
        bootUser,
        dbName,
        `SELECT count(*) FROM products WHERE tenant_id = '${kitroom.id}';`,
      ),
      10,
    );
    const loomcraftCount = Number.parseInt(
      dispPsqlQuery(
        bootUser,
        dbName,
        `SELECT count(*) FROM products WHERE tenant_id = '${loomcraft.id}';`,
      ),
      10,
    );
    assert(
      kitroomCount >= 3 && loomcraftCount >= 1,
      `Unexpected counts: K=${kitroomCount} L=${loomcraftCount}`,
    );

    browser = await chromium.launch({ headless: true });

    // --- Context 1: Multi-tenant CATALOG user ---
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();
    page.on("console", (msg) => {
      if (msg.type() === "error") {
        const text = msg.text();
        if (allowExpected403 && text.includes("status of 403")) {
          expectedSecurityProbe403s.push(text);
        } else {
          consoleErrors.push(text);
        }
      }
    });
    page.on("pageerror", (err) => pageErrors.push(err.message));

    await page.goto(`${merchantOrigin}/auth/login`, { waitUntil: "networkidle" });
    await page.getByLabel("Work email").fill(catalogEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /select a workspace/i }).waitFor();
    await page.getByRole("button", { name: new RegExp(kitroom.name, "i") }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();

    // Navigate to /products via sidebar
    await page.getByRole("link", { name: "Products", exact: true }).click();
    await page.getByRole("heading", { level: 1, name: "Products" }).waitFor();
    await page.getByRole("button", { name: "Inspect" }).first().waitFor();
    const initialKitroomRows = await page.locator("tbody tr").count();
    assert(
      initialKitroomRows === kitroomCount,
      `Expected ${kitroomCount} Kitroom rows, got ${initialKitroomRows}`,
    );
    const kitroomFirstTitle = (
      await page.locator("tbody tr td button span").first().textContent()
    )?.trim();
    checks.push({
      id: "B01-B04",
      status: "PASS",
      detail: `Kitroom listed ${initialKitroomRows} products`,
    });

    // Capture full desktop screenshot
    axeChecks.push(await runAxe(page, "products-kitroom-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b1-products-desktop.png"),
      fullPage: true,
    });

    // Status filter -> PUBLISHED then DRAFT
    await page.getByLabel("Filter by status").selectOption("PUBLISHED");
    await page.waitForFunction(() => !document.querySelector('[data-slot="skeleton"]'));
    await page.getByRole("button", { name: "Inspect" }).first().waitFor();
    const pubRows = await page.locator("tbody tr").count();
    assert(pubRows >= 1, "Expected published products");
    await page.getByLabel("Filter by status").selectOption("DRAFT");
    await page.waitForFunction(() => !document.querySelector('[data-slot="skeleton"]'));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b1-products-draft-filter.png"),
      fullPage: false,
    });
    checks.push({
      id: "B05-B07",
      status: "PASS",
      detail: `Status filters exercised (published=${pubRows})`,
    });

    // Reset filter and test loaded-page text filter
    await page.getByLabel("Filter by status").selectOption("");
    await page.getByRole("button", { name: "Inspect" }).first().waitFor();
    await page.getByLabel(/Filter loaded page/i).fill(kitroomFirstTitle.slice(0, 6));
    const filteredRows = await page.locator("tbody tr").count();
    assert(
      filteredRows >= 1 && filteredRows <= kitroomCount,
      `Unexpected loaded-page filter count ${filteredRows}`,
    );
    await page.getByLabel(/Filter loaded page/i).fill("__NONEXISTENT_PRODUCT__");
    await page.getByText(/No items on this page match your text filter/i).waitFor();
    await page.getByRole("button", { name: "Clear filters" }).click();
    await page.getByRole("button", { name: "Inspect" }).first().waitFor();
    checks.push({ id: "B08", status: "PASS", detail: "Honest loaded-page text filter verified" });

    // Confirm production FailClosedEntitlementChecker blocks POST /merchant/products (403) until Phase 10E
    allowExpected403 = true;
    const createBlockedStatus = await page.evaluate(async (tenantId) => {
      const sessionRes = await fetch("/api/v1/auth/session", { credentials: "include" });
      const { csrfToken } = await sessionRes.json();
      const res = await fetch("/api/v1/merchant/products", {
        method: "POST",
        credentials: "include",
        headers: {
          "Content-Type": "application/json",
          "X-CSRF-Token": csrfToken,
          "X-Tenant-Id": tenantId,
        },
        body: JSON.stringify({
          title: "Entitlement Probe",
          slug: "entitlement-probe-9b1",
          taxClass: "STANDARD",
          hsnCode: "61091000",
          countryOfOrigin: "IN",
        }),
      });
      return res.status;
    }, kitroom.id);
    allowExpected403 = false;
    assert(
      createBlockedStatus === 403,
      `Expected fail-closed 403 on POST /products, got ${createBlockedStatus}`,
    );
    checks.push({
      id: "B00-ENTITLEMENT",
      status: "PASS",
      detail:
        "FailClosedEntitlementChecker blocks POST /merchant/products with 403 until Phase 10E",
    });

    // Seed 5 temporary draft products directly into disposable PG clone (7 + 5 = 12) for real keyset pagination & archive tests
    const tempIdsRaw = dispPsqlQuery(
      bootUser,
      dbName,
      `
      INSERT INTO products (id, tenant_id, title, slug, description, status, tax_class, hsn_code, country_of_origin, cod_allowed, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', 'Pagination Probe ' || g, 'pagination-probe-9b1-' || g,
             'Temporary product for 9B.1 live pagination and archive verification.',
             'DRAFT', 'STANDARD', '61091000', 'IN', false, 1,
             now() + (g || ' seconds')::interval, now() + (g || ' seconds')::interval
      FROM generate_series(1, 5) AS g
      RETURNING id;
      `,
    );
    const createdTempIds = tempIdsRaw
      .split(/\r?\n/)
      .filter((line) => /^[0-9a-f-]{36}$/i.test(line.trim()))
      .map((line) => line.trim());
    assert(
      createdTempIds.length === 5,
      `Expected 5 temp products inserted, got ${createdTempIds.length} (${tempIdsRaw})`,
    );

    // Switch rows-per-page control to 10 and refresh (7 + 5 = 12 products -> 2 pages!) while staying in active workspace
    await page.getByLabel("Rows per page").selectOption("10");
    await page.getByRole("button", { name: "Refresh" }).click();
    await page.waitForFunction(
      () =>
        document.querySelectorAll("tbody tr").length === 10 &&
        !document.querySelector('[data-slot="skeleton"]'),
    );
    const page1Count = await page.locator("tbody tr").count();
    assert(page1Count === 10, `Expected 10 rows on page 1, got ${page1Count}`);
    await page.getByRole("button", { name: "Next" }).click();
    await page.getByText(/Page 2/).waitFor();
    await page.waitForFunction(() => !document.querySelector('[data-slot="skeleton"]'));
    await page.getByRole("button", { name: "Inspect" }).first().waitFor();
    const page2Count = await page.locator("tbody tr").count();
    assert(page2Count === 2, `Expected 2 rows on page 2, got ${page2Count}`);
    await page.getByRole("button", { name: "Previous" }).click();
    await page.getByText(/Page 1/).waitFor();
    checks.push({
      id: "B09-B10",
      status: "PASS",
      detail: `Real keyset pagination Page 1 (${page1Count}) -> Page 2 (${page2Count}) -> Page 1`,
    });

    // Inspect product detail drawer + Archive one temporary draft product
    await page.getByRole("button", { name: "Inspect" }).first().click();
    const drawer = page.getByRole("dialog");
    await drawer.waitFor();
    await drawer.getByText(/Temporary product for 9B.1/i).waitFor();
    axeChecks.push(await runAxe(page, "products-detail-drawer-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b1-product-detail-drawer.png"),
      fullPage: false,
    });
    await drawer.getByRole("button", { name: "Archive product" }).click();
    const confirmDialog = page.getByRole("dialog").filter({ hasText: "Archive product" }).last();
    await confirmDialog.getByRole("button", { name: "Archive product" }).click();
    await page.getByText("Product archived").waitFor();
    await drawer.getByRole("button", { name: "Done" }).click();
    checks.push({
      id: "B11-B15",
      status: "PASS",
      detail: "Detail drawer and If-Match archive mutation verified",
    });

    // Switch workspace -> Loomcraft Goods -> zero Kitroom leakage
    await page
      .getByRole("button", { name: new RegExp(`Switch workspace.*${kitroom.name}`, "i") })
      .click();
    await page.getByRole("menuitemradio", { name: new RegExp(loomcraft.name, "i") }).click();
    await page.waitForFunction((expectedName) => {
      const desc = document.querySelector('[data-slot="page-header"] p')?.textContent || "";
      return desc.includes(expectedName) && !document.querySelector('[data-slot="skeleton"]');
    }, loomcraft.name);
    await page.getByRole("button", { name: "Inspect" }).first().waitFor();
    const loomBody = await page.textContent("table");
    assert(!loomBody.includes("Pagination Probe"), "Kitroom product leaked into Loomcraft table!");
    const loomRows = await page.locator("tbody tr").count();
    assert(
      loomRows === loomcraftCount,
      `Expected ${loomcraftCount} Loomcraft rows, got ${loomRows}`,
    );
    checks.push({
      id: "B16-B17",
      status: "PASS",
      detail: `Cross-tenant switch isolated (${loomRows} Loomcraft rows, 0 Kitroom leakage)`,
    });

    // Responsive check across all 8 viewports
    for (const vp of VIEWPORTS) {
      await page.setViewportSize(vp);
      await page.waitForTimeout(100);
      const overflow = await page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth + 1,
      );
      assert(!overflow, `Horizontal overflow at ${vp.width}x${vp.height}`);
      viewportChecks.push({ width: vp.width, height: vp.height, overflow });
    }
    await page.setViewportSize({ width: 390, height: 844 });
    axeChecks.push(await runAxe(page, "products-loomcraft-390"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b1-products-mobile.png"),
      fullPage: true,
    });
    await context.close();

    // --- Context 2: Read-only FULFILMENT user (CATALOG_READ only, zero CATALOG_WRITE) ---
    const roCtx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const roPage = await roCtx.newPage();
    roPage.on("console", (msg) => {
      if (msg.type() === "error") {
        const text = msg.text();
        if (allowExpected403 && text.includes("status of 403")) {
          expectedSecurityProbe403s.push(`[ro] ${text}`);
        } else {
          consoleErrors.push(`[ro] ${text}`);
        }
      }
    });
    await roPage.goto(`${merchantOrigin}/auth/login`, { waitUntil: "networkidle" });
    await roPage.getByLabel("Work email").fill(fulfilmentEmail);
    await roPage.getByLabel("Password", { exact: true }).fill(testPassword);
    await roPage.getByRole("button", { name: "Sign in" }).click();
    await roPage.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    await roPage.getByRole("link", { name: "Products", exact: true }).click();
    await roPage.getByRole("button", { name: "Inspect" }).first().waitFor();
    const archiveBtns = await roPage.getByRole("button", { name: "Archive" }).count();
    assert(archiveBtns === 0, `Read-only user saw ${archiveBtns} Archive buttons`);
    // Also verify backend independently denies archive POST (403)
    allowExpected403 = true;
    const deniedStatus = await roPage.evaluate(
      async ({ tenantId, productId }) => {
        const sessionRes = await fetch("/api/v1/auth/session", { credentials: "include" });
        const { csrfToken } = await sessionRes.json();
        const res = await fetch(`/api/v1/merchant/products/${productId}/archive`, {
          method: "POST",
          credentials: "include",
          headers: {
            "X-CSRF-Token": csrfToken,
            "X-Tenant-Id": tenantId,
            "If-Match": '"1"',
          },
        });
        return res.status;
      },
      { tenantId: kitroom.id, productId: createdTempIds[1] },
    );
    allowExpected403 = false;
    assert(deniedStatus === 403, `Expected 403 for read-only archive POST, got ${deniedStatus}`);
    checks.push({
      id: "B18-B20",
      status: "PASS",
      detail: "CATALOG_READ-only UI hiding and backend 403 enforcement verified",
    });
    await roCtx.close();

    assert(consoleErrors.length === 0, `Console errors: ${consoleErrors.join(" | ")}`);
    assert(pageErrors.length === 0, `Page errors: ${pageErrors.join(" | ")}`);

    const persistFinal = readPersist();
    assert(
      JSON.stringify(persistInitial) === JSON.stringify(persistFinal),
      `Persistent DB mutated! before=${JSON.stringify(persistInitial)} after=${JSON.stringify(persistFinal)}`,
    );

    const evidence = {
      checkpoint: "9B.1",
      marker: "LIVE_9B1_CATALOG_LIST_OK",
      verifiedAt: new Date().toISOString(),
      kitroomSeededCount: kitroomCount,
      loomcraftSeededCount: loomcraftCount,
      tempProductsCreatedInDisposablePg: createdTempIds.length,
      checks,
      axeChecks,
      viewportChecks,
      consoleErrorCount: consoleErrors.length,
      expectedSecurityProbe403Count: expectedSecurityProbe403s.length,
      pageErrorCount: pageErrors.length,
      persistentDbUnchanged: true,
      persistentDbSnapshot: persistFinal,
    };
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "9b1-catalog-list-verification.json"),
      JSON.stringify(evidence, null, 2) + "\n",
    );
    console.log("LIVE_9B1_CATALOG_LIST_OK");
  } finally {
    if (browser) await browser.close();
    if (spaServer) await new Promise((r) => spaServer.close(r));
    backendProc.kill("SIGTERM");
    try {
      execSync(`docker rm -f ${DISP_PG_CONTAINER}`, { stdio: "ignore" });
    } catch {
      // ignore
    }
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
