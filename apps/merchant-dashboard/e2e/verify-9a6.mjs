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
const EVIDENCE_DIR = path.join(ROOT, "docs/evidence/phase-9a");
const DISP_PG_CONTAINER = "cos-verify-9a6-pg";
const DISP_PG_PORT = 55446;
const BACKEND_PORT = 18095;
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

  // Secret scan on final production JS artifacts
  const distAssetsDir = path.join(DIST_DIR, "assets");
  const jsFiles = fs.readdirSync(distAssetsDir).filter((f) => f.endsWith(".js"));
  const secretNeedle = dotEnv.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET || "__NO_SECRET__";
  let distBytes = 0;
  for (const file of jsFiles) {
    const content = fs.readFileSync(path.join(distAssetsDir, file), "utf8");
    distBytes += Buffer.byteLength(content, "utf8");
    assert(!content.includes(secretNeedle), `Secret leaked in ${file}`);
  }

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

  const dualEmail = "verify-closure-9a6@commerceos.example";
  const testPassword = `Ephemeral#${crypto.randomBytes(10).toString("hex")}`;

  let spaServer = null;
  let browser = null;
  const axeChecks = [];
  const viewportChecks = [];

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

    await registerMerchant(backendOrigin, merchantOrigin, dualEmail, testPassword, "Closure Ops");
    dispPsqlQuery(
      bootUser,
      dbName,
      `
      UPDATE merchant_users SET verified_at = now() WHERE normalized_email = '${dualEmail}';
      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${dualEmail}';
      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${loomcraft.id}', id, 'FULFILMENT', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${dualEmail}';
      `,
    );

    browser = await chromium.launch({ headless: true });
    const context = await browser.newContext({
      viewport: { width: 1440, height: 900 },
      reducedMotion: "reduce",
    });
    const page = await context.newPage();

    // Public auth states axe sweep
    await page.goto(`${merchantOrigin}/auth/login`, { waitUntil: "networkidle" });
    axeChecks.push(await runAxe(page, "login-1440"));
    await page.goto(`${merchantOrigin}/auth/forgot-password`, { waitUntil: "networkidle" });
    axeChecks.push(await runAxe(page, "forgot-password-1440"));
    await page.goto(`${merchantOrigin}/auth/session-expired`, { waitUntil: "networkidle" });
    axeChecks.push(await runAxe(page, "session-expired-1440"));

    // Sign in -> workspace selection -> Kitroom (CATALOG) -> Loomcraft (FULFILMENT)
    await page.goto(`${merchantOrigin}/orders`, { waitUntil: "networkidle" });
    await page.getByLabel("Work email").fill(dualEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /select a workspace/i }).waitFor();
    axeChecks.push(await runAxe(page, "workspace-selection-1440"));
    await page.getByRole("button", { name: new RegExp(kitroom.name, "i") }).click();
    // CATALOG on /orders immediately sees Permission required
    await page.getByRole("heading", { name: /permission required/i }).waitFor();
    axeChecks.push(await runAxe(page, "permission-required-1440"));

    // Switch to Loomcraft (FULFILMENT) -> /orders immediately unlocks!
    await page
      .getByRole("button", {
        name: new RegExp(`Switch workspace \\(current: ${kitroom.name}\\)`, "i"),
      })
      .click();
    await page.getByRole("menuitemradio", { name: new RegExp(loomcraft.name, "i") }).click();
    await page.getByRole("heading", { level: 1, name: "Orders" }).waitFor();

    // Final desktop overview screenshot
    await page.locator('nav[aria-label="Merchant workspace navigation"] a[href="/"]').click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    axeChecks.push(await runAxe(page, "final-desktop-overview-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a6-final-dashboard-desktop.png"),
      fullPage: true,
    });

    // Collapsed sidebar check + axe
    await page.getByRole("button", { name: /collapse navigation sidebar/i }).click();
    axeChecks.push(await runAxe(page, "final-collapsed-sidebar-1440"));
    await page.getByRole("button", { name: /expand navigation sidebar/i }).click();

    // 8 responsive viewports horizontal overflow check
    for (const vp of VIEWPORTS) {
      await page.setViewportSize(vp);
      await page.waitForTimeout(40);
      const overflow = await page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth + 1,
      );
      viewportChecks.push({ ...vp, horizontalOverflow: overflow });
      assert(!overflow, `Horizontal overflow at ${vp.width}x${vp.height}`);
    }

    // Final mobile overview screenshot + mobile drawer axe
    await page.setViewportSize({ width: 390, height: 844 });
    await page.waitForTimeout(40);
    axeChecks.push(await runAxe(page, "final-mobile-overview-390"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a6-final-dashboard-mobile.png"),
      fullPage: true,
    });
    await page.getByRole("button", { name: /open navigation menu/i }).click();
    await page.getByRole("dialog", { name: /commerceos merchant/i }).waitFor();
    axeChecks.push(await runAxe(page, "final-mobile-drawer-390"));
    await page.keyboard.press("Escape");

    // Clean logout & verify audience isolation + zero Web Storage
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.getByRole("button", { name: /closure ops/i }).click();
    await page.getByRole("menuitem", { name: "Sign out" }).click();
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();

    const storageClean = await page.evaluate(
      () => window.localStorage.length === 0 && window.sessionStorage.length === 0,
    );
    assert(storageClean, "Web Storage populated after closure run");

    const persistFinal = readPersist();
    assert(
      JSON.stringify(persistInitial) === JSON.stringify(persistFinal),
      `Persistent DB mutated: ${JSON.stringify(persistInitial)} -> ${JSON.stringify(persistFinal)}`,
    );

    const evidence = {
      checkpoint: "9A.6",
      marker: "LIVE_9A6_FOUNDATION_CLOSURE_OK",
      verifiedAt: new Date().toISOString(),
      distJsBytes: distBytes,
      distSecretScanClean: true,
      viewports: viewportChecks,
      axe: axeChecks,
      crossTenantRoleUnlockOnSwitch: true,
      logoutStorageClean: storageClean,
      persistentDbUnchanged: persistFinal,
      reusedPriorLiveEvidence: [
        "docs/evidence/phase-9a/9a1-foundation-verification.json",
        "docs/evidence/phase-9a/9a2-shell-verification.json",
        "docs/evidence/phase-9a/9a3-authentication-verification.json",
        "docs/evidence/phase-9a/9a4-workspace-isolation-verification.json",
        "docs/evidence/phase-9a/9a5-rbac-mfa-verification.json",
      ],
      screenshots: [
        "docs/evidence/phase-9a/9a6-final-dashboard-desktop.png",
        "docs/evidence/phase-9a/9a6-final-dashboard-mobile.png",
      ],
    };
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "9a6-closure-verification.json"),
      `${JSON.stringify(evidence, null, 2)}\n`,
    );
    console.log("LIVE_9A6_FOUNDATION_CLOSURE_OK");
    console.log(JSON.stringify(evidence, null, 2));
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (spaServer) spaServer.close();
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
