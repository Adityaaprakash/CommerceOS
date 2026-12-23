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
const DISP_PG_CONTAINER = "cos-verify-9a4-pg";
const DISP_PG_PORT = 55444;
const BACKEND_PORT = 18097;
const MERCHANT_PORT = 5173;
const REDIS_DB = 14;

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
    orders: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM orders;"), 10),
    carts: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM carts;"), 10),
    shoppers: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM shopper_identities;"), 10),
    merchantUsers: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM merchant_users;"), 10),
    memberships: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM memberships;"), 10),
    flyway: Number.parseInt(
      persistentPsqlQuery("SELECT count(*) FROM flyway_schema_history WHERE success=true;"),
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

  const multiEmail = "verify-multi-9a4@commerceos.example";
  const singleEmail = "verify-single-9a4@commerceos.example";
  const testPassword = `Ephemeral#${crypto.randomBytes(10).toString("hex")}`;

  let spaServer = null;
  let browser = null;
  const axeChecks = [];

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
    assert(tenants.length >= 2, `Expected >=2 tenants, got ${tenantsRaw}`);
    const kitroom = tenants.find((t) => t.slug.includes("kitroom")) ?? tenants[0];
    const loomcraft = tenants.find((t) => t.slug.includes("loomcraft")) ?? tenants[1];

    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      multiEmail,
      testPassword,
      "Dual Tenant Ops",
    );
    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      singleEmail,
      testPassword,
      "Kitroom Only Ops",
    );

    dispPsqlQuery(
      bootUser,
      dbName,
      `
      UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN ('${multiEmail}', '${singleEmail}');

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email IN ('${multiEmail}', '${singleEmail}');

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${loomcraft.id}', id, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${multiEmail}';
      `,
    );

    browser = await chromium.launch({ headless: true });
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();

    // 1. Multi-tenant user logs in -> lands on explicit WorkspaceSelectionPage (zero tenant UUIDs displayed)
    await page.goto(`${merchantOrigin}/auth/login`, { waitUntil: "networkidle" });
    await page.getByLabel("Work email").fill(multiEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /select a workspace/i }).waitFor();
    const selBody = await page.textContent("body");
    assert(
      !selBody.includes(kitroom.id) && !selBody.includes(loomcraft.id),
      "Tenant UUID leaked in UI",
    );
    axeChecks.push(await runAxe(page, "workspace-selection-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a4-workspace-switcher-desktop.png"),
      fullPage: true,
    });

    // Select Kitroom -> real /api/v1/merchant/products call with X-Tenant-Id=kitroom.id
    await page.getByRole("button", { name: new RegExp(kitroom.name, "i") }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a4-kitroom-workspace.png"),
      fullPage: false,
    });

    const kitroomData = await page.evaluate(async (tenantId) => {
      const res = await fetch("/api/v1/merchant/products?limit=20", {
        credentials: "include",
        headers: { "X-Tenant-Id": tenantId },
      });
      const json = await res.json();
      return {
        status: res.status,
        titles: (json.items ?? []).map((p) => p.title),
      };
    }, kitroom.id);
    assert(
      kitroomData.status === 200 && kitroomData.titles.length > 0,
      `Kitroom products failed: ${JSON.stringify(kitroomData)}`,
    );

    // Switch to Loomcraft via desktop topbar WorkspaceSwitcher
    await page
      .getByRole("button", {
        name: new RegExp(`Switch workspace \\(current: ${kitroom.name}\\)`, "i"),
      })
      .click();
    await page.getByRole("menuitemradio", { name: new RegExp(loomcraft.name, "i") }).click();
    await page
      .getByRole("button", {
        name: new RegExp(`Switch workspace \\(current: ${loomcraft.name}\\)`, "i"),
      })
      .waitFor();
    axeChecks.push(await runAxe(page, "loomcraft-shell-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a4-loomcraft-workspace.png"),
      fullPage: false,
    });

    const loomcraftData = await page.evaluate(async (tenantId) => {
      const res = await fetch("/api/v1/merchant/products?limit=20", {
        credentials: "include",
        headers: { "X-Tenant-Id": tenantId },
      });
      const json = await res.json();
      return {
        status: res.status,
        titles: (json.items ?? []).map((p) => p.title),
      };
    }, loomcraft.id);
    assert(
      loomcraftData.status === 200 && loomcraftData.titles.length > 0,
      `Loomcraft products failed: ${JSON.stringify(loomcraftData)}`,
    );
    const overlap = kitroomData.titles.filter((t) => loomcraftData.titles.includes(t));
    assert(
      overlap.length === 0,
      `Cross-tenant product overlap detected: ${JSON.stringify(overlap)}`,
    );

    // Missing X-Tenant-Id rejected by backend
    const missingHeaderStatus = await page.evaluate(async () => {
      const res = await fetch("/api/v1/merchant/products", { credentials: "include" });
      const json = await res.json().catch(() => ({}));
      return { status: res.status, code: json.code };
    });
    assert(
      missingHeaderStatus.code === "TENANT_SELECTION_REQUIRED",
      `Expected TENANT_SELECTION_REQUIRED, got ${JSON.stringify(missingHeaderStatus)}`,
    );

    // Mobile switcher screenshot (390x844)
    await page.setViewportSize({ width: 390, height: 844 });
    await page
      .getByRole("button", {
        name: new RegExp(`Switch workspace \\(current: ${loomcraft.name}\\)`, "i"),
      })
      .click();
    await page.getByRole("menu", { name: /authorized workspaces/i }).waitFor();
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a4-workspace-switcher-mobile.png"),
      fullPage: false,
    });
    await page.keyboard.press("Escape");
    await page.setViewportSize({ width: 1440, height: 900 });

    // Storage clean check
    const storageLen = await page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, "Unexpected Web Storage entries after workspace switching");

    // Sign out multi-tenant user
    await page.getByRole("button", { name: /dual tenant ops/i }).click();
    await page.getByRole("menuitem", { name: "Sign out" }).click();
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();

    // 2. Single-tenant user auto-selects Kitroom & backend rejects Loomcraft X-Tenant-Id
    await page.getByLabel("Work email").fill(singleEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    assert(
      (await page.locator('[data-slot="workspace-label"]').textContent())?.includes(kitroom.name),
      "Single workspace auto-select failed",
    );

    const crossTenantDeny = await page.evaluate(async (tenantId) => {
      const res = await fetch("/api/v1/merchant/products", {
        credentials: "include",
        headers: { "X-Tenant-Id": tenantId },
      });
      const json = await res.json().catch(() => ({}));
      return { status: res.status, code: json.code };
    }, loomcraft.id);
    assert(
      crossTenantDeny.status === 403 && crossTenantDeny.code === "MEMBERSHIP_REQUIRED",
      `Expected 403 MEMBERSHIP_REQUIRED, got ${JSON.stringify(crossTenantDeny)}`,
    );

    // 3. Revoke single-tenant user's membership live -> next workspace refresh transitions to no_accessible_workspaces
    dispPsqlQuery(
      bootUser,
      dbName,
      `UPDATE memberships SET status = 'REVOKED', revoked_at = now(), updated_at = now()
       WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${singleEmail}');`,
    );
    await page.reload({ waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: /no workspace access/i }).waitFor();

    const persistFinal = readPersist();
    assert(
      JSON.stringify(persistInitial) === JSON.stringify(persistFinal),
      `Persistent DB mutated: ${JSON.stringify(persistInitial)} -> ${JSON.stringify(persistFinal)}`,
    );

    const evidence = {
      checkpoint: "9A.4",
      marker: "LIVE_9A4_WORKSPACE_ISOLATION_OK",
      verifiedAt: new Date().toISOString(),
      tenantsVerified: [kitroom.slug, loomcraft.slug],
      productCounts: {
        kitroom: kitroomData.titles.length,
        loomcraft: loomcraftData.titles.length,
        overlap: overlap.length,
      },
      checks: {
        multiTenantExplicitSelection: true,
        noTenantUuidLabelsInUi: true,
        switcherDesktopAndMobile: true,
        missingTenantHeaderRejected: missingHeaderStatus,
        singleTenantAutoSelected: true,
        crossTenantRejected403: crossTenantDeny,
        revokedMembershipBlocked: true,
        zeroWebStorageEntries: true,
      },
      axe: axeChecks,
      persistentDbUnchanged: persistFinal,
      screenshots: [
        "docs/evidence/phase-9a/9a4-workspace-switcher-desktop.png",
        "docs/evidence/phase-9a/9a4-workspace-switcher-mobile.png",
        "docs/evidence/phase-9a/9a4-kitroom-workspace.png",
        "docs/evidence/phase-9a/9a4-loomcraft-workspace.png",
      ],
    };
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "9a4-workspace-isolation-verification.json"),
      `${JSON.stringify(evidence, null, 2)}\n`,
    );
    console.log("LIVE_9A4_WORKSPACE_ISOLATION_OK");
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
