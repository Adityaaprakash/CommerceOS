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
const DISP_PG_CONTAINER = "cos-verify-9a3-pg";
const DISP_PG_PORT = 55443;
const BACKEND_PORT = 18098;
const MERCHANT_PORT = 5173;
const REDIS_DB = 15;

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

function sha256Hex(value) {
  return crypto.createHash("sha256").update(value, "utf8").digest("hex");
}

function extractCookieHeader(setCookieHeaders) {
  return setCookieHeaders.map((h) => h.split(";")[0]).join("; ");
}

async function registerSeededMerchant(backendOrigin, merchantOrigin, email, password, displayName) {
  const csrfRes = await fetch(`${backendOrigin}/api/v1/auth/csrf`, {
    headers: { Origin: merchantOrigin },
  });
  assert(csrfRes.status === 200, `CSRF fetch failed (${csrfRes.status})`);
  const csrfJson = await csrfRes.json();
  const cookies = csrfRes.headers.getSetCookie ? csrfRes.headers.getSetCookie() : [];
  const regRes = await fetch(`${backendOrigin}/api/v1/auth/register`, {
    method: "POST",
    headers: {
      Origin: merchantOrigin,
      "Content-Type": "application/json",
      "X-CSRF-Token": csrfJson.csrfToken,
      Cookie: extractCookieHeader(cookies),
    },
    body: JSON.stringify({ email, password, displayName }),
  });
  assert(regRes.status === 202, `Seed register failed for ${email}: ${regRes.status}`);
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

  // Ephemeral runtime-only synthetic credentials (never persisted to evidence JSON or git)
  const primaryEmail = "verify-ops-9a3@kitroom.example";
  const mfaEmail = "verify-mfa-9a3@kitroom.example";
  const testPassword = `Ephemeral#${crypto.randomBytes(10).toString("hex")}`;
  const verifyToken = crypto.randomBytes(24).toString("base64url");

  let spaServer = null;
  let browser = null;
  const consoleErrors = [];
  const axeChecks = [];

  try {
    await waitForHttp(`${backendOrigin}/actuator/health`, 90_000);
    spaServer = await startMerchantSpaProxy(DIST_DIR, BACKEND_PORT, MERCHANT_PORT);

    // Seed two merchant users via real backend AuthController in disposable clone only
    await registerSeededMerchant(
      backendOrigin,
      merchantOrigin,
      primaryEmail,
      testPassword,
      "Kitroom Operations",
    );
    await registerSeededMerchant(
      backendOrigin,
      merchantOrigin,
      mfaEmail,
      testPassword,
      "Mandatory MFA User",
    );

    // Set known verification token hash for user #1 (for real UI /auth/verify-email flow)
    // and assign CATALOG membership to first tenant; mark user #2 verified + mfa_mandatory=true
    const tenantId = dispPsqlQuery(
      bootUser,
      dbName,
      "SELECT id FROM tenants ORDER BY slug LIMIT 1;",
    );
    assert(tenantId.length > 0, "Expected at least one tenant in disposable clone");

    dispPsqlQuery(
      bootUser,
      dbName,
      `
      UPDATE merchant_verification_tokens
         SET token_hash = '${sha256Hex(verifyToken)}'
       WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${primaryEmail}')
         AND purpose = 'VERIFY_EMAIL'
         AND consumed_at IS NULL;

      INSERT INTO memberships (id, tenant_id, merchant_user_id, system_role, extra_permissions, status, version, created_at, updated_at)
      SELECT gen_random_uuid(), '${tenantId}', id, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now()
        FROM merchant_users WHERE normalized_email = '${primaryEmail}';

      UPDATE merchant_users
         SET verified_at = now(), mfa_mandatory = true, updated_at = now()
       WHERE normalized_email = '${mfaEmail}';
      `,
    );

    browser = await chromium.launch({ headless: true });
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();
    page.on("pageerror", (err) => consoleErrors.push(`pageerror: ${err.message}`));
    page.on("console", (msg) => {
      if (msg.type() === "error") consoleErrors.push(`console: ${msg.text()}`);
    });

    // 1. Unauthenticated /orders redirects to /auth/login?next=%2Forders (no protected flash)
    await page.goto(`${merchantOrigin}/orders`, { waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();
    assert(
      page.url().includes("/auth/login?next=%2Forders"),
      `Expected next param, got ${page.url()}`,
    );
    assert(
      (await page.getByRole("heading", { name: "Orders" }).count()) === 0,
      "Protected content flashed",
    );
    axeChecks.push(await runAxe(page, "login-desktop-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a3-login-desktop.png"),
      fullPage: true,
    });

    // 2. Mobile login screenshot
    await page.setViewportSize({ width: 390, height: 844 });
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a3-login-mobile.png"),
      fullPage: true,
    });
    await page.setViewportSize({ width: 1440, height: 900 });

    // 3. Invalid login shows validation & non-enumerating error screenshot
    await page.getByLabel("Work email").fill(primaryEmail);
    await page.getByLabel("Password", { exact: true }).fill("wrong-password-123");
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByText("Invalid email or password.").waitFor();
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a3-validation-state.png"),
      fullPage: true,
    });

    // 4. Verify email token UI flow (strips ?token= from URL bar and calls POST /auth/verify-email)
    await page.goto(
      `${merchantOrigin}/auth/verify-email?token=${encodeURIComponent(verifyToken)}`,
      {
        waitUntil: "networkidle",
      },
    );
    assert(!page.url().includes("token="), "Verify email token remained in URL bar");
    await page.getByRole("button", { name: "Confirm email verification" }).click();
    await page.getByText(/email verified/i).waitFor();

    // 5. Real login -> redirects back to /orders, survives refresh, HttpOnly cookie, zero storage tokens
    await page.goto(`${merchantOrigin}/`, { waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();
    await page.getByLabel("Work email").fill(primaryEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    await page.locator('nav[aria-label="Merchant workspace navigation"] a[href="/orders"]').click();
    await page.getByRole("heading", { level: 1, name: "Orders" }).waitFor();
    await page.reload({ waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: "Orders" }).waitFor();
    axeChecks.push(await runAxe(page, "authenticated-orders-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a3-authenticated-shell.png"),
      fullPage: false,
    });

    const cookies = await context.cookies(merchantOrigin);
    const merchantCookie = cookies.find((c) => c.name === "cos_merchant");
    assert(Boolean(merchantCookie?.httpOnly), "cos_merchant cookie missing or not HttpOnly");

    const clientCheck = await page.evaluate(() => ({
      docCookieHasMerchant: document.cookie.includes("cos_merchant"),
      localStorageLen: window.localStorage.length,
      sessionStorageLen: window.sessionStorage.length,
    }));
    assert(!clientCheck.docCookieHasMerchant, "Session cookie readable by JavaScript");
    assert(
      clientCheck.localStorageLen === 0 && clientCheck.sessionStorageLen === 0,
      "Unexpected Web Storage entries found after login",
    );

    // 6. Missing-CSRF logout MUST be rejected 403 CSRF_INVALID
    const csrfRejectStatus = await page.evaluate(async () => {
      const res = await fetch("/api/v1/auth/logout", {
        method: "POST",
        credentials: "include",
      });
      const body = await res.json().catch(() => ({}));
      return { status: res.status, code: body.code };
    });
    assert(
      csrfRejectStatus.status === 403 && csrfRejectStatus.code === "CSRF_INVALID",
      `Expected 403 CSRF_INVALID on missing-CSRF logout, got ${JSON.stringify(csrfRejectStatus)}`,
    );

    // 7. Authenticated merchant hitting /api/v1/platform/** MUST be rejected 403
    const merchantPlatformStatus = await page.evaluate(async () => {
      const res = await fetch("/api/v1/platform/tenants", { credentials: "include" });
      return res.status;
    });
    assert(
      merchantPlatformStatus === 403,
      `Expected merchant -> platform 403, got ${merchantPlatformStatus}`,
    );

    // 8. Logout via ProfileMenu UI -> 204, cookie cleared, Back does not restore protected content
    await page.getByRole("button", { name: /kitroom operations/i }).click();
    await page.getByRole("menuitem", { name: "Sign out" }).click();
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();
    const cookiesAfterLogout = await context.cookies(merchantOrigin);
    assert(
      !cookiesAfterLogout.some((c) => c.name === "cos_merchant" && c.value),
      "cos_merchant cookie still present after logout",
    );
    await page.goBack({ waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();
    assert(
      (await page.getByRole("heading", { name: "Orders" }).count()) === 0,
      "Back restored /orders",
    );

    // 9. Audience isolation checks (shopper & platform cookies rejected on merchant origin)
    const shopperIsolation = await fetch(`${backendOrigin}/api/v1/auth/workspaces`, {
      headers: { Origin: merchantOrigin, Cookie: "cos_shopper=invalid-cross-audience-token" },
    });
    const shopperBody = await shopperIsolation.json().catch(() => ({}));
    assert(
      shopperIsolation.status === 403 && shopperBody.code === "AUDIENCE_MISMATCH",
      `Expected shopper cookie -> 403 AUDIENCE_MISMATCH, got ${shopperIsolation.status} ${JSON.stringify(shopperBody)}`,
    );

    const platformIsolation = await fetch(`${backendOrigin}/api/v1/auth/session`, {
      headers: { Origin: merchantOrigin, Cookie: "cos_platform=invalid-cross-audience-token" },
    });
    const platformBody = await platformIsolation.json().catch(() => ({}));
    assert(
      platformIsolation.status === 403 && platformBody.code === "AUDIENCE_MISMATCH",
      `Expected platform cookie -> 403 AUDIENCE_MISMATCH, got ${platformIsolation.status} ${JSON.stringify(platformBody)}`,
    );

    // 10. MFA_ENROLL_REQUIRED user is gated away from /orders to /auth/mfa-enroll
    await page.goto(`${merchantOrigin}/auth/login`, { waitUntil: "networkidle" });
    await page.getByLabel("Work email").fill(mfaEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /mfa enrollment required/i }).waitFor();
    await page.goto(`${merchantOrigin}/orders`, { waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: /mfa enrollment required/i }).waitFor();
    await page.getByRole("button", { name: "Sign out" }).click();
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();

    // 11. Server-side revoked session transitions cleanly back to /auth/login
    await page.getByLabel("Work email").fill(primaryEmail);
    await page.getByLabel("Password", { exact: true }).fill(testPassword);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    dispPsqlQuery(
      bootUser,
      dbName,
      `UPDATE merchant_sessions SET revoked_at = now(), revocation_reason = 'TEST_REVOKE'
       WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email = '${primaryEmail}')
         AND revoked_at IS NULL;`,
    );
    await page.goto(`${merchantOrigin}/orders`, { waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: "Sign in" }).waitFor();

    // 12. Password reset route strips URL token immediately
    await page.goto(`${merchantOrigin}/auth/password/reset?token=ephemeral-demo-token`, {
      waitUntil: "networkidle",
    });
    assert(!page.url().includes("token="), "Password reset token remained in URL bar");

    const realErrors = consoleErrors.filter((e) => !e.includes("401") && !e.includes("403"));
    assert(realErrors.length === 0, `Unexpected runtime errors: ${realErrors.join(" | ")}`);

    const persistFinal = readPersist();
    assert(
      JSON.stringify(persistInitial) === JSON.stringify(persistFinal),
      `Persistent DB mutated: ${JSON.stringify(persistInitial)} -> ${JSON.stringify(persistFinal)}`,
    );

    const evidence = {
      checkpoint: "9A.3",
      marker: "LIVE_9A3_AUTHENTICATION_OK",
      verifiedAt: new Date().toISOString(),
      checks: {
        unauthRedirectNext: true,
        noProtectedFlash: true,
        invalidCredentialsMessage: true,
        emailVerificationTokenStrippedAndAccepted: true,
        loginRedirectAndReloadPersistence: true,
        httpOnlyCookieUnreadableInJs: true,
        zeroWebStorageEntries: true,
        missingCsrfLogoutRejected403: csrfRejectStatus,
        merchantPlatformBoundaryStatus: merchantPlatformStatus,
        logoutClearedCookieAndBackBlocked: true,
        shopperCookieAudienceMismatch403: true,
        platformCookieAudienceMismatch403: true,
        mfaEnrollRequiredGated: true,
        revokedSessionRecoveredToLogin: true,
        passwordResetTokenStripped: true,
      },
      axe: axeChecks,
      persistentDbUnchanged: persistFinal,
      screenshots: [
        "docs/evidence/phase-9a/9a3-login-desktop.png",
        "docs/evidence/phase-9a/9a3-login-mobile.png",
        "docs/evidence/phase-9a/9a3-validation-state.png",
        "docs/evidence/phase-9a/9a3-authenticated-shell.png",
      ],
    };
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "9a3-authentication-verification.json"),
      `${JSON.stringify(evidence, null, 2)}\n`,
    );
    console.log("LIVE_9A3_AUTHENTICATION_OK");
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
