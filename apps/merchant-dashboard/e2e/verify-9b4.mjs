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
const DISP_PG_CONTAINER = "cos-verify-9b4-pg";
const DISP_PG_PORT = 55450;
const BACKEND_PORT = 18091;
const MERCHANT_PORT = 5173;
const REDIS_DB = 12;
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

async function openProductInSpa(page, productTitleRegex) {
  await page
    .getByRole("navigation", { name: "Merchant workspace navigation" })
    .getByRole("link", { name: "Products", exact: true })
    .click();
  await page.getByRole("button", { name: "Inspect" }).first().waitFor();
  const row = page.locator("tbody tr").filter({ hasText: productTitleRegex }).first();
  await row.getByRole("link", { name: /Edit|View/i }).click();
  await page.getByRole("heading", { level: 1, name: productTitleRegex }).waitFor();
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

// Valid 1x1 PNG buffer for local preview and validation checks
const TINY_PNG = Buffer.from(
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
  "base64",
);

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

  const editorEmail = "verify-editor-9b4@commerceos.example";
  const fulfilEmail = "verify-fulfil-9b4@commerceos.example";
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
      "SELECT id || '|' || slug || '|' || name FROM tenants ORDER BY slug;",
    )
      .split(/\r?\n/)
      .filter(Boolean)
      .map((line) => {
        const [id, slug, name] = line.split("|");
        return { id, slug, name };
      });
    const kitroom = tenants.find((t) => t.slug === "kitroom");
    const loomcraft = tenants.find((t) => t.slug === "loomcraft");

    const aeroId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM products WHERE tenant_id='${kitroom.id}' AND slug='aero-training-knit-top';`,
    );
    const singleImgProductId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT p.id FROM products p JOIN product_images i ON i.product_id=p.id AND i.tenant_id=p.tenant_id WHERE p.tenant_id='${kitroom.id}' AND p.status='PUBLISHED' AND i.status='PUBLISHED' AND i.active=true GROUP BY p.id HAVING count(*)=1 LIMIT 1;`,
    );
    const singleImgTitle = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT title FROM products WHERE id='${singleImgProductId}';`,
    );
    const loomProductId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM products WHERE tenant_id='${loomcraft.id}' AND slug='natural-loom-tote';`,
    );
    const aeroPublishedImgCount = Number.parseInt(
      dispPsqlQuery(
        bootUser,
        dbName,
        `SELECT count(*) FROM product_images WHERE tenant_id='${kitroom.id}' AND product_id='${aeroId}' AND status='PUBLISHED';`,
      ),
      10,
    );

    // Insert a disposable REJECTED + SCANNING fixture ONLY in the disposable PG clone to verify UI rendering
    const dispRejectedId = crypto.randomUUID();
    const dispScanningId = crypto.randomUUID();
    const dispSecondPubId = crypto.randomUUID();
    dispPsqlQuery(
      bootUser,
      dbName,
      `
      INSERT INTO public.product_images (
        id, tenant_id, product_id, upload_id, quarantine_key, alt_text, sort_order,
        status, active, expected_content_type, expected_size_bytes, upload_expires_at,
        rejection_reason, version, created_at, updated_at
      ) VALUES (
        '${dispRejectedId}', '${kitroom.id}', '${aeroId}', gen_random_uuid(),
        'quarantine/${kitroom.id}/${dispRejectedId}/u1', 'EICAR blocked test fixture', 9,
        'REJECTED', false, 'image/png', 68, now() + interval '10 minutes',
        'MALWARE_DETECTED: Uploaded media rejected by malware scanner.', 2, now(), now()
      );
      INSERT INTO public.product_images (
        id, tenant_id, product_id, upload_id, quarantine_key, alt_text, sort_order,
        status, active, expected_content_type, expected_size_bytes, upload_expires_at,
        version, created_at, updated_at
      ) VALUES (
        '${dispScanningId}', '${kitroom.id}', '${aeroId}', gen_random_uuid(),
        'quarantine/${kitroom.id}/${dispScanningId}/u2', 'Pending ClamAV scan fixture', 8,
        'SCANNING', true, 'image/jpeg', 42000, now() + interval '10 minutes',
        2, now(), now()
      );
      ${
        aeroPublishedImgCount < 2
          ? `
      INSERT INTO public.product_images (
        id, tenant_id, product_id, upload_id, object_key, quarantine_key, alt_text, sort_order,
        status, active, expected_content_type, expected_size_bytes, upload_expires_at,
        verified_content_type, verified_size_bytes, checksum, derivative_width, derivative_height,
        version, created_at, updated_at
      ) VALUES (
        '${dispSecondPubId}', '${kitroom.id}', '${aeroId}', gen_random_uuid(),
        'media/${kitroom.id}/${aeroId}/${dispSecondPubId}/d.png',
        'quarantine/${kitroom.id}/${dispSecondPubId}/u3',
        'Rear studio view fixture', 1, 'PUBLISHED', true, 'image/png', 88000,
        now() + interval '10 minutes', 'image/png', 74200,
        '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
        640, 800, 1, now(), now()
      );`
          : ""
      }
      `,
    );

    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      editorEmail,
      testPassword,
      "Catalog Editor",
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

    await openProductInSpa(page, /Aero Training Knit Top/i);
    await page.getByRole("tab", { name: "Media" }).click();
    await page.getByText("Primary", { exact: true }).waitFor();
    await page.getByText("Scanning", { exact: true }).waitFor();
    await page.getByText(/MALWARE_DETECTED/i).waitFor();

    // Ensure no quarantineKey or stagedKey leaked in DOM
    const domText = await page.evaluate(() => document.body.innerText);
    assert(!domText.includes("quarantine/"), "Quarantine storage key leaked into DOM!");

    // Client-side SVG rejection
    const fileInput = page.locator("#product-media-file-input");
    await fileInput.setInputFiles({
      name: "vector.svg",
      mimeType: "image/svg+xml",
      buffer: Buffer.from("<svg xmlns='http://www.w3.org/2000/svg'/>"),
    });
    await page.getByText(/SVG images are not permitted/i).waitFor();

    // Valid PNG -> local preview -> POST /merchant/media/uploads returns honest 403 entitlement notice preserving input
    await fileInput.setInputFiles({
      name: "studio-front.png",
      mimeType: "image/png",
      buffer: TINY_PNG,
    });
    await page.getByLabel(/^Alt text/i).fill("Close-up knit texture studio shot");
    allowExpectedHttpErrors = true;
    await page.getByRole("button", { name: "Upload image" }).click();
    await page.getByText("Upload blocked by entitlement policy").waitFor();
    allowExpectedHttpErrors = false;
    assert(
      (await page.getByLabel(/^Alt text/i).inputValue()) === "Close-up knit texture studio shot",
      "Entitlement error cleared alt text input",
    );
    axeChecks.push(await runAxe(page, "media-editor-entitlement-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b4-media-editor-desktop.png"),
      fullPage: true,
    });
    checks.push({
      id: "B79-B83,B88,B92-B94,B100",
      status: "PASS_WITH_ENTITLEMENT_NOTICE",
      detail:
        "Loaded PUBLISHED/SCANNING/REJECTED states with zero quarantineKey leakage; SVG rejected client-side; POST /merchant/media/uploads returned 403 FailClosedEntitlementChecker (max_storage_mb, Phase 10E) preserving form input",
    });

    // Clear draft, edit alt text & reorder first two published images via real If-Match PATCH
    await page.getByRole("button", { name: "Clear selected image" }).click();
    await page.getByLabel(/^Alt text/i).fill("");
    await page.getByRole("button", { name: "Move image 1 down" }).click();
    await page.getByText("Image order updated").waitFor();

    await page.getByRole("button", { name: "Edit", exact: true }).first().click();
    await page.getByLabel(/Edit alt text/i).fill("Updated rear detail studio view");
    await page.getByRole("button", { name: "Save image" }).click();
    await page.getByText("Image metadata saved").waitFor();
    await page.getByText("Updated rear detail studio view").waitFor();
    checks.push({
      id: "B95-B98",
      status: "PASS",
      detail:
        "Reordered first two published images and updated alt text via real If-Match PATCH /merchant/products/{id}/images/{mediaId}",
    });

    // Single-image PUBLISHED product last-required-image guard (real 422 APPROVED_IMAGE_ALT_TEXT_REQUIRED)
    if (singleImgProductId && singleImgTitle) {
      const escaped = singleImgTitle.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
      await openProductInSpa(page, new RegExp(escaped, "i"));
      await page.getByRole("tab", { name: "Media" }).click();
      await page.getByText("Primary").waitFor();
      await page.getByRole("button", { name: "Hide" }).first().click();
      const confirm = page.getByRole("dialog");
      await confirm.waitFor();
      allowExpectedHttpErrors = true;
      await confirm.getByRole("button", { name: "Hide image" }).click();
      await page.getByText("Cannot hide image").waitFor();
      allowExpectedHttpErrors = false;
      checks.push({
        id: "B99",
        status: "PASS",
        detail: `Single-image PUBLISHED product (${singleImgTitle}) blocked hiding last approved image with real 422`,
      });
    }

    // Cross-tenant isolation probe (Kitroom active -> Loomcraft product images -> 403/404)
    allowExpectedHttpErrors = true;
    const crossStatus = await page.evaluate(
      async ({ kitroomId, targetId }) => {
        const res = await fetch(`/api/v1/merchant/products/${targetId}/images`, {
          credentials: "include",
          headers: { "X-Tenant-Id": kitroomId },
        });
        return res.status;
      },
      { kitroomId: kitroom.id, targetId: loomProductId },
    );
    allowExpectedHttpErrors = false;
    assert(
      crossStatus === 404 || crossStatus === 403,
      `Cross-tenant images GET got ${crossStatus}`,
    );

    // Switch to Loomcraft & verify zero Kitroom media leakage
    await page.getByRole("button", { name: /Switch workspace \(current: Kitroom\)/i }).click();
    await page.getByRole("menuitemradio", { name: /Loomcraft Goods/i }).click();
    await page
      .getByRole("button", { name: /Switch workspace \(current: Loomcraft Goods\)/i })
      .waitFor();
    await openProductInSpa(page, /18oz Natural Loom Tote/i);
    await page.getByRole("tab", { name: "Media" }).click();
    await page.getByText("Primary").waitFor();
    const loomText = await page.evaluate(() => document.body.innerText);
    assert(!loomText.includes("MALWARE_DETECTED"), "Kitroom rejected image leaked into Loomcraft!");
    checks.push({
      id: "B101-B103",
      status: "PASS",
      detail: `Cross-tenant image GET blocked (${crossStatus}); workspace switch to Loomcraft isolated media gallery`,
    });

    // Responsive 8/8 viewports & mobile axe + screenshot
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
    axeChecks.push(await runAxe(page, "media-editor-mobile-390"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b4-media-editor-mobile.png"),
      fullPage: true,
    });
    await context.close();

    // Read-only FULFILMENT check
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
    await openProductInSpa(roPage, /Aero Training Knit Top/i);
    await roPage.getByRole("tab", { name: "Media" }).click();
    await roPage.getByText("Primary").waitFor();
    assert(
      (await roPage.getByRole("button", { name: "Upload image" }).count()) === 0,
      "Read-only saw Upload",
    );
    assert(
      (await roPage.getByRole("button", { name: "Hide" }).count()) === 0,
      "Read-only saw Hide",
    );

    allowExpectedHttpErrors = true;
    const roUploadStatus = await roPage.evaluate(
      async ({ kitroomId, targetId }) => {
        const sessionJson = await (
          await fetch("/api/v1/auth/session", { credentials: "include" })
        ).json();
        const res = await fetch("/api/v1/merchant/media/uploads", {
          method: "POST",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-Tenant-Id": kitroomId,
            "X-CSRF-Token": sessionJson?.csrfToken ?? "",
          },
          body: JSON.stringify({
            productId: targetId,
            contentType: "image/png",
            sizeBytes: 100,
            altText: "Unauthorized",
          }),
        });
        return res.status;
      },
      { kitroomId: kitroom.id, targetId: aeroId },
    );
    allowExpectedHttpErrors = false;
    assert(
      roUploadStatus === 403,
      `Expected 403 for FULFILMENT upload initiate, got ${roUploadStatus}`,
    );
    checks.push({
      id: "B104",
      status: "PASS",
      detail: `FULFILMENT read-only role hid mutation controls; direct upload initiate rejected (${roUploadStatus}); 8/8 viewports zero overflow`,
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
      checkpoint: "9B.4",
      marker: "LIVE_9B4_MEDIA_MANAGEMENT_OK",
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
      path.join(EVIDENCE_DIR, "9b4-media-verification.json"),
      JSON.stringify(evidence, null, 2) + "\n",
    );
    console.log("LIVE_9B4_MEDIA_MANAGEMENT_OK");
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
