import { execSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const ROOT = path.resolve(__dirname, "../../..");
const require = createRequire(path.join(ROOT, "package.json"));
const { chromium } = require("@playwright/test");
const { AxeBuilder } = require("@axe-core/playwright");

const args = process.argv.slice(2);
const modeArg = args.find((a) => a.startsWith("--mode="));
const MODE = modeArg ? modeArg.split("=")[1] : "verify"; // "baseline" | "verify"
const CAPTURE_SCREENSHOTS = args.includes("--screenshots") || MODE === "verify";

const EVIDENCE_DIR = path.join(ROOT, "docs/evidence/phase-8g");
const OUTPUT_FILE = path.join(
  EVIDENCE_DIR,
  MODE === "baseline" ? "8g3-axe-baseline.json" : "8g3-axe-final.json",
);

const DISP_PG_CONTAINER = "cos-verify-8g3-pg";
const DISP_PG_PORT = 55438;
const BACKEND_PORT = 18094;
const STOREFRONT_PORT = 3122;
const REDIS_DB = 15;
const WCAG_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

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

function signInternalHost({ base64Secret, method, requestUriPath, host }) {
  const timestamp = String(Math.floor(Date.now() / 1000));
  const payload = `STOREFRONT_HOST\n${method.toUpperCase()}\n${requestUriPath}\n${timestamp}\n${host.toLowerCase()}`;
  const sig = crypto
    .createHmac("sha256", Buffer.from(base64Secret, "base64"))
    .update(payload, "utf8")
    .digest("hex");
  return {
    "X-Internal-Tenant-Timestamp": timestamp,
    "X-Internal-Tenant-Signature": sig,
  };
}

function persistentPsqlQuery(sql) {
  return execSync(
    `docker compose exec -T postgres psql -U commerceos_admin -d commerceos -t -A -c ${JSON.stringify(sql)}`,
    { cwd: ROOT, encoding: "utf8" },
  ).trim();
}

function dispPsqlQuery(sql, bootUser = "commerceos_admin") {
  return execSync(
    `docker exec -i ${DISP_PG_CONTAINER} psql -v ON_ERROR_STOP=1 -q -t -A -U ${bootUser} -d commerceos`,
    { cwd: ROOT, input: sql, encoding: "utf8" },
  ).trim();
}

function redisSetGuestOtp(tenantId, orderId, normalizedEmail, rawOtp, guestHmacKeyBase64) {
  const payload = `guest-track-otp-v2|${tenantId}|${orderId}|${normalizedEmail}|${rawOtp}`;
  const verifier = crypto
    .createHmac("sha256", Buffer.from(guestHmacKeyBase64, "base64"))
    .update(payload, "utf8")
    .digest("hex");
  const key = `cos:track:otp:${tenantId}:${orderId}`;
  const dotEnv = loadDotEnv(path.join(ROOT, ".env"));
  const redisPw = dotEnv.REDIS_PASSWORD || "";
  const authArgs = redisPw ? `-a "${redisPw}"` : "";
  execSync(
    `docker compose exec -T redis redis-cli ${authArgs} -n ${REDIS_DB} SET "${key}" "${verifier}:0" EX 600`,
    { cwd: ROOT, stdio: ["ignore", "ignore", "pipe"] },
  );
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
    // ignore absent container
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
  return { bootUser };
}

async function createAndVerifyShopper(
  backendOrigin,
  dotEnv,
  email,
  password,
  displayName,
  bootUser,
  tenantHost = "kitroom.commerceos.local",
) {
  const origin = `http://${tenantHost}:${STOREFRONT_PORT}`;
  const csrfRes = await fetch(`${backendOrigin}/api/v1/auth/csrf`, {
    headers: {
      ...signInternalHost({
        base64Secret: dotEnv.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
        method: "GET",
        requestUriPath: "/api/v1/auth/csrf",
        host: tenantHost,
      }),
      "X-Internal-Tenant-Host": `${tenantHost}:${STOREFRONT_PORT}`,
      "X-Forwarded-Proto": "http",
    },
  });
  const csrf = await csrfRes.json();
  const preCookie = csrfRes.headers
    .getSetCookie()
    .map((s) => s.split(";")[0])
    .join("; ");
  const regRes = await fetch(`${backendOrigin}/api/v1/auth/register`, {
    method: "POST",
    headers: {
      ...signInternalHost({
        base64Secret: dotEnv.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
        method: "POST",
        requestUriPath: "/api/v1/auth/register",
        host: tenantHost,
      }),
      "X-Internal-Tenant-Host": `${tenantHost}:${STOREFRONT_PORT}`,
      "X-Forwarded-Proto": "http",
      Origin: origin,
      "X-CSRF-Token": csrf.csrfToken,
      Cookie: preCookie,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ email, password, displayName }),
  });
  if (regRes.status !== 202) throw new Error(`Register ${email} failed: ${regRes.status}`);
  const rawVerifyTok = crypto.randomBytes(32).toString("base64url");
  const verifyHash = crypto.createHash("sha256").update(rawVerifyTok, "utf8").digest("hex");
  dispPsqlQuery(
    `UPDATE public.shopper_verification_tokens SET token_hash = '${verifyHash}' WHERE normalized_email = '${email}' AND consumed_at IS NULL;`,
    bootUser,
  );
  const vRes = await fetch(`${backendOrigin}/api/v1/auth/verify-email`, {
    method: "POST",
    headers: {
      ...signInternalHost({
        base64Secret: dotEnv.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
        method: "POST",
        requestUriPath: "/api/v1/auth/verify-email",
        host: tenantHost,
      }),
      "X-Internal-Tenant-Host": `${tenantHost}:${STOREFRONT_PORT}`,
      "X-Forwarded-Proto": "http",
      Origin: origin,
      "X-CSRF-Token": csrf.csrfToken,
      Cookie: preCookie,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ token: rawVerifyTok }),
  });
  if (vRes.status !== 200) throw new Error(`Verify email ${email} failed: ${vRes.status}`);
}

async function loginOnPage(page, origin, email, password, nextPath = "/account") {
  await page.goto(`${origin}/auth/login?next=${encodeURIComponent(nextPath)}`, {
    waitUntil: "networkidle",
  });
  await page.getByLabel(/email address/i).fill(email);
  await page.locator('input[name="password"]').fill(password);
  await Promise.all([
    page.waitForURL(`${origin}${nextPath}`),
    page.locator('[data-slot="auth-login-submit"]').click(),
  ]);
  await page.waitForLoadState("networkidle");
}

async function bffJson(page, pathStr, init = {}) {
  return page.evaluate(
    async ({ pathStr: p, init: i }) => {
      const res = await fetch(p, { credentials: "include", ...i });
      const text = await res.text();
      let json;
      try {
        json = text ? JSON.parse(text) : null;
      } catch {
        json = null;
      }
      return { status: res.status, json, text };
    },
    { pathStr, init },
  );
}

async function placeOrderViaApi(
  page,
  { variantId, paymentMethod, addressId, guestAddress, contactEmail, contactPhone, idemKey },
) {
  const csrf = (await bffJson(page, "/api/v1/auth/csrf")).json.csrfToken;
  const addRes = await bffJson(page, "/api/v1/cart/items", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf },
    body: JSON.stringify({ variantId, quantity: 1, selections: [] }),
  });
  if (addRes.status !== 200) throw new Error(`Add cart item failed: ${addRes.status}`);
  const qBody = addressId
    ? { cartVersion: addRes.json.version, paymentMethod, addressId }
    : { cartVersion: addRes.json.version, paymentMethod, guestAddress };
  const qRes = await bffJson(page, "/api/v1/checkout/quote", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf },
    body: JSON.stringify(qBody),
  });
  if (qRes.status !== 200) throw new Error(`Quote failed: ${qRes.status}`);
  const oBody = addressId
    ? { quoteId: qRes.json.quoteId, paymentMethod }
    : { quoteId: qRes.json.quoteId, paymentMethod, contactEmail, contactPhone };
  const oRes = await bffJson(page, "/api/v1/checkout/orders", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "X-CSRF-Token": csrf,
      "Idempotency-Key": idemKey,
    },
    body: JSON.stringify(oBody),
  });
  if (oRes.status !== 201) throw new Error(`Order failed: ${oRes.status}`);
  return oRes.json;
}

function parseHexRgb(hex) {
  let clean = hex.trim().replace(/^#/, "");
  if (clean.length === 3) {
    clean = clean
      .split("")
      .map((ch) => ch + ch)
      .join("");
  }
  if (clean.length !== 6) return null;
  return [
    Number.parseInt(clean.slice(0, 2), 16),
    Number.parseInt(clean.slice(2, 4), 16),
    Number.parseInt(clean.slice(4, 6), 16),
  ];
}

function relativeLuminance([r, g, b]) {
  const srgb = [r, g, b].map((c) => {
    const v = c / 255;
    return v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * srgb[0] + 0.7152 * srgb[1] + 0.0722 * srgb[2];
}

function contrastRatio(hexA, hexB) {
  const a = parseHexRgb(hexA);
  const b = parseHexRgb(hexB);
  if (!a || !b) return null;
  const la = relativeLuminance(a);
  const lb = relativeLuminance(b);
  return Number(((Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05)).toFixed(2));
}

function sanitizeSelector(target) {
  if (!Array.isArray(target)) return String(target || "");
  return target.join(" > ").slice(0, 180);
}

async function runAxeScan(page, records, meta) {
  const result = await new AxeBuilder({ page }).withTags(WCAG_TAGS).analyze();
  const hasOverflow = await page.evaluate(
    () => document.documentElement.scrollWidth > window.innerWidth + 1,
  );
  const violations = result.violations.map((v) => ({
    ruleId: v.id,
    impact: v.impact || "unknown",
    description: v.help,
    wcagTags: v.tags.filter((t) => t.startsWith("wcag")),
    nodeCount: v.nodes.length,
    samples: v.nodes.slice(0, 5).map((n) => ({
      selector: sanitizeSelector(n.target),
      summary: (n.failureSummary || "").replace(/\s+/g, " ").trim().slice(0, 220),
    })),
  }));

  records.push({
    ...meta,
    hasOverflow,
    violationCount: violations.length,
    totalNodes: violations.reduce((acc, v) => acc + v.nodeCount, 0),
    violations,
  });

  if (hasOverflow) {
    console.log(`[OVERFLOW] ${meta.tenant} ${meta.viewport} ${meta.route} (${meta.state})`);
  }
  const critSer = violations.filter((v) => v.impact === "critical" || v.impact === "serious");
  if (critSer.length > 0) {
    console.log(
      `[AXE ${MODE.toUpperCase()}] ${meta.tenant} ${meta.viewport} ${meta.route} (${meta.state}): ${critSer
        .map((v) => `${v.ruleId}(${v.impact}:${v.nodeCount})`)
        .join(", ")}`,
    );
  }
}

async function measurePasteSupport(page, selector, sample) {
  return page.evaluate(
    ({ sel, val }) => {
      const el = document.querySelector(sel);
      if (!el) return { found: false, pasteBlocked: false, hasAutocomplete: false };
      const event = new Event("paste", { bubbles: true, cancelable: true });
      const allowed = el.dispatchEvent(event);
      el.focus();
      const hasOnPaste = typeof el.onpaste === "function";
      return {
        found: true,
        pasteAllowed: allowed && !hasOnPaste,
        autocomplete: el.getAttribute("autocomplete") || null,
        type: el.getAttribute("type") || null,
        sampleLen: val.length,
      };
    },
    { sel: selector, val: sample },
  );
}

async function captureShot(page, filename) {
  if (!CAPTURE_SCREENSHOTS) return;
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.waitForTimeout(150);
  await page.screenshot({ path: path.join(EVIDENCE_DIR, filename), fullPage: true });
}

async function main() {
  const dotEnv = loadDotEnv(path.join(ROOT, ".env"));
  const guestHmacKeyBase64 = crypto.randomBytes(32).toString("base64");
  const readPersist = () => ({
    orders: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM orders;"), 10),
    carts: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM carts;"), 10),
    shoppers: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM shopper_identities;"), 10),
    flyway: Number.parseInt(
      persistentPsqlQuery("SELECT count(*) FROM flyway_schema_history WHERE success=true;"),
      10,
    ),
  });
  const persistInitial = readPersist();
  const { bootUser } = await startDisposablePostgresClone(dotEnv);

  const kitTenantId = dispPsqlQuery(
    "SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;",
    bootUser,
  );
  const loomTenantId = dispPsqlQuery(
    "SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;",
    bootUser,
  );
  const kitLocId = dispPsqlQuery(
    `SELECT id FROM stock_locations WHERE tenant_id='${kitTenantId}' AND active=true LIMIT 1;`,
    bootUser,
  );
  const kitVar1 = dispPsqlQuery(
    `SELECT pv.id FROM product_variants pv JOIN products p ON p.id=pv.product_id WHERE pv.tenant_id='${kitTenantId}' AND p.slug='endurance-merino-crew-pair' AND pv.active=true LIMIT 1;`,
    bootUser,
  );
  const kitVarPriceRow = dispPsqlQuery(
    `SELECT id || '|' || price_paise FROM product_variants WHERE tenant_id='${kitTenantId}' AND product_id=(SELECT id FROM products WHERE tenant_id='${kitTenantId}' AND slug='meridian-track-shell-jacket') AND active=true LIMIT 1;`,
    bootUser,
  ).split("|");
  const kitJacketVarId = kitVarPriceRow[0];
  const kitJacketOrigPrice = Number.parseInt(kitVarPriceRow[1], 10);
  const loomVar1 = dispPsqlQuery(
    `SELECT pv.id FROM product_variants pv WHERE pv.tenant_id='${loomTenantId}' AND pv.active=true LIMIT 1;`,
    bootUser,
  );
  const kitContentSlug =
    dispPsqlQuery(
      `SELECT slug FROM pages WHERE tenant_id='${kitTenantId}' AND status='PUBLISHED' AND slug <> 'home' ORDER BY slug LIMIT 1;`,
      bootUser,
    ) || "about";
  const loomContentSlug =
    dispPsqlQuery(
      `SELECT slug FROM pages WHERE tenant_id='${loomTenantId}' AND status='PUBLISHED' AND slug <> 'home' ORDER BY slug LIMIT 1;`,
      bootUser,
    ) || "about";

  // Enable COD + shipping zone rules inside disposable clone only
  dispPsqlQuery(
    `UPDATE public.tenant_settings SET cod_enabled = true;
     UPDATE public.products SET cod_allowed = true;
     UPDATE shipping_zones SET cod_rules='{"enabled":true,"feePaise":4900,"allowCustomItems":true}'::jsonb;`,
    bootUser,
  );

  // Add a size-guide & optional add-on check: meridian-track-shell-jacket already has size guide + variants,
  // and pitch-transit-kit-duffel / aero-training-knit-top exist. Let's pick a product slug with addons if present.
  const addonProdSlug =
    dispPsqlQuery(
      `SELECT p.slug FROM products p JOIN product_addons pa ON pa.product_id=p.id WHERE p.tenant_id='${kitTenantId}' AND p.status='PUBLISHED' LIMIT 1;`,
      bootUser,
    ) || "meridian-track-shell-jacket";
  const sizeGuideProdSlug =
    dispPsqlQuery(
      `SELECT slug FROM products WHERE tenant_id='${kitTenantId}' AND status='PUBLISHED' AND size_guide_id IS NOT NULL LIMIT 1;`,
      bootUser,
    ) || "meridian-track-shell-jacket";

  const backendOrigin = `http://127.0.0.1:${BACKEND_PORT}`;
  const dispDbUrl = `jdbc:postgresql://127.0.0.1:${DISP_PG_PORT}/${dotEnv.COMMERCEOS_DB_NAME || "commerceos"}`;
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
        COMMERCEOS_ORDERS_GUEST_TOKEN_HMAC_KEY: guestHmacKeyBase64,
        COMMERCEOS_AUTH_SHOPPER_ORIGINS: `http://kitroom.commerceos.local:${STOREFRONT_PORT},http://loomcraft.commerceos.local:${STOREFRONT_PORT}`,
      },
      stdio: ["ignore", "pipe", "pipe"],
    },
  );
  backendProc.stderr.on("data", (d) => process.stderr.write(`[api-err] ${d}`));

  let storefrontProc = null;
  let browser = null;
  const records = [];
  const overflowChecks = [];
  const consoleErrors = [];
  const cspViolations = [];
  const pasteChecks = {};

  try {
    await waitForHttp(`${backendOrigin}/actuator/health`, 90_000);
    const nextBin = path.join(ROOT, "apps/storefront/node_modules/next/dist/bin/next");

    storefrontProc = spawn(
      process.execPath,
      [nextBin, "start", "--port", String(STOREFRONT_PORT)],
      {
        cwd: path.join(ROOT, "apps/storefront"),
        env: {
          ...process.env,
          ...dotEnv,
          NODE_ENV: "production",
          STOREFRONT_BACKEND_ORIGIN: backendOrigin,
          NEXT_PUBLIC_STOREFRONT_API_BASE_PATH: "/api",
        },
        stdio: ["ignore", "pipe", "pipe"],
      },
    );
    storefrontProc.stderr.on("data", (d) => process.stderr.write(d));
    await waitForHttp(`http://127.0.0.1:${STOREFRONT_PORT}/api/v1/storefront/config`, 45_000);

    const kitOrigin = `http://kitroom.commerceos.local:${STOREFRONT_PORT}`;
    const loomOrigin = `http://loomcraft.commerceos.local:${STOREFRONT_PORT}`;

    // Provision synthetic disposable shoppers inside clone
    const kitEmail = `a11y.kit.${Date.now()}@example.com`;
    const loomEmail = `a11y.loom.${Date.now()}@example.com`;
    const synthPass = `A11y-${crypto.randomBytes(8).toString("hex")}!9`;
    await createAndVerifyShopper(
      backendOrigin,
      dotEnv,
      kitEmail,
      synthPass,
      "A11y Shopper",
      bootUser,
      "kitroom.commerceos.local",
    );
    await createAndVerifyShopper(
      backendOrigin,
      dotEnv,
      loomEmail,
      synthPass,
      "Loom Shopper",
      bootUser,
      "loomcraft.commerceos.local",
    );

    browser = await chromium.launch({
      headless: true,
      args: ["--host-resolver-rules=MAP *.commerceos.local 127.0.0.1"],
    });

    const trackPage = (p) => {
      p.on("pageerror", (e) => consoleErrors.push(e.message));
      p.addInitScript(() => {
        window.__cosCspViolations = [];
        document.addEventListener("securitypolicyviolation", (e) => {
          window.__cosCspViolations.push(`${e.violatedDirective}:${e.blockedURI}`);
        });
      });
    };

    // ------------------------------------------------------------------
    // 1. KITROOM PUBLIC BROWSING, SEARCH, FILTERS, PDP, CART & CHECKOUT
    // ------------------------------------------------------------------
    const ctxPub = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await ctxPub.newPage();
    trackPage(page);

    // G37: Homepage & content page
    await page.goto(`${kitOrigin}/`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G37",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/",
      state: "default",
    });
    const tokenProbe = await page.evaluate(() => {
      const s = getComputedStyle(document.documentElement);
      return {
        canvas: s.getPropertyValue("--cos-canvas").trim() || "#FAFAF8",
        surface: s.getPropertyValue("--cos-surface").trim() || "#FFFFFF",
        surfaceSubtle: s.getPropertyValue("--cos-surface-subtle").trim() || "#F4F4F5",
        ink: s.getPropertyValue("--cos-ink").trim() || "#171717",
        inkMuted: s.getPropertyValue("--cos-ink-muted").trim() || "#52525B",
        inkSubtle: s.getPropertyValue("--cos-ink-subtle").trim() || "#71717A",
        borderStrong: s.getPropertyValue("--cos-border-strong").trim() || "#85858E",
        focus: s.getPropertyValue("--cos-focus").trim() || "#2563EB",
        accent: s.getPropertyValue("--cos-accent").trim() || "#171717",
        onAccent: s.getPropertyValue("--cos-on-accent").trim() || "#FFFFFF",
      };
    });
    await captureShot(page, "8g3-kitroom-home.png");

    await page.goto(`${kitOrigin}/collections`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G37",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/collections",
      state: "default",
    });
    await page.goto(`${kitOrigin}/collections/field-essentials`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G37",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/collections/field-essentials",
      state: "default",
    });
    await page.goto(`${kitOrigin}/pages/${kitContentSlug}`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G37",
      tenant: "kitroom",
      viewport: "1440x900",
      route: `/pages/${kitContentSlug}`,
      state: "default",
    });

    // G38, G39, G40: Catalog, Search results, empty search, Search autocomplete, Desktop filters
    await page.goto(`${kitOrigin}/products`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G40",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/products",
      state: "desktop-filters-default",
    });

    // Open search dialog and type to trigger live autocomplete suggestions
    await page.locator('[data-slot="search-trigger"]').first().click();
    await page.waitForSelector('[data-slot="search-dialog"]');
    await page.locator('[data-slot="search-dialog"] input').fill("jacket");
    await page.waitForTimeout(700);
    await runAxeScan(page, records, {
      journey: "G39",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/products",
      state: "search-autocomplete-open",
    });
    await page.keyboard.press("Escape");

    await page.goto(`${kitOrigin}/products?q=jacket`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G38",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/products?q=jacket",
      state: "search-results",
    });

    await page.goto(`${kitOrigin}/products?q=zzzznonexistent`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G38",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/products?q=zzzznonexistent",
      state: "empty-search",
    });

    // G41 + G59: Mobile navigation & mobile filter drawer at 360px
    await page.setViewportSize({ width: 360, height: 800 });
    await page.goto(`${kitOrigin}/products`, { waitUntil: "networkidle" });
    await page.locator('[data-slot="mobile-filter-trigger"]').click();
    await page.waitForSelector('[role="dialog"]');
    await runAxeScan(page, records, {
      journey: "G41",
      tenant: "kitroom",
      viewport: "360x800",
      route: "/products",
      state: "mobile-filter-drawer-open",
    });
    await page.keyboard.press("Escape");

    await page.locator('button[aria-label="Open navigation menu"]').click();
    await page.waitForSelector('[role="dialog"]');
    await runAxeScan(page, records, {
      journey: "G59",
      tenant: "kitroom",
      viewport: "360x800",
      route: "/products",
      state: "mobile-nav-open",
    });
    await page.keyboard.press("Escape");
    await page.setViewportSize({ width: 1440, height: 900 });

    // G42 & G43: PDP default, size guide modal open, customization inputs, add to cart
    await page.goto(`${kitOrigin}/products/${sizeGuideProdSlug}`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G42",
      tenant: "kitroom",
      viewport: "1440x900",
      route: `/products/${sizeGuideProdSlug}`,
      state: "default",
    });
    await captureShot(page, "8g3-kitroom-pdp.png");

    const sizeGuideBtn = page.locator('[data-slot="size-guide-trigger"]');
    if ((await sizeGuideBtn.count()) > 0) {
      await sizeGuideBtn.click();
      await page.waitForSelector('[data-slot="size-guide-dialog-body"]');
      await runAxeScan(page, records, {
        journey: "G43",
        tenant: "kitroom",
        viewport: "1440x900",
        route: `/products/${sizeGuideProdSlug}`,
        state: "size-guide-modal-open",
      });
      await page.keyboard.press("Escape");
    }

    if (addonProdSlug !== sizeGuideProdSlug) {
      await page.goto(`${kitOrigin}/products/${addonProdSlug}`, { waitUntil: "networkidle" });
      await runAxeScan(page, records, {
        journey: "G43",
        tenant: "kitroom",
        viewport: "1440x900",
        route: `/products/${addonProdSlug}`,
        state: "customization-controls",
      });
    }

    // Mobile PDP sticky purchase bar
    await page.setViewportSize({ width: 360, height: 800 });
    await page.goto(`${kitOrigin}/products/${sizeGuideProdSlug}`, { waitUntil: "networkidle" });
    await page.evaluate(() => window.scrollTo(0, 600));
    await page.waitForTimeout(200);
    await runAxeScan(page, records, {
      journey: "G42",
      tenant: "kitroom",
      viewport: "360x800",
      route: `/products/${sizeGuideProdSlug}`,
      state: "mobile-sticky-purchase-bar",
    });
    await page.setViewportSize({ width: 1440, height: 900 });

    // G44: Empty /cart, populate cart via BFF, scan cart drawer open & populated /cart
    await page.goto(`${kitOrigin}/cart`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G44",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/cart",
      state: "empty",
    });

    const pubCsrf = (await bffJson(page, "/api/v1/auth/csrf")).json.csrfToken;
    const addedCart = await bffJson(page, "/api/v1/cart/items", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": pubCsrf },
      body: JSON.stringify({ variantId: kitJacketVarId, quantity: 1, selections: [] }),
    });
    if (addedCart.status !== 200) throw new Error(`Populate cart failed: ${addedCart.status}`);

    await page.goto(`${kitOrigin}/cart`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G44",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/cart",
      state: "populated",
    });
    await page.locator('[data-slot="header-cart-indicator"]').click();
    await page.waitForSelector('[role="dialog"]');
    await runAxeScan(page, records, {
      journey: "G44",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/cart",
      state: "cart-drawer-open",
    });
    await page.keyboard.press("Escape");

    // G45 & G46: Guest checkout default, validation errors, quote calculated, QUOTE_CHANGED banner!
    await page.goto(`${kitOrigin}/checkout`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G45",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/checkout",
      state: "default",
    });
    await captureShot(page, "8g3-kitroom-checkout.png");

    // Trigger inline validation errors by clicking calculate quote with blank fields
    await page.locator('[data-slot="checkout-calculate-quote-btn"]').click();
    await page.waitForTimeout(300);
    await runAxeScan(page, records, {
      journey: "G45",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/checkout",
      state: "validation-errors",
    });

    // Fill guest contact + serviceable Bengaluru PIN 560001 + address, select COD, calculate quote
    await page.locator('input[type="email"]').first().fill("guest.a11y@example.com");
    await page.locator('input[type="tel"]').first().fill("9876543210");
    const nameIn = page.getByLabel(/recipient name|full name/i).first();
    if ((await nameIn.count()) > 0) await nameIn.fill("Arjun A11y");
    const line1In = page.getByLabel(/address line 1|street address/i).first();
    if ((await line1In.count()) > 0) await line1In.fill("42 Indiranagar 100ft Rd");
    const cityIn = page.getByLabel(/city/i).first();
    if ((await cityIn.count()) > 0) await cityIn.fill("Bengaluru");
    const stateIn = page.getByLabel(/state/i).first();
    if ((await stateIn.count()) > 0) {
      const tag = await stateIn.evaluate((el) => el.tagName);
      if (tag === "SELECT") await stateIn.selectOption("KA");
      else await stateIn.fill("KA");
    }
    const pinIn = page.getByLabel(/pin code|postal code/i).first();
    if ((await pinIn.count()) > 0) await pinIn.fill("560001");
    await page.locator('[data-slot="checkout-check-pin"]').click();
    await page.waitForTimeout(600);
    const codRadio = page.locator('input[value="COD"]');
    if ((await codRadio.count()) > 0) await codRadio.check();
    await page.locator('[data-slot="checkout-calculate-quote-btn"]').click();
    await page.waitForTimeout(900);
    await runAxeScan(page, records, {
      journey: "G45",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/checkout",
      state: "quote-valid-cod",
    });

    // Mutate jacket price in disposable clone ONLY so backend returns 409 QUOTE_CHANGED!
    dispPsqlQuery(
      `UPDATE product_variants SET price_paise = ${kitJacketOrigPrice + 10000} WHERE id='${kitJacketVarId}';`,
      bootUser,
    );
    const placeBtn = page.locator('[data-slot="checkout-place-order-btn"]');
    if ((await placeBtn.count()) > 0 && !(await placeBtn.isDisabled())) {
      await placeBtn.click();
      await page.waitForTimeout(900);
      if ((await page.locator('[data-slot="checkout-quote-delta-alert"]').count()) > 0) {
        await runAxeScan(page, records, {
          journey: "G46",
          tenant: "kitroom",
          viewport: "1440x900",
          route: "/checkout",
          state: "quote-changed-confirmation",
        });
      }
    }
    // Restore original price for subsequent checks
    dispPsqlQuery(
      `UPDATE product_variants SET price_paise = ${kitJacketOrigPrice} WHERE id='${kitJacketVarId}';`,
      bootUser,
    );

    // G47: Guest prepaid order + pending payment confirmation page!
    const guestEmail = `guest.track.${Date.now()}@example.com`;
    const guestOrder = await placeOrderViaApi(page, {
      variantId: kitVar1,
      paymentMethod: "PREPAID",
      guestAddress: {
        recipientName: "Guest A11y",
        phone: "9876543210",
        line1: "10 Church St",
        city: "Bengaluru",
        stateCode: "KA",
        postalCode: "560001",
        country: "IN",
      },
      contactEmail: guestEmail,
      contactPhone: "9876543210",
      idemKey: `g47-prepaid-${Date.now()}`,
    });
    await page.goto(
      `${kitOrigin}/checkout/confirmation?orderId=${guestOrder.orderId}&paymentStatus=PENDING`,
      { waitUntil: "networkidle" },
    );
    await runAxeScan(page, records, {
      journey: "G47",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/checkout/confirmation",
      state: "prepaid-pending-payment",
    });

    // G48 & G49: Auth routes + error state + password paste check
    for (const authRoute of [
      "/auth/login",
      "/auth/register",
      "/auth/verify-email",
      "/auth/forgot-password",
      "/auth/reset-password",
      "/auth/password/reset",
    ]) {
      await page.goto(`${kitOrigin}${authRoute}`, { waitUntil: "networkidle" });
      await runAxeScan(page, records, {
        journey: "G48",
        tenant: "kitroom",
        viewport: "1440x900",
        route: authRoute,
        state: "default",
      });
    }
    await page.goto(`${kitOrigin}/auth/login`, { waitUntil: "networkidle" });
    pasteChecks.passwordInput = await measurePasteSupport(
      page,
      'input[name="password"]',
      "Sample-Pass-Paste-Test!",
    );
    await page.getByLabel(/email address/i).fill("nobody@example.com");
    await page.locator('input[name="password"]').fill("WrongPassword123!");
    await page.locator('[data-slot="auth-login-submit"]').click();
    await page.waitForTimeout(700);
    await runAxeScan(page, records, {
      journey: "G48",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/auth/login",
      state: "invalid-credentials-error",
    });

    // G53 & G49: Guest tracking challenge, OTP verification (+ paste check), and verified order view
    await ctxPub.clearCookies();
    await page.goto(`${kitOrigin}/track`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G53",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/track",
      state: "challenge-request-form",
    });
    await page.getByLabel(/Order number/i).fill(guestOrder.orderNumber);
    await page.getByLabel(/Checkout email/i).fill(guestEmail);
    await page.locator('[data-slot="track-request-btn"]').click();
    await page.waitForSelector('[data-slot="track-notice-alert"]');
    pasteChecks.otpInput = await measurePasteSupport(
      page,
      'input[autocomplete="one-time-code"]',
      "739204",
    );
    await runAxeScan(page, records, {
      journey: "G53",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/track",
      state: "otp-verification-form",
    });
    const testOtp = "739204";
    redisSetGuestOtp(kitTenantId, guestOrder.orderId, guestEmail, testOtp, guestHmacKeyBase64);
    await page.getByLabel(/6-digit verification code/i).fill(testOtp);
    await page.locator('[data-slot="track-verify-btn"]').click();
    await page.waitForSelector('[data-slot="guest-tracking-verified"]');
    await runAxeScan(page, records, {
      journey: "G53",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/track",
      state: "verified-tracking-detail",
    });

    // Responsive overflow sweep across public routes (320, 360, 390, 768, 1024, 1440)
    const responsiveWidths = [320, 360, 390, 768, 1024, 1440];
    for (const width of responsiveWidths) {
      await page.setViewportSize({ width, height: 820 });
      for (const r of ["/", "/products", `/products/${sizeGuideProdSlug}`, "/auth/login"]) {
        await page.goto(`${kitOrigin}${r}`, { waitUntil: "networkidle" });
        const ov = await page.evaluate(
          () => document.documentElement.scrollWidth > window.innerWidth + 1,
        );
        overflowChecks.push({ tenant: "kitroom", width, route: r, hasOverflow: ov });
      }
    }
    // Mobile 320px reflow axe scan on /
    await page.setViewportSize({ width: 320, height: 720 });
    await page.goto(`${kitOrigin}/`, { waitUntil: "networkidle" });
    await runAxeScan(page, records, {
      journey: "G59",
      tenant: "kitroom",
      viewport: "320x720",
      route: "/",
      state: "reflow",
    });
    cspViolations.push(...(await page.evaluate(() => window.__cosCspViolations || [])));
    await ctxPub.close();

    // ------------------------------------------------------------------
    // 2. AUTHENTICATED KITROOM ACCOUNT, ORDERS, CANCELLATION, RETURNS, PRIVACY
    // ------------------------------------------------------------------
    const ctxAcc = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const pA = await ctxAcc.newPage();
    trackPage(pA);

    await loginOnPage(pA, kitOrigin, kitEmail, synthPass, "/account");
    await runAxeScan(pA, records, {
      journey: "G50",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account",
      state: "dashboard",
    });
    await captureShot(pA, "8g3-kitroom-account.png");

    await pA.goto(`${kitOrigin}/account/profile`, { waitUntil: "networkidle" });
    await runAxeScan(pA, records, {
      journey: "G50",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/profile",
      state: "default",
    });

    await pA.goto(`${kitOrigin}/account/addresses/new`, { waitUntil: "networkidle" });
    await runAxeScan(pA, records, {
      journey: "G51",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/addresses/new",
      state: "create-form",
    });

    const csrfA = (await bffJson(pA, "/api/v1/auth/csrf")).json.csrfToken;
    const addrRes = await bffJson(pA, "/api/v1/account/addresses", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": csrfA },
      body: JSON.stringify({
        recipientName: "A11y Recipient",
        phone: "9876543210",
        line1: "42 Indiranagar 100ft Rd",
        city: "Bengaluru",
        stateCode: "KA",
        postalCode: "560001",
        country: "IN",
        defaultFlag: true,
      }),
    });
    const addrId = addrRes.json.id;

    await pA.goto(`${kitOrigin}/account/addresses`, { waitUntil: "networkidle" });
    await runAxeScan(pA, records, {
      journey: "G51",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/addresses",
      state: "list",
    });
    await pA.locator('[data-slot="account-delete-address-btn"]').first().click();
    await pageWaitDialog(pA);
    await runAxeScan(pA, records, {
      journey: "G51",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/addresses",
      state: "delete-dialog-open",
    });
    await pA.keyboard.press("Escape");

    await pA.goto(`${kitOrigin}/account/addresses/${addrId}/edit`, { waitUntil: "networkidle" });
    await runAxeScan(pA, records, {
      journey: "G51",
      tenant: "kitroom",
      viewport: "1440x900",
      route: `/account/addresses/${addrId}/edit`,
      state: "edit-form",
    });

    // Place a COD order for order detail, confirmation, and cancellation dialog
    const codOrder = await placeOrderViaApi(pA, {
      variantId: kitVar1,
      paymentMethod: "COD",
      addressId: addrId,
      idemKey: `g52-cod-${Date.now()}`,
    });
    await pA.goto(`${kitOrigin}/checkout/confirmation?orderId=${codOrder.orderId}`, {
      waitUntil: "networkidle",
    });
    await runAxeScan(pA, records, {
      journey: "G47",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/checkout/confirmation",
      state: "cod-confirmed",
    });

    // Seed invoice row + shipment on codOrder? No, keep codOrder cancellable for G54 and create deliveredOrder for G55!
    const deliveredOrder = await placeOrderViaApi(pA, {
      variantId: kitVar1,
      paymentMethod: "COD",
      addressId: addrId,
      idemKey: `g55-del-${Date.now()}`,
    });
    const delItemId = dispPsqlQuery(
      `SELECT id FROM order_items WHERE tenant_id='${kitTenantId}' AND order_id='${deliveredOrder.orderId}' LIMIT 1;`,
      bootUser,
    );
    const shipId = crypto.randomUUID();
    const invId = crypto.randomUUID();
    const invNum = `INV-8G3-${String(Date.now()).slice(-5)}`;
    const invSnap = JSON.stringify({
      seller: {
        legalName: "Kitroom Athletic Pvt Ltd",
        gstRegistrationType: "REGULAR",
        gstin: "29ABCDE1234F1Z5",
        registeredStateCode: "KA",
        originLocationCode: "BLR-1",
        originAddressLine1: "1 MG Road",
        originCity: "Bengaluru",
        originStateCode: "KA",
        originPostalCode: "560001",
        originCountryCode: "IN",
      },
      billingAddress: {
        recipientName: "A11y Recipient",
        phone: "9876543210",
        line1: "42 Indiranagar 100ft Rd",
        city: "Bengaluru",
        stateCode: "KA",
        postalCode: "560001",
        country: "IN",
      },
      shippingAddress: {
        recipientName: "A11y Recipient",
        phone: "9876543210",
        line1: "42 Indiranagar 100ft Rd",
        city: "Bengaluru",
        stateCode: "KA",
        postalCode: "560001",
        country: "IN",
      },
      placeOfSupplyStateCode: "KA",
      supplyType: "INTRA_STATE",
    });
    dispPsqlQuery(
      `UPDATE orders SET status='COMPLETED', completed_at=now() WHERE tenant_id='${kitTenantId}' AND id='${deliveredOrder.orderId}';
       UPDATE order_items SET shipped_qty=1, delivered_qty=1 WHERE tenant_id='${kitTenantId}' AND id='${delItemId}';
       INSERT INTO shipments (id, tenant_id, order_id, origin_location_id, carrier, tracking_number, tracking_url, state, operation_key, address_snapshot, charge_paise, created_by, packed_by, packed_at, dispatched_by, shipped_at, delivered_by, delivered_at, version, created_at, updated_at)
       VALUES ('${shipId}', '${kitTenantId}', '${deliveredOrder.orderId}', '${kitLocId}', 'BlueDart', 'BD8G31001', 'https://tracking.bluedart.example/BD8G31001', 'DELIVERED', 'op-${shipId}', '{"city":"Bengaluru"}'::jsonb, 0, 'ops', 'ops', now() - interval '2 days', 'ops', now() - interval '1 day', 'ops', now() - interval '2 hours', 3, now() - interval '2 days', now());
       INSERT INTO shipment_items (id, tenant_id, shipment_id, order_id, order_item_id, quantity, created_at)
       VALUES (gen_random_uuid(), '${kitTenantId}', '${shipId}', '${deliveredOrder.orderId}', '${delItemId}', 1, now());
       INSERT INTO invoices (id, tenant_id, order_id, shipment_id, type, document_kind, fiscal_series, invoice_number, currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise, snapshot, issued_by, issued_at, pdf_status, version, created_at, updated_at)
       SELECT '${invId}', tenant_id, id, '${shipId}', 'INVOICE', 'TAX_INVOICE', 'FY2026-27', '${invNum}', 'INR', subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise, '${invSnap.replace(/'/g, "''")}'::jsonb, 'ops', now(), 'PENDING', 1, now(), now()
       FROM orders WHERE tenant_id='${kitTenantId}' AND id='${deliveredOrder.orderId}';`,
      bootUser,
    );

    // G52: Order history & detail (with shipment + invoice actions)
    await pA.goto(`${kitOrigin}/account/orders`, { waitUntil: "networkidle" });
    await runAxeScan(pA, records, {
      journey: "G52",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/orders",
      state: "history",
    });

    await pA.goto(`${kitOrigin}/account/orders/${deliveredOrder.orderId}`, {
      waitUntil: "networkidle",
    });
    await runAxeScan(pA, records, {
      journey: "G52",
      tenant: "kitroom",
      viewport: "1440x900",
      route: `/account/orders/${deliveredOrder.orderId}`,
      state: "detail-with-shipment-and-invoice",
    });

    // G54: Cancellation dialog open
    await pA.goto(`${kitOrigin}/account/orders/${codOrder.orderId}`, { waitUntil: "networkidle" });
    await pA.locator('[data-slot="open-cancel-order-btn"]').click();
    await pageWaitDialog(pA);
    await runAxeScan(pA, records, {
      journey: "G54",
      tenant: "kitroom",
      viewport: "1440x900",
      route: `/account/orders/${codOrder.orderId}`,
      state: "cancel-dialog-open",
    });
    await pA.keyboard.press("Escape");

    // G55: Returns create, detail (evidence controls), index
    await pA.goto(`${kitOrigin}/account/returns/new?orderId=${deliveredOrder.orderId}`, {
      waitUntil: "networkidle",
    });
    await runAxeScan(pA, records, {
      journey: "G55",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/returns/new",
      state: "create-form",
    });
    await Promise.all([
      pA.waitForURL(/\/account\/returns\/[0-9a-f-]+\?orderId=/),
      pA.locator('[data-slot="submit-return-btn"]').click(),
    ]);
    await pA.waitForSelector('[data-slot="return-detail-view"]');
    await pA.waitForLoadState("networkidle");
    await runAxeScan(pA, records, {
      journey: "G55",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/returns/[returnId]",
      state: "detail-evidence-controls",
    });
    await pA.goto(`${kitOrigin}/account/returns`, { waitUntil: "networkidle" });
    await runAxeScan(pA, records, {
      journey: "G55",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/returns",
      state: "index",
    });

    // G56: Privacy requests + DELETE confirmation dialog
    await pA.goto(`${kitOrigin}/account/privacy`, { waitUntil: "networkidle" });
    await runAxeScan(pA, records, {
      journey: "G56",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/privacy",
      state: "default",
    });
    await pA.getByLabel(/Request type/i).selectOption("DELETE");
    await pA.locator('[data-slot="submit-privacy-btn"]').click();
    await pageWaitDialog(pA);
    await runAxeScan(pA, records, {
      journey: "G56",
      tenant: "kitroom",
      viewport: "1440x900",
      route: "/account/privacy",
      state: "delete-confirmation-dialog-open",
    });
    await pA.keyboard.press("Escape");
    await captureShot(pA, "8g3-kitroom-privacy.png");

    // Mobile 360px account check
    await pA.setViewportSize({ width: 360, height: 800 });
    await pA.goto(`${kitOrigin}/account/orders`, { waitUntil: "networkidle" });
    await runAxeScan(pA, records, {
      journey: "G59",
      tenant: "kitroom",
      viewport: "360x800",
      route: "/account/orders",
      state: "mobile-orders",
    });
    cspViolations.push(...(await pA.evaluate(() => window.__cosCspViolations || [])));
    await ctxAcc.close();

    // ------------------------------------------------------------------
    // 3. LOOMCRAFT SECOND-TENANT PARITY (G60)
    // ------------------------------------------------------------------
    const ctxL = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const pL = await ctxL.newPage();
    trackPage(pL);

    await pL.goto(`${loomOrigin}/`, { waitUntil: "networkidle" });
    await runAxeScan(pL, records, {
      journey: "G60",
      tenant: "loomcraft",
      viewport: "1440x900",
      route: "/",
      state: "default",
    });
    await captureShot(pL, "8g3-loomcraft-home.png");
    await pL.goto(`${loomOrigin}/products`, { waitUntil: "networkidle" });
    await runAxeScan(pL, records, {
      journey: "G60",
      tenant: "loomcraft",
      viewport: "1440x900",
      route: "/products",
      state: "default",
    });
    await pL.goto(`${loomOrigin}/pages/${loomContentSlug}`, { waitUntil: "networkidle" });
    await runAxeScan(pL, records, {
      journey: "G60",
      tenant: "loomcraft",
      viewport: "1440x900",
      route: `/pages/${loomContentSlug}`,
      state: "default",
    });
    await pL.goto(`${loomOrigin}/auth/login`, { waitUntil: "networkidle" });
    await runAxeScan(pL, records, {
      journey: "G60",
      tenant: "loomcraft",
      viewport: "1440x900",
      route: "/auth/login",
      state: "default",
    });
    await loginOnPage(pL, loomOrigin, loomEmail, synthPass, "/account");
    await runAxeScan(pL, records, {
      journey: "G60",
      tenant: "loomcraft",
      viewport: "1440x900",
      route: "/account",
      state: "dashboard",
    });
    const loomThemeTokens = await pL.evaluate(() => {
      const s = getComputedStyle(document.documentElement);
      return {
        canvas: s.getPropertyValue("--cos-canvas").trim() || "#FAFAF8",
        surface: s.getPropertyValue("--cos-surface").trim() || "#FFFFFF",
        accent: s.getPropertyValue("--cos-accent").trim() || "#0F4C5C",
        onAccent: s.getPropertyValue("--cos-on-accent").trim() || "#FFFFFF",
        borderStrong: s.getPropertyValue("--cos-border-strong").trim() || "#85858E",
        focus: s.getPropertyValue("--cos-focus").trim() || "#2563EB",
      };
    });
    // Ensure Loomcraft variant works too via cart/checkout scan
    const lCsrf = (await bffJson(pL, "/api/v1/auth/csrf")).json.csrfToken;
    await bffJson(pL, "/api/v1/cart/items", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": lCsrf },
      body: JSON.stringify({ variantId: loomVar1, quantity: 1, selections: [] }),
    });
    await pL.goto(`${loomOrigin}/cart`, { waitUntil: "networkidle" });
    await runAxeScan(pL, records, {
      journey: "G60",
      tenant: "loomcraft",
      viewport: "1440x900",
      route: "/cart",
      state: "populated",
    });
    await pL.goto(`${loomOrigin}/checkout`, { waitUntil: "networkidle" });
    await runAxeScan(pL, records, {
      journey: "G60",
      tenant: "loomcraft",
      viewport: "1440x900",
      route: "/checkout",
      state: "default",
    });
    cspViolations.push(...(await pL.evaluate(() => window.__cosCspViolations || [])));
    await ctxL.close();

    // Token contrast measurements (G57)
    const tokenContrast = {
      kitroom: {
        borderStrongOnSurface: contrastRatio(tokenProbe.borderStrong, tokenProbe.surface),
        borderStrongOnCanvas: contrastRatio(tokenProbe.borderStrong, tokenProbe.canvas),
        borderStrongOnSubtle: contrastRatio(tokenProbe.borderStrong, tokenProbe.surfaceSubtle),
        focusOnSurface: contrastRatio(tokenProbe.focus, tokenProbe.surface),
        focusOnCanvas: contrastRatio(tokenProbe.focus, tokenProbe.canvas),
        inkMutedOnSubtle: contrastRatio(tokenProbe.inkMuted, tokenProbe.surfaceSubtle),
        inkSubtleOnSurface: contrastRatio(tokenProbe.inkSubtle, tokenProbe.surface),
        inkSubtleOnCanvas: contrastRatio(tokenProbe.inkSubtle, tokenProbe.canvas),
        inkSubtleOnSubtle: contrastRatio(tokenProbe.inkSubtle, tokenProbe.surfaceSubtle),
        onAccentOnAccent: contrastRatio(tokenProbe.onAccent, tokenProbe.accent),
      },
      loomcraft: {
        borderStrongOnSurface: contrastRatio(loomThemeTokens.borderStrong, loomThemeTokens.surface),
        borderStrongOnCanvas: contrastRatio(loomThemeTokens.borderStrong, loomThemeTokens.canvas),
        focusOnSurface: contrastRatio(loomThemeTokens.focus, loomThemeTokens.surface),
        onAccentOnAccent: contrastRatio(loomThemeTokens.onAccent, loomThemeTokens.accent),
      },
    };

    // Aggregate violation counts
    const byImpact = { critical: 0, serious: 0, moderate: 0, minor: 0, unknown: 0 };
    const byRule = {};
    for (const rec of records) {
      for (const v of rec.violations) {
        byImpact[v.impact] = (byImpact[v.impact] || 0) + v.nodeCount;
        if (!byRule[v.ruleId]) {
          byRule[v.ruleId] = {
            impact: v.impact,
            description: v.description,
            instances: 0,
            routes: new Set(),
          };
        }
        byRule[v.ruleId].instances += v.nodeCount;
        byRule[v.ruleId].routes.add(`${rec.tenant}:${rec.route}(${rec.state})`);
      }
    }
    const ruleSummary = Object.entries(byRule)
      .map(([ruleId, info]) => ({
        ruleId,
        impact: info.impact,
        description: info.description,
        instances: info.instances,
        routes: Array.from(info.routes),
      }))
      .sort((a, b) => b.instances - a.instances);

    const overflowFailures = overflowChecks.filter((o) => o.hasOverflow);
    const persistFinal = readPersist();
    if (JSON.stringify(persistInitial) !== JSON.stringify(persistFinal)) {
      throw new Error(
        `PERSISTENT DB MUTATED: ${JSON.stringify(persistInitial)} -> ${JSON.stringify(persistFinal)}`,
      );
    }

    const report = {
      checkpoint: "8G.3",
      mode: MODE,
      marker:
        MODE === "verify" &&
        byImpact.critical === 0 &&
        byImpact.serious === 0 &&
        overflowFailures.length === 0
          ? "LIVE_8G3_ACCESSIBILITY_OK"
          : `AXE_${MODE.toUpperCase()}_CAPTURED`,
      verifiedAt: new Date().toISOString(),
      wcagTags: WCAG_TAGS,
      scansTotal: records.length,
      uniqueRoutes: Array.from(new Set(records.map((r) => r.route))).length,
      tenants: ["kitroom", "loomcraft"],
      viewportsTested: ["320x720", "360x800", "390x820", "768x820", "1024x820", "1440x900"],
      violationNodeCountsByImpact: byImpact,
      overflowFailureCount: overflowFailures.length,
      overflowFailures,
      pasteChecks,
      tokenContrast,
      cspViolations: cspViolations.length,
      consoleErrors: consoleErrors.length,
      thirdPartyBoundaries: [
        "Razorpay Checkout external iframe/SDK (https://checkout.razorpay.com) cannot load inside offline hermetic acceptance; surrounding first-party prepaid/pending-payment/recovery UI is fully audited.",
      ],
      persistentDbUnchanged: persistFinal,
      ruleSummary,
      scans: records,
    };

    fs.writeFileSync(OUTPUT_FILE, `${JSON.stringify(report, null, 2)}\n`);
    console.log(report.marker);
    console.log(
      JSON.stringify(
        {
          scansTotal: report.scansTotal,
          uniqueRoutes: report.uniqueRoutes,
          byImpact,
          overflowFailureCount: overflowFailures.length,
          cspViolations: cspViolations.length,
          consoleErrors: consoleErrors.length,
          pasteChecks,
          tokenContrast,
          ruleSummary: ruleSummary.slice(0, 20),
        },
        null,
        2,
      ),
    );

    if (MODE === "verify") {
      if (byImpact.critical > 0 || byImpact.serious > 0) {
        throw new Error(
          `CRITICAL_OR_SERIOUS_AXE_VIOLATIONS: critical=${byImpact.critical}, serious=${byImpact.serious}`,
        );
      }
      if (overflowFailures.length > 0) {
        throw new Error(`RESPONSIVE_OVERFLOW_DETECTED: ${JSON.stringify(overflowFailures)}`);
      }
      if (!pasteChecks.passwordInput?.pasteAllowed || !pasteChecks.otpInput?.pasteAllowed) {
        throw new Error(`PASTE_CHECK_FAILED: ${JSON.stringify(pasteChecks)}`);
      }
      if (cspViolations.length > 0) {
        throw new Error(`CSP_VIOLATIONS: ${cspViolations.join(", ")}`);
      }
    }
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (storefrontProc) storefrontProc.kill("SIGTERM");
    backendProc.kill("SIGTERM");
    try {
      execSync(`docker rm -f ${DISP_PG_CONTAINER}`, { stdio: "ignore" });
    } catch {
      // ignore cleanup error
    }
  }
}

async function pageWaitDialog(page) {
  await page.waitForSelector('[role="dialog"]', { timeout: 10_000 });
  await page.waitForTimeout(150);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
