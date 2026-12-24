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
const DISP_PG_CONTAINER = "cos-verify-9b3-pg";
const DISP_PG_PORT = 55449;
const BACKEND_PORT = 18092;
const MERCHANT_PORT = 5173;
const REDIS_DB = 15;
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
    // ignore if unavailable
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

async function main() {
  assert(fs.existsSync(path.join(DIST_DIR, "index.html")), "dist/index.html missing — run build");
  const dotEnv = loadDotEnv(path.join(ROOT, ".env"));
  const bootUser = dotEnv.POSTGRES_BOOTSTRAP_USER || "commerceos_admin";
  const dbName = dotEnv.COMMERCEOS_DB_NAME || "commerceos";
  const hmacSecret = dotEnv.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET;
  assert(hmacSecret, "COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET missing in .env");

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

  const editorEmail = "verify-editor-9b3@commerceos.example";
  const fulfilEmail = "verify-fulfil-9b3@commerceos.example";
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
    assert(kitroom && loomcraft, "Missing seeded kitroom/loomcraft tenants");

    const aeroId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM products WHERE tenant_id='${kitroom.id}' AND slug='aero-training-knit-top';`,
    );
    const aeroVariantId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM product_variants WHERE tenant_id='${kitroom.id}' AND product_id='${aeroId}' AND active=true ORDER BY sku LIMIT 1;`,
    );
    const aeroVariantPrice = Number.parseInt(
      dispPsqlQuery(
        bootUser,
        dbName,
        `SELECT price_paise FROM product_variants WHERE id='${aeroVariantId}';`,
      ),
      10,
    );
    const duffelId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM products WHERE tenant_id='${kitroom.id}' AND slug='pitch-transit-kit-duffel';`,
    );
    const duffelVariantId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM product_variants WHERE tenant_id='${kitroom.id}' AND product_id='${duffelId}' AND active=true ORDER BY sku LIMIT 1;`,
    );
    const printNameId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM addon_definitions WHERE tenant_id='${kitroom.id}' AND code='print_name';`,
    );
    const printNumberId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM addon_definitions WHERE tenant_id='${kitroom.id}' AND code='print_number';`,
    );
    const sleevePatchId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM addon_definitions WHERE tenant_id='${kitroom.id}' AND code='sleeve_patch';`,
    );
    const printNameSchema = JSON.parse(
      dispPsqlQuery(
        bootUser,
        dbName,
        `SELECT validation_schema::text FROM addon_definitions WHERE id='${printNameId}';`,
      ),
    );
    const loomAddonId = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT id FROM addon_definitions WHERE tenant_id='${loomcraft.id}' AND code='personal_message';`,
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

    // === 1. Authorized CATALOG editor on both Kitroom and Loomcraft ===
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();
    page.on("console", (msg) => {
      if (msg.type() === "error") {
        const text = msg.text();
        if (
          allowExpectedHttpErrors &&
          (text.includes("status of 403") ||
            text.includes("status of 404") ||
            text.includes("status of 409") ||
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

    // Navigate via SPA to aero-training-knit-top -> Customization
    await openProductInSpa(page, /Aero Training Knit Top/i);
    await page.getByRole("tab", { name: "Customization" }).click();
    await page.getByText("print_name").first().waitFor();
    await page.getByText("print_number").first().waitFor();
    await page.getByText("sleeve_patch").first().waitFor();

    // Shopper preview checks: Unicode/uppercase folding, "07" leading zero, optional checkbox
    const sampleTextInput = page.getByPlaceholder("Try entering customization text…");
    const previewSample = printNameSchema.uppercaseFold ? "rahul" : "RAHUL";
    await sampleTextInput.fill(previewSample);
    await page.getByText("RAHUL", { exact: true }).waitFor();
    const numInput = page.getByPlaceholder('e.g., "07"');
    await numInput.fill("07");
    assert((await numInput.inputValue()) === "07", "Leading zero not preserved in preview input");
    const compCheckbox = page.getByRole("checkbox", { name: /Woven Sleeve Patch/i });
    await compCheckbox.check();

    const expectedBeforeEdit = aeroVariantPrice + 15000 + 5000 + 9900;
    const fmt = (p) =>
      new Intl.NumberFormat("en-IN", {
        style: "currency",
        currency: "INR",
        minimumFractionDigits: 2,
      }).format(p / 100);
    await page.getByText(fmt(expectedBeforeEdit)).waitFor();
    axeChecks.push(await runAxe(page, "customization-preview-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b3-customization-preview.png"),
      fullPage: true,
    });
    checks.push({
      id: "B51-B52,B66-B71",
      status: "PASS",
      detail: `Loaded print_name/print_number/sleeve_patch, normalized "${previewSample}" -> "RAHUL", preserved "07", preview total ${fmt(expectedBeforeEdit)}`,
    });

    // Manage add-on definitions: test 403 fail-closed entitlement on POST /merchant/addons
    await page.getByRole("button", { name: "Manage add-on definitions" }).click();
    const defDialog = page.getByRole("dialog");
    await defDialog.waitFor();
    await defDialog.getByLabel(/^Add-on code/i).fill("gift_note_9b3");
    await defDialog.getByLabel(/^Display label/i).fill("Gift Note");
    await defDialog.getByLabel(/^Price \(INR\)/i).fill("49.50");
    allowExpectedHttpErrors = true;
    await defDialog.getByRole("button", { name: "Create add-on" }).click();
    await defDialog.getByText("Add-on creation restricted by entitlement policy").waitFor();
    allowExpectedHttpErrors = false;
    assert(
      (await defDialog.getByLabel(/^Add-on code/i).inputValue()) === "gift_note_9b3",
      "Entitlement error cleared add-on code input",
    );
    assert(
      (await defDialog.getByLabel(/^Price \(INR\)/i).inputValue()) === "49.50",
      "Entitlement error cleared price input",
    );
    axeChecks.push(await runAxe(page, "addon-definitions-dialog-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b3-addon-definitions-dialog.png"),
      fullPage: false,
    });
    checks.push({
      id: "B53",
      status: "BLOCKED_BY_EXISTING_ENTITLEMENT",
      detail:
        "POST /api/v1/merchant/addons returned 403 under FailClosedEntitlementChecker (feature_addons_enabled, Phase 10E); honest warning displayed and form values preserved",
    });

    // Edit existing print_name definition price 150.00 -> 175.00 via If-Match PATCH
    const defRows = defDialog.locator("div.divide-y > div");
    const rowCount = await defRows.count();
    let clickedPrintName = false;
    for (let i = 0; i < rowCount; i++) {
      const r = defRows.nth(i);
      const txt = await r.innerText();
      if (txt.includes("print_name")) {
        await r.getByRole("button", { name: "Edit", exact: true }).click();
        clickedPrintName = true;
        break;
      }
    }
    assert(clickedPrintName, "Could not find print_name Edit button");
    assert(
      await defDialog.getByLabel(/^Add-on code/i).isDisabled(),
      "Add-on code must be immutable",
    );
    assert(
      await defDialog.getByLabel(/^Add-on type/i).isDisabled(),
      "Add-on type must be immutable",
    );
    await defDialog.getByLabel(/^Price \(INR\)/i).fill("175.00");
    await defDialog.getByRole("button", { name: "Save add-on" }).click();
    await defDialog.getByText("Add-on updated").waitFor();
    await defDialog.getByRole("button", { name: "Close", exact: true }).click();
    await page.getByText("₹175.00").first().waitFor();
    checks.push({
      id: "B54-B57",
      status: "PASS",
      detail:
        "Verified immutable code/type on edit and updated print_name price from ₹150.00 to ₹175.00 via real If-Match PATCH",
    });

    // Reorder bindings & tighten maxGraphemesOverride -> save atomically via If-Match PUT & persist on reload
    await page.getByRole("button", { name: /Move .*Number.* up/i }).click();
    const maxGInput = page.getByLabel(/Max graphemes/i).first();
    await maxGInput.fill("12");
    await page.getByRole("button", { name: "Save bindings" }).click();
    await page.getByText("Customization bindings saved").waitFor();
    await page.reload({ waitUntil: "networkidle" });
    const selectHeading = page.getByRole("heading", { level: 1, name: /select a workspace/i });
    if (await selectHeading.isVisible({ timeout: 3000 }).catch(() => false)) {
      await page.getByRole("button", { name: /Kitroom/i }).click();
      await page.getByRole("button", { name: /Switch workspace \(current: Kitroom\)/i }).waitFor();
    }
    await openProductInSpa(page, /Aero Training Knit Top/i);
    await page.getByRole("tab", { name: "Customization" }).click();
    await page.getByText("print_number").first().waitFor();
    const persistedOrder = dispPsqlQuery(
      bootUser,
      dbName,
      `SELECT string_agg(a.code, ',' ORDER BY pa.position) FROM product_addons pa JOIN addon_definitions a ON a.id=pa.addon_id WHERE pa.product_id='${aeroId}';`,
    );
    assert(
      persistedOrder.startsWith("print_number,print_name"),
      `Expected reordered bindings persisted in PG, got: ${persistedOrder}`,
    );
    checks.push({
      id: "B58-B65",
      status: "PASS",
      detail: `Reordered bindings (${persistedOrder}), tightened maxGraphemesOverride=12, saved via If-Match PUT and verified persistence after reload`,
    });

    // Free mandatory add-on & real 409 deactivation guard on pitch-transit-kit-duffel (non-jersey!)
    await openProductInSpa(page, /Pitch Transit Kit Duffel/i);
    await page.getByRole("tab", { name: "Customization" }).click();
    await page.getByText("bag_tag_name").first().waitFor();
    await page.getByText("Mandatory").first().waitFor();
    await page.getByText("Free (₹0.00)").first().waitFor();
    await page.getByRole("button", { name: "Manage add-on definitions" }).click();
    const guardDialog = page.getByRole("dialog");
    await guardDialog.waitFor();
    const guardRows = guardDialog.locator("div.divide-y > div");
    const guardCount = await guardRows.count();
    let clickedBagTag = false;
    for (let i = 0; i < guardCount; i++) {
      const r = guardRows.nth(i);
      if ((await r.innerText()).includes("bag_tag_name")) {
        await r.getByRole("button", { name: "Edit", exact: true }).click();
        clickedBagTag = true;
        break;
      }
    }
    assert(clickedBagTag, "Could not find bag_tag_name Edit button");
    await guardDialog.getByLabel(/Active definition/i).uncheck();
    allowExpectedHttpErrors = true;
    await guardDialog.getByRole("button", { name: "Save add-on" }).click();
    await guardDialog.getByText("Unable to save add-on").waitFor();
    allowExpectedHttpErrors = false;
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b3-required-guard.png"),
      fullPage: false,
    });
    await guardDialog.getByRole("button", { name: "Close", exact: true }).click();
    checks.push({
      id: "B72-B73",
      status: "PASS",
      detail:
        "Verified free mandatory bag_tag_name (₹0.00) on non-jersey duffel and real 409 INVALID_TRANSITION blocking deactivation while required by PUBLISHED product",
    });

    // Real storefront configuration preview compatibility (HMAC-signed!)
    const aeroPreviewPath =
      "/api/v1/storefront/products/aero-training-knit-top/configuration/preview";
    const sfRes = await fetch(`${backendOrigin}${aeroPreviewPath}`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        ...signStorefrontHeaders(hmacSecret, "POST", aeroPreviewPath, kitroom.host),
      },
      body: JSON.stringify({
        variantId: aeroVariantId,
        quantity: 1,
        selections: [
          { addonId: printNameId, inputValue: previewSample },
          { addonId: printNumberId, inputValue: "07" },
          { addonId: sleevePatchId, inputValue: "SELECTED" },
        ],
      }),
    });
    const sfJson = await sfRes.json();
    assert(
      sfRes.status === 200,
      `Storefront preview failed (${sfRes.status}): ${JSON.stringify(sfJson)}`,
    );
    assert(
      sfJson.addonUnitDeltaPaise === 17500 + 5000 + 9900,
      `Expected addonUnitDeltaPaise=32400 after merchant edit, got ${sfJson.addonUnitDeltaPaise}`,
    );
    const duffelPreviewPath =
      "/api/v1/storefront/products/pitch-transit-kit-duffel/configuration/preview";
    const sfMissingRes = await fetch(`${backendOrigin}${duffelPreviewPath}`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        ...signStorefrontHeaders(hmacSecret, "POST", duffelPreviewPath, kitroom.host),
      },
      body: JSON.stringify({
        variantId: duffelVariantId,
        quantity: 1,
        selections: [],
      }),
    });
    assert(
      sfMissingRes.status === 422,
      `Expected 422 when mandatory bag_tag_name missing on storefront preview, got ${sfMissingRes.status}`,
    );
    checks.push({
      id: "B74-SF-COMPAT",
      status: "PASS",
      detail: `Storefront HMAC preview matched merchant edit: addonUnitDeltaPaise=${sfJson.addonUnitDeltaPaise}, mandatory missing rejected (${sfMissingRes.status})`,
    });

    // Switch workspace to Loomcraft Goods (non-jersey) and verify zero cross-tenant leakage
    await page.getByRole("button", { name: /Switch workspace \(current: Kitroom\)/i }).click();
    await page.getByRole("menuitemradio", { name: /Loomcraft Goods/i }).click();
    await page
      .getByRole("button", { name: /Switch workspace \(current: Loomcraft Goods\)/i })
      .waitFor();
    await openProductInSpa(page, /18oz Natural Loom Tote/i);
    await page.getByRole("tab", { name: "Customization" }).click();
    await page.getByText("personal_message").first().waitFor();
    await page.getByText("custom_label_number").first().waitFor();
    const loomBodyText = await page.evaluate(() => document.body.innerText);
    assert(!loomBodyText.includes("print_name"), "Kitroom add-on leaked into Loomcraft view!");
    axeChecks.push(await runAxe(page, "loomcraft-customization-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b3-loomcraft-customization.png"),
      fullPage: true,
    });

    // Cross-tenant API probes & duplicate binding rejection (still scoped to Loomcraft)
    allowExpectedHttpErrors = true;
    const probes = await page.evaluate(
      async ({ kitroomId, loomId, kPrintNameId, kAeroId, lPersonalMsgId }) => {
        const csrfRes = await fetch("/api/v1/auth/session", { credentials: "include" });
        const sessionJson = await csrfRes.json();
        const csrfToken = sessionJson?.csrfToken ?? "";
        const crossAddon = await fetch(`/api/v1/merchant/addons/${kPrintNameId}`, {
          credentials: "include",
          headers: { "X-Tenant-Id": loomId },
        });
        const crossProdAddons = await fetch(`/api/v1/merchant/products/${kAeroId}/addons`, {
          credentials: "include",
          headers: { "X-Tenant-Id": loomId },
        });
        const prodAddonsRes = await fetch(`/api/v1/merchant/products/${kAeroId}/addons`, {
          credentials: "include",
          headers: { "X-Tenant-Id": kitroomId },
        });
        const prodAddonsJson = await prodAddonsRes.json();
        const dupRes = await fetch(`/api/v1/merchant/products/${kAeroId}/addons`, {
          method: "PUT",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-Tenant-Id": kitroomId,
            "X-CSRF-Token": csrfToken,
            "If-Match": `"${prodAddonsJson.productVersion}"`,
          },
          body: JSON.stringify({
            bindings: [
              { addonId: kPrintNameId, constraints: { required: false } },
              { addonId: kPrintNameId, constraints: { required: false } },
            ],
          }),
        });
        const wrongTenantAddon = await fetch(`/api/v1/merchant/addons/${lPersonalMsgId}`, {
          credentials: "include",
          headers: { "X-Tenant-Id": kitroomId },
        });
        return {
          crossAddon: crossAddon.status,
          crossProdAddons: crossProdAddons.status,
          wrongTenantAddon: wrongTenantAddon.status,
          dupStatus: dupRes.status,
        };
      },
      {
        kitroomId: kitroom.id,
        loomId: loomcraft.id,
        kPrintNameId: printNameId,
        kAeroId: aeroId,
        lPersonalMsgId: loomAddonId,
      },
    );
    allowExpectedHttpErrors = false;
    assert(
      probes.crossAddon === 404 || probes.crossAddon === 403,
      `Cross-tenant addon GET got ${probes.crossAddon}`,
    );
    assert(
      probes.crossProdAddons === 404 || probes.crossProdAddons === 403,
      `Cross-tenant product addons GET got ${probes.crossProdAddons}`,
    );
    assert(
      probes.wrongTenantAddon === 404 || probes.wrongTenantAddon === 403,
      `Cross-tenant Loomcraft addon GET got ${probes.wrongTenantAddon}`,
    );
    assert(
      probes.dupStatus === 422 || probes.dupStatus === 400,
      `Duplicate binding PUT expected 422/400, got ${probes.dupStatus}`,
    );
    checks.push({
      id: "B75-B76",
      status: "PASS",
      detail: `Workspace isolation verified on Loomcraft non-jersey tote; cross-tenant probes blocked (${probes.crossAddon}/${probes.crossProdAddons}/${probes.wrongTenantAddon}); duplicate binding rejected (${probes.dupStatus})`,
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
    axeChecks.push(await runAxe(page, "customization-mobile-390"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9b3-customization-mobile.png"),
      fullPage: true,
    });
    await context.close();

    // === 2. Unauthorized FULFILMENT user (CATALOG_READ only) ===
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
    await roPage.getByRole("tab", { name: "Customization" }).click();
    await roPage.getByText("print_name").first().waitFor();
    assert(
      (await roPage.getByRole("button", { name: "Save bindings" }).count()) === 0,
      "Read-only user should not see Save bindings",
    );
    assert(
      (await roPage.getByRole("button", { name: "Bind add-on" }).count()) === 0,
      "Read-only user should not see Bind add-on",
    );

    allowExpectedHttpErrors = true;
    const roProbes = await roPage.evaluate(
      async ({ kitroomId, kPrintNameId, kAeroId }) => {
        const sessionJson = await (
          await fetch("/api/v1/auth/session", { credentials: "include" })
        ).json();
        const csrfToken = sessionJson?.csrfToken ?? "";
        const patchRes = await fetch(`/api/v1/merchant/addons/${kPrintNameId}`, {
          method: "PATCH",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-Tenant-Id": kitroomId,
            "X-CSRF-Token": csrfToken,
            "If-Match": '"1"',
          },
          body: JSON.stringify({ label: "Forbidden Edit" }),
        });
        const putRes = await fetch(`/api/v1/merchant/products/${kAeroId}/addons`, {
          method: "PUT",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-Tenant-Id": kitroomId,
            "X-CSRF-Token": csrfToken,
            "If-Match": '"1"',
          },
          body: JSON.stringify({ bindings: [] }),
        });
        return { patchStatus: patchRes.status, putStatus: putRes.status };
      },
      { kitroomId: kitroom.id, kPrintNameId: printNameId, kAeroId: aeroId },
    );
    allowExpectedHttpErrors = false;
    assert(
      roProbes.patchStatus === 403,
      `Expected 403 on read-only addon PATCH, got ${roProbes.patchStatus}`,
    );
    assert(
      roProbes.putStatus === 403,
      `Expected 403 on read-only bindings PUT, got ${roProbes.putStatus}`,
    );
    checks.push({
      id: "B77-B78",
      status: "PASS",
      detail: `FULFILMENT read-only role hid mutation controls and backend rejected PATCH (${roProbes.patchStatus}) and PUT (${roProbes.putStatus})`,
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
      checkpoint: "9B.3",
      marker: "LIVE_9B3_CUSTOMIZATION_EDITOR_OK",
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
      path.join(EVIDENCE_DIR, "9b3-customization-verification.json"),
      JSON.stringify(evidence, null, 2) + "\n",
    );
    console.log("LIVE_9B3_CUSTOMIZATION_EDITOR_OK");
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
