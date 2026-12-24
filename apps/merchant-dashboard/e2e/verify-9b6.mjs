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
const DISP_PG_CONTAINER = "cos-verify-9b6-pg";
const DISP_PG_PORT = 55452;
const BACKEND_PORT = 18089;
const MERCHANT_PORT = 5173;
const REDIS_DB = 10;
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

function signStorefrontHeaders(base64Secret, method, requestUriPath, host) {
  const secret = Buffer.from(base64Secret.trim(), "base64");
  const ts = String(Math.floor(Date.now() / 1000));
  const payload = `STOREFRONT_HOST\n${method.toUpperCase()}\n${requestUriPath}\n${ts}\n${host}`;
  const sig = crypto.createHmac("sha256", secret).update(payload, "utf8").digest("hex");
  return {
    "X-Internal-Tenant-Host": host,
    "X-Internal-Tenant-Timestamp": ts,
    "X-Internal-Tenant-Signature": sig,
  };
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

function flushIsolatedRedis(dotEnv) {
  const redisPw = dotEnv.COMMERCEOS_REDIS_PASSWORD || "";
  const authArg = redisPw ? `-a ${redisPw} --no-auth-warning` : "";
  try {
    execSync(`docker compose exec -T redis redis-cli ${authArg} -n ${REDIS_DB} FLUSHDB`, {
      cwd: ROOT,
      stdio: "ignore",
    });
  } catch {
    // ignore
  }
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
  await page.evaluate(() => window.scrollTo(0, 0));
  const results = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
    .analyze();
  const critical = results.violations.filter((v) => v.impact === "critical");
  const serious = results.violations.filter((v) => v.impact === "serious");
  assert(
    critical.length === 0 && serious.length === 0,
    `Axe violations on ${label}: ${JSON.stringify(
      [...critical, ...serious].map((v) => ({
        id: v.id,
        impact: v.impact,
        nodes: v.nodes.map((n) => ({ target: n.target, html: n.html })),
      })),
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
  const hmacSecret = dotEnv.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET;
  assert(hmacSecret, "COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET missing");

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
  flushIsolatedRedis(dotEnv);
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

  const editorEmail = "verify-editor-9b6@commerceos.example";
  const fulfilEmail = "verify-fulfil-9b6@commerceos.example";
  const testPassword = `Ephemeral#${crypto.randomBytes(10).toString("hex")}`;

  let spaServer = null;
  let browser = null;
  const axeChecks = [];
  const viewportChecks = [];
  const consoleErrors = [];
  const expectedSecurityProbeErrors = [];
  let allowExpectedHttpErrors = false;
  const pageErrors = [];
  const checks = [];

  try {
    await waitForHttp(`${backendOrigin}/actuator/health`, 90_000);
    spaServer = await startMerchantSpaProxy(DIST_DIR, BACKEND_PORT, MERCHANT_PORT);

    const tenants = dispPsqlQuery(
      bootUser,
      dbName,
      "SELECT t.id || '|' || t.slug || '|' || t.name || '|' || td.normalized_host FROM tenants t JOIN tenant_domains td ON td.tenant_id = t.id AND td.primary_flag = true ORDER BY t.slug;",
    )
      .split(/\r?\n/)
      .filter(Boolean)
      .map((line) => {
        const [id, slug, name, host] = line.split("|");
        return { id, slug, name, host };
      });
    const kitroom = tenants.find((t) => t.slug === "kitroom");
    const loomcraft = tenants.find((t) => t.slug === "loomcraft");

    const kitProductId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM products WHERE tenant_id='${kitroom.id}' AND slug='aero-training-knit-top' LIMIT 1;`,
    );
    const loomProductId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM products WHERE tenant_id='${loomcraft.id}' AND status='PUBLISHED' LIMIT 1;`,
    );
    const loomVariantId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM product_variants WHERE tenant_id='${loomcraft.id}' LIMIT 1;`,
    );
    const loomAddonId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM addon_definitions WHERE tenant_id='${loomcraft.id}' LIMIT 1;`,
    );
    const loomCollectionId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM collections WHERE tenant_id='${loomcraft.id}' LIMIT 1;`,
    );
    const loomSizeGuideId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM size_guides WHERE tenant_id='${loomcraft.id}' LIMIT 1;`,
    );

    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      editorEmail,
      testPassword,
      "Catalog Closure Lead",
    );
    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      fulfilEmail,
      testPassword,
      "Fulfilment Viewer",
    );
    dispPsqlQuery(
      bootUser,
      dbName,
      `
      UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN ('${editorEmail}', '${fulfilEmail}');
      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${editorEmail}';
      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${loomcraft.id}', id, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${editorEmail}';
      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'FULFILMENT', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${fulfilEmail}';
      `,
    );

    browser = await chromium.launch({ headless: true });
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();
    page.on("console", (msg) => {
      if (msg.type() === "error") {
        const text = msg.text();
        if (
          allowExpectedHttpErrors &&
          (text.includes("status of 403") ||
            text.includes("status of 404") ||
            text.includes("status of 412") ||
            text.includes("status of 422"))
        ) {
          expectedSecurityProbeErrors.push(text);
        } else {
          consoleErrors.push(text);
        }
      }
    });
    page.on("pageerror", (err) => pageErrors.push(err.message));

    await page.goto(`${merchantOrigin}/auth/login`, { waitUntil: "networkidle" });
    await page.getByLabel("Work email").fill(editorEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /select a workspace/i }).waitFor();
    await page.getByRole("button", { name: /Kitroom/i }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();

    const nav = page.getByRole("navigation", { name: "Merchant workspace navigation" });

    // Journey 1: Products list + overview screenshot + axe
    await nav.getByRole("link", { name: "Products", exact: true }).click();
    await page.getByRole("heading", { level: 1, name: "Products" }).waitFor();
    await page.getByRole("button", { name: "Inspect" }).first().waitFor();
    axeChecks.push(await runAxe(page, "products-list-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b6-catalog-overview-desktop.png"),
      fullPage: false,
    });

    // Journey 2: Open editor -> verify taxonomyDirty contextual discard dialog live!
    await page
      .locator("tbody tr")
      .filter({ hasText: /Aero Training Knit Top/i })
      .first()
      .getByRole("link", { name: /Edit|View/i })
      .click();
    await page.getByRole("heading", { level: 1, name: /Aero Training Knit Top/i }).waitFor();
    await page.getByRole("tab", { name: "Categories & Attributes" }).click();
    await page.waitForFunction(() => !document.querySelector('[data-slot="skeleton"]'));
    const firstCatCheckbox = page.locator('input[type="checkbox"]').first();
    await firstCatCheckbox.click();
    await page.getByRole("tab", { name: "Details" }).click();
    const dirtyDialog = page.getByRole("dialog");
    await dirtyDialog.getByText("Discard unsaved taxonomy changes?").waitFor();
    axeChecks.push(await runAxe(page, "taxonomy-dirty-dialog-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b6-catalog-taxonomy-dirty-dialog.png"),
      fullPage: false,
    });
    await dirtyDialog.getByRole("button", { name: "Discard and switch" }).click();
    await page.getByRole("heading", { name: "Product metadata" }).waitFor();
    checks.push({
      id: "9B6-DIRTY-GUARD",
      status: "PASS",
      detail:
        "Unsaved taxonomy edits triggered contextual discard dialog and cleared cleanly on Discard and switch",
    });

    // Journey 3: All 6 cross-tenant isolation probes + stale If-Match 412 + all 4 fail-closed entitlements
    allowExpectedHttpErrors = true;
    const securityMatrix = await page.evaluate(
      async ({
        kitroomId,
        kitProductId,
        loomProductId,
        loomVariantId,
        loomAddonId,
        loomCollectionId,
        loomSizeGuideId,
      }) => {
        const s = await (await fetch("/api/v1/auth/session", { credentials: "include" })).json();
        const getHeaders = { "X-Tenant-Id": kitroomId };
        const postHeaders = {
          "Content-Type": "application/json",
          "X-Tenant-Id": kitroomId,
          "X-CSRF-Token": s?.csrfToken ?? "",
        };

        const crossTenant = {
          products: (
            await fetch(`/api/v1/merchant/products/${loomProductId}`, {
              credentials: "include",
              headers: getHeaders,
            })
          ).status,
          variants: (
            await fetch(`/api/v1/merchant/products/${loomProductId}/variants/${loomVariantId}`, {
              credentials: "include",
              headers: getHeaders,
            })
          ).status,
          addons: loomAddonId
            ? (
                await fetch(`/api/v1/merchant/addons/${loomAddonId}`, {
                  credentials: "include",
                  headers: getHeaders,
                })
              ).status
            : "SKIPPED_NO_SEED",
          images: (
            await fetch(`/api/v1/merchant/products/${loomProductId}/images`, {
              credentials: "include",
              headers: getHeaders,
            })
          ).status,
          collections: loomCollectionId
            ? (
                await fetch(`/api/v1/merchant/collections/${loomCollectionId}`, {
                  credentials: "include",
                  headers: getHeaders,
                })
              ).status
            : "SKIPPED_NO_SEED",
          sizeGuides: loomSizeGuideId
            ? (
                await fetch(`/api/v1/merchant/size-guides/${loomSizeGuideId}`, {
                  credentials: "include",
                  headers: getHeaders,
                })
              ).status
            : "SKIPPED_NO_SEED",
        };

        const staleIfMatch = (
          await fetch(`/api/v1/merchant/products/${kitProductId}`, {
            method: "PATCH",
            credentials: "include",
            headers: { ...postHeaders, "If-Match": '"999"' },
            body: JSON.stringify({ title: "Should Conflict" }),
          })
        ).status;

        const entitlements = {
          createProduct: (
            await fetch("/api/v1/merchant/products", {
              method: "POST",
              credentials: "include",
              headers: postHeaders,
              body: JSON.stringify({
                title: "Blocked Draft",
                slug: "blocked-draft-9b6",
                taxClass: "STANDARD",
                hsnCode: "61091000",
                countryOfOrigin: "IN",
                codAllowed: true,
              }),
            })
          ).status,
          createVariant: (
            await fetch(`/api/v1/merchant/products/${kitProductId}/variants`, {
              method: "POST",
              credentials: "include",
              headers: postHeaders,
              body: JSON.stringify({
                sku: "BLK-9B6-01",
                pricePaise: 99900,
                weightG: 200,
                options: [],
              }),
            })
          ).status,
          createAddon: (
            await fetch("/api/v1/merchant/addons", {
              method: "POST",
              credentials: "include",
              headers: postHeaders,
              body: JSON.stringify({
                code: "blk_9b6",
                type: "TEXT",
                label: "Blocked",
                pricePaise: 1000,
              }),
            })
          ).status,
          createMediaUpload: (
            await fetch("/api/v1/merchant/media/uploads", {
              method: "POST",
              credentials: "include",
              headers: postHeaders,
              body: JSON.stringify({
                productId: kitProductId,
                contentType: "image/png",
                sizeBytes: 128,
                altText: "Blocked entitlement probe image",
              }),
            })
          ).status,
        };

        return { crossTenant, staleIfMatch, entitlements };
      },
      {
        kitroomId: kitroom.id,
        kitProductId,
        loomProductId,
        loomVariantId,
        loomAddonId,
        loomCollectionId,
        loomSizeGuideId,
      },
    );
    allowExpectedHttpErrors = false;

    for (const [resName, status] of Object.entries(securityMatrix.crossTenant)) {
      if (status !== "SKIPPED_NO_SEED") {
        assert(
          status === 404 || status === 403,
          `Cross-tenant ${resName} leaked with status ${status}`,
        );
      }
    }
    assert(
      securityMatrix.staleIfMatch === 412,
      `Expected 412 on stale If-Match, got ${securityMatrix.staleIfMatch}`,
    );
    for (const [ep, status] of Object.entries(securityMatrix.entitlements)) {
      assert(status === 403, `Expected fail-closed 403 on ${ep}, got ${status}`);
    }
    checks.push({
      id: "9B6-SECURITY-MATRIX",
      status: "PASS",
      detail: `Cross-tenant blocked=${JSON.stringify(securityMatrix.crossTenant)}; stale If-Match=${securityMatrix.staleIfMatch}; fail-closed entitlements=${JSON.stringify(securityMatrix.entitlements)}`,
    });

    // Journey 4: Real HMAC storefront parity check (product + collection)
    const sfProdPath = "/api/v1/storefront/products/aero-training-knit-top";
    const sfProdRes = await fetch(`${backendOrigin}${sfProdPath}`, {
      headers: signStorefrontHeaders(hmacSecret, "GET", sfProdPath, kitroom.host),
    });
    assert(sfProdRes.status === 200, `Storefront product GET failed: ${sfProdRes.status}`);
    const sfProdJson = await sfProdRes.json();
    assert(sfProdJson.slug === "aero-training-knit-top", "Unexpected storefront product slug");

    const sfColsPath = "/api/v1/storefront/collections";
    const sfColsRes = await fetch(`${backendOrigin}${sfColsPath}`, {
      headers: signStorefrontHeaders(hmacSecret, "GET", sfColsPath, kitroom.host),
    });
    assert(sfColsRes.status === 200, `Storefront collections GET failed: ${sfColsRes.status}`);
    const sfColsJson = await sfColsRes.json();
    assert(
      Array.isArray(sfColsJson.items) && sfColsJson.items.length >= 1,
      "No storefront collections",
    );

    // Cross-tenant storefront check: Loomcraft host cannot see Kitroom product
    const sfCrossRes = await fetch(`${backendOrigin}${sfProdPath}`, {
      headers: signStorefrontHeaders(hmacSecret, "GET", sfProdPath, loomcraft.host),
    });
    assert(sfCrossRes.status === 404, `Storefront cross-tenant leaked: ${sfCrossRes.status}`);
    checks.push({
      id: "9B6-STOREFRONT-PARITY",
      status: "PASS",
      detail: `Kitroom product/collections 200; Loomcraft cross-tenant storefront GET blocked (${sfCrossRes.status})`,
    });

    // Journey 5: Switch to Loomcraft & verify Collections/Size guides routes + axe + 8/8 viewports
    await page.getByRole("button", { name: /Switch workspace \(current: Kitroom\)/i }).click();
    await page.getByRole("menuitemradio", { name: /Loomcraft Goods/i }).click();
    await page
      .getByRole("button", { name: /Switch workspace \(current: Loomcraft Goods\)/i })
      .waitFor();
    await nav.getByRole("link", { name: "Collections", exact: true }).click();
    await page.getByRole("heading", { level: 1, name: "Collections" }).waitFor();
    await page.waitForFunction(() => !document.querySelector('[data-slot="skeleton"]'));
    axeChecks.push(await runAxe(page, "collections-loomcraft-1440"));

    await nav.getByRole("link", { name: "Size guides", exact: true }).click();
    await page.getByRole("heading", { level: 1, name: "Size guides" }).waitFor();
    await page.waitForFunction(() => !document.querySelector('[data-slot="skeleton"]'));
    axeChecks.push(await runAxe(page, "size-guides-loomcraft-1440"));

    for (const vp of VIEWPORTS) {
      await page.setViewportSize(vp);
      await page.waitForTimeout(100);
      const overflow = await page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth + 1,
      );
      assert(!overflow, `Horizontal overflow at ${vp.width}x${vp.height}`);
      viewportChecks.push({ width: vp.width, height: vp.height, overflow });
    }
    await context.close();

    // Journey 6: FULFILMENT read-only RBAC verification
    const roContext = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const roPage = await roContext.newPage();
    roPage.on("console", (msg) => {
      if (msg.type() === "error") {
        const text = msg.text();
        if (allowExpectedHttpErrors && text.includes("status of 403")) {
          expectedSecurityProbeErrors.push(text);
        } else {
          consoleErrors.push(text);
        }
      }
    });
    roPage.on("pageerror", (err) => pageErrors.push(err.message));

    await roPage.goto(`${merchantOrigin}/auth/login`, { waitUntil: "networkidle" });
    await roPage.getByLabel("Work email").fill(fulfilEmail);
    await roPage.getByLabel("Password", { exact: true }).fill(testPassword);
    await roPage.getByRole("button", { name: "Sign in" }).click();
    await roPage.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    await roPage
      .getByRole("navigation", { name: "Merchant workspace navigation" })
      .getByRole("link", { name: "Products", exact: true })
      .click();
    await roPage.getByRole("heading", { level: 1, name: "Products" }).waitFor();
    assert(
      (await roPage.getByRole("link", { name: /Add product/i }).count()) === 0,
      "Read-only saw Add product",
    );
    allowExpectedHttpErrors = true;
    const roStatus = await roPage.evaluate(
      async ({ kitroomId, kitProductId }) => {
        const s = await (await fetch("/api/v1/auth/session", { credentials: "include" })).json();
        const res = await fetch(`/api/v1/merchant/products/${kitProductId}`, {
          method: "PATCH",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-Tenant-Id": kitroomId,
            "X-CSRF-Token": s?.csrfToken ?? "",
            "If-Match": '"1"',
          },
          body: JSON.stringify({ title: "Forbidden Edit" }),
        });
        return res.status;
      },
      { kitroomId: kitroom.id, kitProductId },
    );
    allowExpectedHttpErrors = false;
    assert(roStatus === 403, `Expected 403 for FULFILMENT PATCH, got ${roStatus}`);
    checks.push({
      id: "9B6-RBAC",
      status: "PASS",
      detail: `FULFILMENT saw zero Add product CTA; direct PATCH rejected (${roStatus})`,
    });
    await roContext.close();

    assert(consoleErrors.length === 0, `Console errors: ${consoleErrors.join(" | ")}`);
    assert(pageErrors.length === 0, `Page errors: ${pageErrors.join(" | ")}`);
    const persistFinal = readPersist();
    assert(
      JSON.stringify(persistInitial) === JSON.stringify(persistFinal),
      "Persistent DB mutated!",
    );

    const evidence = {
      checkpoint: "9B.6",
      marker: "LIVE_9B6_CATALOG_CLOSURE_OK",
      verifiedAt: new Date().toISOString(),
      checks,
      axeChecks,
      viewportChecks,
      consoleErrorCount: consoleErrors.length,
      expectedSecurityProbeCount: expectedSecurityProbeErrors.length,
      pageErrorCount: pageErrors.length,
      persistentDbUnchanged: true,
      persistentDbSnapshot: persistFinal,
    };
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "9b6-catalog-closure-verification.json"),
      JSON.stringify(evidence, null, 2) + "\n",
    );
    console.log("LIVE_9B6_CATALOG_CLOSURE_OK");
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
