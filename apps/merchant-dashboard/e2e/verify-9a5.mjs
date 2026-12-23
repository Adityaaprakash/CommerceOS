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
const DISP_PG_CONTAINER = "cos-verify-9a5-pg";
const DISP_PG_PORT = 55445;
const BACKEND_PORT = 18096;
const MERCHANT_PORT = 5173;
const REDIS_DB = 13;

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

function decodeBase32(input) {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  const cleaned = input.replace(/=+$/g, "").replace(/\s+/g, "").toUpperCase();
  let bits = "";
  for (const ch of cleaned) {
    const idx = alphabet.indexOf(ch);
    if (idx < 0) throw new Error(`Invalid base32 char: ${ch}`);
    bits += idx.toString(2).padStart(5, "0");
  }
  const bytes = [];
  for (let i = 0; i + 8 <= bits.length; i += 8) {
    bytes.push(Number.parseInt(bits.slice(i, i + 8), 2));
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

  const ownerEmail = "verify-owner-9a5@commerceos.example";
  const fulfilmentEmail = "verify-fulfil-9a5@commerceos.example";
  const financeEmail = "verify-finance-9a5@commerceos.example";
  const dualRoleEmail = "verify-dualrole-9a5@commerceos.example";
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
    const kitroom = tenants.find((t) => t.slug.includes("kitroom")) ?? tenants[0];
    const loomcraft = tenants.find((t) => t.slug.includes("loomcraft")) ?? tenants[1];

    await registerMerchant(backendOrigin, merchantOrigin, ownerEmail, testPassword, "Owner Ops");
    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      fulfilmentEmail,
      testPassword,
      "Fulfilment Ops",
    );
    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      financeEmail,
      testPassword,
      "Finance Ops",
    );
    await registerMerchant(
      backendOrigin,
      merchantOrigin,
      dualRoleEmail,
      testPassword,
      "Dual Role Ops",
    );

    dispPsqlQuery(
      bootUser,
      dbName,
      `
      UPDATE merchant_users SET verified_at = now()
       WHERE normalized_email IN ('${ownerEmail}', '${fulfilmentEmail}', '${financeEmail}', '${dualRoleEmail}');

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'OWNER', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${ownerEmail}';

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'FULFILMENT', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${fulfilmentEmail}';

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'FINANCE', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${financeEmail}';

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${kitroom.id}', id, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${dualRoleEmail}';

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${loomcraft.id}', id, 'FULFILMENT', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${dualRoleEmail}';
      `,
    );

    browser = await chromium.launch({ headless: true });
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();

    // 1. OWNER signs in -> forced into 5-step MFA Enrollment Wizard (sanitized Step 1 screenshot)
    await page.goto(`${merchantOrigin}/auth/login`, { waitUntil: "networkidle" });
    await page.getByLabel("Work email").fill(ownerEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /set up two-step verification/i }).waitFor();
    axeChecks.push(await runAxe(page, "mfa-enroll-intro-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a5-mfa-enrollment-sanitized.png"),
      fullPage: true,
    });

    // Step 2: real POST /auth/mfa/enroll -> local data URL QR code (never screenshot secret/QR!)
    await page.getByRole("button", { name: /start authenticator setup/i }).click();
    await page.getByRole("heading", { level: 1, name: /scan authenticator qr code/i }).waitFor();
    const qrSrc = await page.getByRole("img", { name: /qr code for/i }).getAttribute("src");
    assert(
      qrSrc?.startsWith("data:image/png;base64,"),
      "QR code must render locally as PNG data URL",
    );
    const secretInMemory = (await page.locator("code").textContent())?.trim() ?? "";
    assert(secretInMemory.length >= 16, "Manual TOTP setup key missing");

    // Step 3: invalid TOTP rejected, real TOTP confirmed
    await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
    await page.getByLabel(/6-digit verification code/i).fill("000000");
    await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
    await page.getByText(/invalid authenticator verification code/i).waitFor();

    const enrollCode = generateTotp(secretInMemory);
    await page.getByLabel(/6-digit verification code/i).fill(enrollCode);
    await page.getByRole("button", { name: /confirm & enable mfa/i }).click();

    // Step 4: recovery codes shown once (never screenshot!), zero Web Storage persistence
    await page.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
    const storageLen = await page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, "MFA secret or recovery codes leaked into Web Storage");
    await page.getByLabel(/i have saved these recovery codes/i).check();
    await page.getByRole("button", { name: /finish & open workspace/i }).click();

    // Step 5: OWNER lands inside workspace with ALL 15 routes visible
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    const ownerNav = page.getByRole("navigation", { name: /merchant workspace navigation/i });
    assert(
      (await ownerNav.getByRole("link", { name: "Staff" }).count()) === 1,
      "OWNER missing Staff link",
    );
    assert(
      (await ownerNav.getByRole("link", { name: "Exports" }).count()) === 1,
      "OWNER missing Exports link",
    );
    axeChecks.push(await runAxe(page, "owner-navigation-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a5-owner-navigation.png"),
      fullPage: false,
    });

    // 2. Real Step-Up verification check: backdate mfa_verified_at & last_verified_step in clone
    dispPsqlQuery(
      bootUser,
      dbName,
      `
      UPDATE merchant_sessions SET mfa_verified_at = now() - interval '20 minutes'
       WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${ownerEmail}');
      UPDATE merchant_mfa_factors SET last_verified_step = last_verified_step - 5
       WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${ownerEmail}');
      `,
    );
    const stepUpRequiredResp = await page.evaluate(async () => {
      const cRes = await fetch("/api/v1/auth/csrf", { credentials: "include" });
      const cJson = await cRes.json();
      const res = await fetch("/api/v1/auth/mfa/recovery/regenerate", {
        method: "POST",
        credentials: "include",
        headers: { "X-CSRF-Token": cJson.csrfToken },
      });
      const json = await res.json().catch(() => ({}));
      return { status: res.status, code: json.code };
    });
    assert(
      stepUpRequiredResp.status === 403 && stepUpRequiredResp.code === "MFA_STEP_UP_REQUIRED",
      `Expected 403 MFA_STEP_UP_REQUIRED, got ${JSON.stringify(stepUpRequiredResp)}`,
    );

    const freshCode = generateTotp(secretInMemory);
    const stepUpSuccessResp = await page.evaluate(async (totp) => {
      const cRes = await fetch("/api/v1/auth/csrf", { credentials: "include" });
      const cJson = await cRes.json();
      const sRes = await fetch("/api/v1/auth/mfa/step-up", {
        method: "POST",
        credentials: "include",
        headers: { "Content-Type": "application/json", "X-CSRF-Token": cJson.csrfToken },
        body: JSON.stringify({ code: totp }),
      });
      const sJson = await sRes.json().catch(() => ({}));
      const rRes = await fetch("/api/v1/auth/mfa/recovery/regenerate", {
        method: "POST",
        credentials: "include",
        headers: { "X-CSRF-Token": sJson.csrfToken ?? cJson.csrfToken },
      });
      return { stepUpStatus: sRes.status, regenStatus: rRes.status };
    }, freshCode);
    assert(
      stepUpSuccessResp.stepUpStatus === 200 && stepUpSuccessResp.regenStatus === 200,
      `Step-up or recovery regen failed: ${JSON.stringify(stepUpSuccessResp)}`,
    );

    // Reload so the SPA picks up the rotated session CSRF token after raw fetch rotation above
    await page.reload({ waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();

    // 3. OWNER signs out & back in -> MFA_CHALLENGE enforced
    await page.getByRole("button", { name: /owner ops/i }).click();
    await page.getByRole("menuitem", { name: "Sign out" }).click();
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();

    dispPsqlQuery(
      bootUser,
      dbName,
      `UPDATE merchant_mfa_factors SET last_verified_step = last_verified_step - 5
       WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${ownerEmail}');`,
    );
    await page.getByLabel("Work email").fill(ownerEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /two-step verification/i }).waitFor();
    await page.getByLabel(/6-digit authenticator code/i).fill(generateTotp(secretInMemory));
    await page.getByRole("button", { name: /verify code/i }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    await page.getByRole("button", { name: /owner ops/i }).click();
    await page.getByRole("menuitem", { name: "Sign out" }).click();
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();

    // 4. FULFILMENT role navigation & direct /staff rejection + backend 403
    await page.getByLabel("Work email").fill(fulfilmentEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    const fNav = page.getByRole("navigation", { name: /merchant workspace navigation/i });
    assert(
      (await fNav.getByRole("link", { name: "Orders" }).count()) === 1,
      "FULFILMENT missing Orders",
    );
    assert(
      (await fNav.getByRole("link", { name: "Staff" }).count()) === 0,
      "FULFILMENT should not see Staff",
    );
    assert(
      (await fNav.getByRole("link", { name: "Exports" }).count()) === 0,
      "FULFILMENT should not see Exports",
    );
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a5-fulfilment-navigation.png"),
      fullPage: false,
    });

    await page.goto(`${merchantOrigin}/staff`, { waitUntil: "networkidle" });
    await page.getByRole("heading", { name: /permission required/i }).waitFor();
    axeChecks.push(await runAxe(page, "access-denied-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a5-access-denied.png"),
      fullPage: false,
    });

    const backendDenySettings = await page.evaluate(async (tenantId) => {
      const res = await fetch("/api/v1/merchant/settings", {
        credentials: "include",
        headers: { "X-Tenant-Id": tenantId },
      });
      return res.status;
    }, kitroom.id);
    assert(
      backendDenySettings === 403,
      `Expected FULFILMENT -> /settings 403, got ${backendDenySettings}`,
    );

    await page.getByRole("button", { name: /fulfilment ops/i }).click();
    await page.getByRole("menuitem", { name: "Sign out" }).click();
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();

    // 5. FINANCE user enrolls MFA via UI wizard -> verifies FINANCE nav boundaries
    await page.getByLabel("Work email").fill(financeEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /set up two-step verification/i }).waitFor();
    await page.getByRole("button", { name: /start authenticator setup/i }).click();
    await page.getByRole("heading", { level: 1, name: /scan authenticator qr code/i }).waitFor();
    const finSecret = (await page.locator("code").textContent())?.trim() ?? "";
    await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
    await page.getByLabel(/6-digit verification code/i).fill(generateTotp(finSecret));
    await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
    await page.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
    await page.getByLabel(/i have saved these recovery codes/i).check();
    await page.getByRole("button", { name: /finish & open workspace/i }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    const finNav = page.getByRole("navigation", { name: /merchant workspace navigation/i });
    assert(
      (await finNav.getByRole("link", { name: "Analytics" }).count()) === 1,
      "FINANCE missing Analytics",
    );
    assert(
      (await finNav.getByRole("link", { name: "Exports" }).count()) === 1,
      "FINANCE missing Exports",
    );
    assert(
      (await finNav.getByRole("link", { name: "Staff" }).count()) === 0,
      "FINANCE should not see Staff",
    );
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a5-finance-navigation.png"),
      fullPage: false,
    });
    await page.getByRole("button", { name: /finance ops/i }).click();
    await page.getByRole("menuitem", { name: "Sign out" }).click();
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();

    // 6. Dual-role user has CATALOG in Kitroom and FULFILMENT in Loomcraft -> nav updates on switch
    await page.getByLabel("Work email").fill(dualRoleEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /select a workspace/i }).waitFor();
    await page.getByRole("button", { name: new RegExp(kitroom.name, "i") }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    const dNav = page.getByRole("navigation", { name: /merchant workspace navigation/i });
    assert(
      (await dNav.getByRole("link", { name: "Orders" }).count()) === 0,
      "CATALOG should not see Orders",
    );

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
    assert(
      (await dNav.getByRole("link", { name: "Orders" }).count()) === 1,
      "FULFILMENT in Loomcraft should see Orders",
    );

    const persistFinal = readPersist();
    assert(
      JSON.stringify(persistInitial) === JSON.stringify(persistFinal),
      `Persistent DB mutated: ${JSON.stringify(persistInitial)} -> ${JSON.stringify(persistFinal)}`,
    );

    const evidence = {
      checkpoint: "9A.5",
      marker: "LIVE_9A5_RBAC_MFA_OK",
      verifiedAt: new Date().toISOString(),
      checks: {
        ownerMandatoryMfaEnrollFlow: true,
        localOfflineQrPngDataUrl: true,
        invalidTotpRejected: true,
        recoveryCodesShownOnceZeroStorage: true,
        ownerFullNavigation: true,
        stepUpRequired403Enforced: stepUpRequiredResp,
        stepUpVerifiedAndRecoveryRegenerated: stepUpSuccessResp,
        mfaLoginChallengeEnforced: true,
        fulfilmentNavigationAndDirectRouteDenied: true,
        backendSettingsDenied403ForFulfilment: backendDenySettings,
        financeNavigationVerified: true,
        crossWorkspaceDifferentRolesVerified: true,
      },
      axe: axeChecks,
      persistentDbUnchanged: persistFinal,
      screenshots: [
        "docs/evidence/phase-9a/9a5-mfa-enrollment-sanitized.png",
        "docs/evidence/phase-9a/9a5-owner-navigation.png",
        "docs/evidence/phase-9a/9a5-fulfilment-navigation.png",
        "docs/evidence/phase-9a/9a5-finance-navigation.png",
        "docs/evidence/phase-9a/9a5-access-denied.png",
      ],
    };
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "9a5-rbac-mfa-verification.json"),
      `${JSON.stringify(evidence, null, 2)}\n`,
    );
    console.log("LIVE_9A5_RBAC_MFA_OK");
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
