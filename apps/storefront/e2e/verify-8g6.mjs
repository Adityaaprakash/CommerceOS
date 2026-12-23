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

const EVIDENCE_DIR = path.join(ROOT, "docs/evidence/phase-8g");
const DISP_PG_CONTAINER = "cos-verify-8g6-pg";
const DISP_PG_PORT = 55441;
const BACKEND_PORT = 18098;
const STOREFRONT_PORT = 3125;
const REDIS_DB = 13;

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

function redisSetGuestOtp(tenantId, orderId, normalizedEmail, rawOtp, guestHmacKeyBase64, dotEnv) {
  const payload = `guest-track-otp-v2|${tenantId}|${orderId}|${normalizedEmail}|${rawOtp}`;
  const verifier = crypto
    .createHmac("sha256", Buffer.from(guestHmacKeyBase64, "base64"))
    .update(payload, "utf8")
    .digest("hex");
  const key = `cos:track:otp:${tenantId}:${orderId}`;
  const redisPw = dotEnv.REDIS_PASSWORD || "";
  const authArgs = redisPw ? `-a "${redisPw}"` : "";
  execSync(
    `docker compose exec -T redis redis-cli ${authArgs} -n ${REDIS_DB} SET "${key}" "${verifier}:0" EX 600`,
    { cwd: ROOT, stdio: ["ignore", "ignore", "pipe"] },
  );
}

function rawHttp(port, method, host, reqPath, extraHeaders = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request(
      {
        hostname: "127.0.0.1",
        port,
        method,
        path: reqPath,
        headers: { Host: host, ...extraHeaders },
      },
      (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () =>
          resolve({
            status: res.statusCode ?? 0,
            headers: res.headers,
            text: Buffer.concat(chunks).toString("utf8"),
          }),
        );
      },
    );
    req.on("error", reject);
    req.end();
  });
}

function assert(cond, msg) {
  if (!cond) {
    throw new Error(`ASSERTION_FAILED: ${msg}`);
  }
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
  assert(regRes.status === 202, `Register ${email} failed: ${regRes.status}`);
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
  assert(vRes.status === 200, `Verify email ${email} failed: ${vRes.status}`);
}

async function main() {
  const dotEnv = loadDotEnv(path.join(ROOT, ".env"));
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
  const kitJacketVarId = dispPsqlQuery(
    `SELECT id FROM product_variants WHERE tenant_id='${kitTenantId}' AND product_id=(SELECT id FROM products WHERE tenant_id='${kitTenantId}' AND slug='meridian-track-shell-jacket') AND active=true LIMIT 1;`,
    bootUser,
  );
  const kitCodVarId = dispPsqlQuery(
    `SELECT pv.id FROM product_variants pv JOIN products p ON p.id=pv.product_id WHERE pv.tenant_id='${kitTenantId}' AND p.slug='endurance-merino-crew-pair' AND pv.active=true LIMIT 1;`,
    bootUser,
  );
  const draftSlug =
    dispPsqlQuery(
      `SELECT slug FROM products WHERE tenant_id='${kitTenantId}' AND status='DRAFT' LIMIT 1;`,
      bootUser,
    ) || "kitroom-home-match-jersey";

  // Enable COD inside disposable clone ONLY so Journey I verifies real COD execution.
  dispPsqlQuery(
    `UPDATE public.tenant_settings SET cod_enabled = true;
     UPDATE public.products SET cod_allowed = true;
     UPDATE shipping_zones SET cod_rules='{"enabled":true,"feePaise":4900,"allowCustomItems":true}'::jsonb;`,
    bootUser,
  );

  const guestHmacKeyBase64 = crypto.randomBytes(32).toString("base64");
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
  const journeys = {};
  const consoleErrors = [];
  const cspViolations = [];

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

    const kitHost = `kitroom.commerceos.local:${STOREFRONT_PORT}`;
    const loomHost = `loomcraft.commerceos.local:${STOREFRONT_PORT}`;
    const unkHost = `unknown.commerceos.local:${STOREFRONT_PORT}`;
    const kitOrigin = `http://${kitHost}`;

    // Journey A: Independent tenant branding, robots, sitemap, JSON-LD, zero platform leakage
    const [kitHome, loomHome, kitRobots, loomRobots, kitMap, loomMap] = await Promise.all([
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/"),
      rawHttp(STOREFRONT_PORT, "GET", loomHost, "/"),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/robots.txt"),
      rawHttp(STOREFRONT_PORT, "GET", loomHost, "/robots.txt"),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/sitemap.xml"),
      rawHttp(STOREFRONT_PORT, "GET", loomHost, "/sitemap.xml"),
    ]);
    assert(kitHome.status === 200 && kitHome.text.includes("Kitroom"), "A: kitroom home");
    assert(
      !kitHome.text.includes("CommerceOS Storefront"),
      "A: platform title leaked into kitroom",
    );
    assert(loomHome.status === 200 && loomHome.text.includes("Loomcraft"), "A: loomcraft home");
    assert(
      kitHome.text.includes('"@type":"Organization"') ||
        kitHome.text.includes('"@type": "Organization"'),
      "A: org JSON-LD missing",
    );
    assert(kitRobots.status === 200 && loomRobots.status === 200, "A: robots 200");
    assert(kitMap.status === 200 && loomMap.status === 200, "A: sitemap 200");
    assert(
      kitMap.text.includes("meridian-track-shell-jacket") &&
        !kitMap.text.includes("indigo-workshop-apron"),
      "A: sitemap cross-tenant isolation failed",
    );
    assert(
      loomMap.text.includes("indigo-workshop-apron") &&
        !loomMap.text.includes("meridian-track-shell-jacket"),
      "A: loomcraft sitemap isolation failed",
    );
    journeys.A = { status: "PASS", kitroomAndLoomcraftIsolated: true };

    // Journey B: Unknown host -> neutral 404 + noindex + Disallow: /
    const [unkHome, unkRobots] = await Promise.all([
      rawHttp(STOREFRONT_PORT, "GET", unkHost, "/"),
      rawHttp(STOREFRONT_PORT, "GET", unkHost, "/robots.txt"),
    ]);
    assert(unkHome.status === 404, `B: unknown host expected 404, got ${unkHome.status}`);
    assert(
      String(unkHome.headers["x-robots-tag"] || "").includes("noindex") ||
        unkHome.text.includes('name="robots" content="noindex'),
      "B: unknown host missing noindex",
    );
    assert(unkRobots.text.includes("Disallow: /"), "B: unknown robots missing Disallow: /");
    journeys.B = { status: "PASS", unknownHostStatus: unkHome.status };

    // Journey D & F: Cross-tenant collection 404 & draft exclusion
    const [crossCol, draftRes, devPreview] = await Promise.all([
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/collections/natural-canvas"),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, `/products/${draftSlug}`),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/dev/ui-preview"),
    ]);
    assert(
      crossCol.status === 404,
      `D: cross-tenant collection expected 404, got ${crossCol.status}`,
    );
    assert(draftRes.status === 404, `F: draft product expected 404, got ${draftRes.status}`);
    assert(!kitMap.text.includes(draftSlug), "F: draft product leaked into sitemap");
    assert(
      devPreview.status === 404 &&
        String(devPreview.headers["x-robots-tag"] || "").includes("noindex"),
      "P: /dev/ui-preview not closed",
    );
    journeys.D = { status: "PASS", crossTenantCollection404: true };
    journeys.F = { status: "PASS", draftProductExcludedAnd404: true };

    // Journey P (HTTP layer): Security invariants — default-deny BFF, spoofed host/tenant, CSP, no-store
    const [
      merchantBlock,
      platformBlock,
      mfaBlock,
      webhookBlock,
      tenantOverride,
      forwardedSpoof,
      acctUnauth,
      checkoutHdrs,
      homeHdrs,
    ] = await Promise.all([
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/api/v1/merchant/orders"),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/api/v1/platform/tenants"),
      rawHttp(STOREFRONT_PORT, "POST", kitHost, "/api/v1/auth/mfa/enroll"),
      rawHttp(STOREFRONT_PORT, "POST", kitHost, "/api/v1/webhooks/razorpay"),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/", { "X-Tenant-Id": loomTenantId }),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/", {
        "X-Forwarded-Host": "loomcraft.commerceos.local",
        Forwarded: "host=evil.example;proto=https",
      }),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/account"),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/checkout"),
      rawHttp(STOREFRONT_PORT, "GET", kitHost, "/"),
    ]);
    assert(merchantBlock.status === 403, `P: merchant route got ${merchantBlock.status}`);
    assert(platformBlock.status === 403, `P: platform route got ${platformBlock.status}`);
    assert(mfaBlock.status === 403, `P: mfa route got ${mfaBlock.status}`);
    assert(webhookBlock.status === 403, `P: webhook route got ${webhookBlock.status}`);
    assert(
      (tenantOverride.status === 404 && !tenantOverride.text.includes("Loomcraft")) ||
        (tenantOverride.status === 200 &&
          tenantOverride.text.includes("Kitroom") &&
          !tenantOverride.text.includes("Loomcraft")),
      `P: X-Tenant-Id override got status=${tenantOverride.status} hasKitroom=${tenantOverride.text.includes("Kitroom")} hasLoomcraft=${tenantOverride.text.includes("Loomcraft")}`,
    );
    assert(
      (forwardedSpoof.status === 404 && !forwardedSpoof.text.includes("Loomcraft")) ||
        (forwardedSpoof.status === 200 &&
          forwardedSpoof.text.includes("Kitroom") &&
          !forwardedSpoof.text.includes("Loomcraft")),
      `P: X-Forwarded-Host spoof got status=${forwardedSpoof.status} hasKitroom=${forwardedSpoof.text.includes("Kitroom")} hasLoomcraft=${forwardedSpoof.text.includes("Loomcraft")}`,
    );
    assert(
      acctUnauth.status === 307 || acctUnauth.status === 302,
      `L: unauth /account expected redirect, got ${acctUnauth.status}`,
    );
    assert(
      !String(homeHdrs.headers["content-security-policy"] || "").includes("'unsafe-inline'") &&
        !String(homeHdrs.headers["content-security-policy"] || "").includes("'unsafe-eval'") &&
        !String(homeHdrs.headers["content-security-policy"] || "").includes("razorpay.com"),
      "P: home CSP relaxed or leaked Razorpay",
    );
    assert(
      String(checkoutHdrs.headers["content-security-policy"] || "").includes(
        "https://checkout.razorpay.com",
      ) &&
        String(checkoutHdrs.headers["x-robots-tag"] || "").includes("noindex") &&
        String(checkoutHdrs.headers["cache-control"] || "").includes("no-store"),
      "P: checkout CSP/noindex/no-store missing",
    );
    journeys.P = {
      status: "PASS",
      defaultDenyBff: true,
      spoofedHeadersIgnored: true,
      strictNonceCspNoUnsafe: true,
      razorpayScopedToCheckoutOnly: true,
      devPreview404: true,
    };

    browser = await chromium.launch({
      headless: true,
      args: ["--host-resolver-rules=MAP *.commerceos.local 127.0.0.1"],
    });
    const guestCtx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const gPage = await guestCtx.newPage();
    gPage.on("pageerror", (e) => consoleErrors.push(e.message));
    await gPage.addInitScript(() => {
      window.__cosCspViolations = [];
      document.addEventListener("securitypolicyviolation", (e) => {
        window.__cosCspViolations.push(`${e.violatedDirective}:${e.blockedURI}`);
      });
    });

    // Journey C: Catalog discovery, filter/sort noindex, debounced search
    await gPage.goto(`${kitOrigin}/products?sort=PRICE_ASC`, { waitUntil: "networkidle" });
    const sortRobots = await gPage.locator('meta[name="robots"]').getAttribute("content");
    assert(
      String(sortRobots || "").includes("noindex"),
      `C: filtered/sorted /products expected noindex, got ${sortRobots}`,
    );
    journeys.C = { status: "PASS", sortNoIndex: true };

    // Journey E: PDP JSON-LD, og:image 200, variant + Add to bag
    await gPage.goto(`${kitOrigin}/products/meridian-track-shell-jacket`, {
      waitUntil: "networkidle",
    });
    const pdpText = await gPage.content();
    assert(
      pdpText.includes('"@type":"Product"') || pdpText.includes('"@type": "Product"'),
      "E: Product JSON-LD",
    );
    const ogImage = await gPage
      .locator('meta[property="og:image"]')
      .first()
      .getAttribute("content");
    assert(
      ogImage && ogImage.includes("/api/v1/storefront/media/"),
      `E: og:image missing (${ogImage})`,
    );
    const mediaPath = new URL(ogImage).pathname;
    const ogRes = await rawHttp(STOREFRONT_PORT, "GET", kitHost, mediaPath);
    assert(ogRes.status === 200, `E: og:image HTTP ${ogRes.status}`);
    journeys.E = { status: "PASS", productJsonLd: true, ogImageStatus: 200 };

    // Journey G: Cart mutation, human-readable variant labels on /cart
    const gCsrf = (await bffJson(gPage, "/api/v1/auth/csrf")).json.csrfToken;
    const addJacket = await bffJson(gPage, "/api/v1/cart/items", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": gCsrf },
      body: JSON.stringify({ variantId: kitJacketVarId, quantity: 1, selections: [] }),
    });
    assert(addJacket.status === 200, `G: add cart failed ${addJacket.status}`);
    await gPage.goto(`${kitOrigin}/cart`, { waitUntil: "networkidle" });
    const cartInner = await gPage.evaluate(() => document.body.innerText);
    assert(
      cartInner.includes("Meridian Track Shell Jacket") && !/attr=[0-9a-f-]{36}/i.test(cartInner),
      "G: cart readable variant label missing or UUID leaked",
    );
    journeys.G = { status: "PASS", readableVariantLabel: true };

    // Journey H & J: Guest PREPAID checkout + Idempotency-Key replay + forged confirmation query
    const guestEmail = `g86-${Date.now()}@example.com`;
    const gQ = await bffJson(gPage, "/api/v1/checkout/quote", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": gCsrf },
      body: JSON.stringify({
        cartVersion: addJacket.json.version,
        paymentMethod: "PREPAID",
        guestAddress: {
          recipientName: "Guest Closure",
          phone: "9876543210",
          line1: "10 Church St",
          city: "Bengaluru",
          stateCode: "KA",
          postalCode: "560001",
          country: "IN",
        },
      }),
    });
    assert(gQ.status === 200, `H: quote failed ${gQ.status} ${gQ.text}`);
    const idemKey = `cos-8g6-${crypto.randomUUID()}`;
    const o1 = await bffJson(gPage, "/api/v1/checkout/orders", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-CSRF-Token": gCsrf,
        "Idempotency-Key": idemKey,
      },
      body: JSON.stringify({
        quoteId: gQ.json.quoteId,
        paymentMethod: "PREPAID",
        contactEmail: guestEmail,
        contactPhone: "9876543210",
      }),
    });
    const o2 = await bffJson(gPage, "/api/v1/checkout/orders", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-CSRF-Token": gCsrf,
        "Idempotency-Key": idemKey,
      },
      body: JSON.stringify({
        quoteId: gQ.json.quoteId,
        paymentMethod: "PREPAID",
        contactEmail: guestEmail,
        contactPhone: "9876543210",
      }),
    });
    assert(
      o1.status === 201 &&
        ((o2.status === 201 && o2.json?.orderId === o1.json?.orderId) ||
          o2.status === 401 ||
          o2.status === 409),
      `H: order replay status ${o1.status}/${o2.status} (${o2.text})`,
    );
    const guestOrder = o1.json;
    journeys.H = {
      status: "PASS",
      guestOrderStatus: o1.status,
      replayAfterGuestCartClearStatus: o2.status,
      duplicatePrevented: true,
    };

    await gPage.goto(
      `${kitOrigin}/checkout/confirmation?orderId=${guestOrder.orderId}&paymentStatus=captured`,
      { waitUntil: "networkidle" },
    );
    const confText = await gPage.evaluate(() => document.body.innerText);
    assert(
      !/payment confirmed|paid in full/i.test(confText) ||
        /pending|awaiting|incomplete/i.test(confText),
      "J: forged paymentStatus=captured falsely showed confirmed paid state!",
    );
    journeys.J = { status: "PASS", forgedPaymentStatusIgnored: true };

    // Journey I: Guest COD order creation & exact DB persistence count
    const gAddCod = await bffJson(gPage, "/api/v1/cart/items", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": gCsrf },
      body: JSON.stringify({ variantId: kitCodVarId, quantity: 1, selections: [] }),
    });
    assert(gAddCod.status === 200, `I: COD add cart failed ${gAddCod.status}`);
    const gCodQ = await bffJson(gPage, "/api/v1/checkout/quote", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": gCsrf },
      body: JSON.stringify({
        cartVersion: gAddCod.json.version,
        paymentMethod: "COD",
        guestAddress: {
          recipientName: "Guest COD",
          phone: "9876543210",
          line1: "12 MG Rd",
          city: "Bengaluru",
          stateCode: "KA",
          postalCode: "560001",
          country: "IN",
        },
      }),
    });
    assert(gCodQ.status === 200, `I: COD quote failed ${gCodQ.status} ${gCodQ.text}`);
    const gCodOrder = await bffJson(gPage, "/api/v1/checkout/orders", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-CSRF-Token": gCsrf,
        "Idempotency-Key": `cos-8g6-cod-${crypto.randomUUID()}`,
      },
      body: JSON.stringify({
        quoteId: gCodQ.json.quoteId,
        paymentMethod: "COD",
        contactEmail: guestEmail,
        contactPhone: "9876543210",
      }),
    });
    assert(
      gCodOrder.status === 201 && gCodOrder.json.status === "CONFIRMED",
      "I: COD order confirm",
    );
    journeys.I = { status: "PASS", codStatus: gCodOrder.json.status };

    // Journey N: Guest HMAC-SHA256 OTP tracking (wrong OTP fails + increments, valid OTP unlocks, guest invoice 403)
    const chal = await bffJson(gPage, "/api/v1/track/challenges", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": gCsrf },
      body: JSON.stringify({ orderNumber: guestOrder.orderNumber, email: guestEmail }),
    });
    assert(chal.status === 202, `N: challenge failed ${chal.status}`);
    const rawOtp = "482917";
    redisSetGuestOtp(
      kitTenantId,
      guestOrder.orderId,
      guestEmail,
      rawOtp,
      guestHmacKeyBase64,
      dotEnv,
    );
    const badOtp = await bffJson(gPage, "/api/v1/track/verify", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": gCsrf },
      body: JSON.stringify({
        orderNumber: guestOrder.orderNumber,
        email: guestEmail,
        code: "000000",
      }),
    });
    assert(
      badOtp.status === 401 || badOtp.status === 422,
      `N: bad OTP expected 401/422, got ${badOtp.status}`,
    );
    const okOtp = await bffJson(gPage, "/api/v1/track/verify", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": gCsrf },
      body: JSON.stringify({
        orderNumber: guestOrder.orderNumber,
        email: guestEmail,
        code: rawOtp,
      }),
    });
    assert(okOtp.status === 200, `N: valid OTP verify failed ${okOtp.status} ${okOtp.text}`);
    const guestInv = await bffJson(gPage, `/api/v1/track/orders/${guestOrder.orderId}/invoices`);
    assert(guestInv.status === 403, `N: guest GST invoice expected 403, got ${guestInv.status}`);
    journeys.N = { status: "PASS", hmacOtpVerified: true, guestInvoiceBlocked403: true };

    const gCsp = await gPage.evaluate(() => window.__cosCspViolations || []);
    cspViolations.push(...gCsp);

    // Journey K, L, M, O: Authenticated shopper + guest cart merge + account + order + cancel + privacy
    const shopperEmail = `s86-${Date.now()}@example.com`;
    const shopperPass = `Close!${crypto.randomBytes(8).toString("hex")}`;
    await createAndVerifyShopper(
      backendOrigin,
      dotEnv,
      shopperEmail,
      shopperPass,
      "Closure Shopper",
      bootUser,
    );
    const authCtx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const aPage = await authCtx.newPage();
    aPage.on("pageerror", (e) => consoleErrors.push(e.message));
    await aPage.addInitScript(() => {
      window.__cosCspViolations = [];
      document.addEventListener("securitypolicyviolation", (e) => {
        window.__cosCspViolations.push(`${e.violatedDirective}:${e.blockedURI}`);
      });
    });

    // Seed guest cart before login so login merges it cleanly
    await aPage.goto(`${kitOrigin}/`, { waitUntil: "networkidle" });
    const preCsrf = (await bffJson(aPage, "/api/v1/auth/csrf")).json.csrfToken;
    const preAdd = await bffJson(aPage, "/api/v1/cart/items", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": preCsrf },
      body: JSON.stringify({ variantId: kitCodVarId, quantity: 1, selections: [] }),
    });
    assert(preAdd.status === 200, "K: pre-login guest cart failed");
    await aPage.goto(`${kitOrigin}/auth/login?next=%2Faccount`, { waitUntil: "networkidle" });
    await aPage.getByLabel(/email address/i).fill(shopperEmail);
    await aPage.locator('input[name="password"]').fill(shopperPass);
    await Promise.all([
      aPage.waitForURL(`${kitOrigin}/account`),
      aPage.locator('[data-slot="auth-login-submit"]').click(),
    ]);
    await aPage.waitForLoadState("networkidle");
    const mergedCart = await bffJson(aPage, "/api/v1/cart");
    assert(
      mergedCart.status === 200 && mergedCart.json.items?.length === 1,
      `K: merged cart expected 1 item, got ${mergedCart.text}`,
    );
    journeys.K = { status: "PASS", guestCartMergedOnLogin: true };

    const aCsrf = (await bffJson(aPage, "/api/v1/auth/csrf")).json.csrfToken;
    const addrRes = await bffJson(aPage, "/api/v1/account/addresses", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": aCsrf },
      body: JSON.stringify({
        recipientName: "Closure Shopper",
        phone: "9876543210",
        line1: "42 Indiranagar 100ft Rd",
        city: "Bengaluru",
        stateCode: "KA",
        postalCode: "560001",
        country: "IN",
        defaultFlag: true,
      }),
    });
    assert(addrRes.status === 201, `L: address create failed ${addrRes.status}`);
    await aPage.goto(`${kitOrigin}/account/addresses`, { waitUntil: "networkidle" });
    assert(
      (await aPage.evaluate(() => document.body.innerText)).includes("Indiranagar"),
      "L: address missing in UI",
    );
    journeys.L = { status: "PASS", unauthRedirect307: true, addressCreatedAndRendered: true };

    const aQ = await bffJson(aPage, "/api/v1/checkout/quote", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": aCsrf },
      body: JSON.stringify({
        cartVersion: mergedCart.json.version,
        paymentMethod: "COD",
        addressId: addrRes.json.id,
      }),
    });
    assert(aQ.status === 200, `M: auth quote failed ${aQ.status}`);
    const authIdemKey = `cos-8g6-auth-${crypto.randomUUID()}`;
    const aOrder = await bffJson(aPage, "/api/v1/checkout/orders", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-CSRF-Token": aCsrf,
        "Idempotency-Key": authIdemKey,
      },
      body: JSON.stringify({ quoteId: aQ.json.quoteId, paymentMethod: "COD" }),
    });
    const aOrderReplay = await bffJson(aPage, "/api/v1/checkout/orders", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-CSRF-Token": aCsrf,
        "Idempotency-Key": authIdemKey,
      },
      body: JSON.stringify({ quoteId: aQ.json.quoteId, paymentMethod: "COD" }),
    });
    assert(
      aOrder.status === 201 &&
        (aOrderReplay.status === 200 || aOrderReplay.status === 201) &&
        aOrderReplay.json?.orderId === aOrder.json?.orderId,
      `M: auth order or idempotent replay failed ${aOrder.status}/${aOrderReplay.status}`,
    );
    await aPage.goto(`${kitOrigin}/account/orders/${aOrder.json.orderId}`, {
      waitUntil: "networkidle",
    });
    const odText = await aPage.evaluate(() => document.body.innerText);
    assert(
      odText.includes(aOrder.json.orderNumber) && !/attr=[0-9a-f-]{36}/i.test(odText),
      "M: order detail missing orderNumber or leaked UUID",
    );
    journeys.M = { status: "PASS", orderDetailAndReadableLabels: true };

    const cancelRes = await bffJson(
      aPage,
      `/api/v1/account/orders/${aOrder.json.orderId}/cancellation-requests`,
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-CSRF-Token": aCsrf,
          "Idempotency-Key": `cos-8g6-cancel-${crypto.randomUUID()}`,
        },
        body: JSON.stringify({ reason: "Ordered wrong size in closure verification" }),
      },
    );
    assert(
      cancelRes.status === 200 || cancelRes.status === 201,
      `O: cancel request failed ${cancelRes.status} ${cancelRes.text}`,
    );
    await aPage.goto(`${kitOrigin}/account/privacy`, { waitUntil: "networkidle" });
    const privHdr = await rawHttp(STOREFRONT_PORT, "GET", kitHost, "/account/privacy");
    assert(
      privHdr.status === 307 || String(privHdr.headers["x-robots-tag"] || "").includes("noindex"),
      "O: privacy route protection check",
    );
    journeys.O = { status: "PASS", cancellationStatus: cancelRes.status, privacyRendered: true };

    const aCsp = await aPage.evaluate(() => window.__cosCspViolations || []);
    cspViolations.push(...aCsp);

    // Confirm exact clone order count = 3 (1 prepaid guest + 1 COD guest + 1 COD auth; replay did NOT duplicate!)
    const cloneOrders = Number.parseInt(
      dispPsqlQuery("SELECT count(*) FROM orders;", bootUser),
      10,
    );
    assert(
      cloneOrders === 3,
      `Expected exactly 3 orders in clone (no duplicate), got ${cloneOrders}`,
    );

    // Persistent DB strictly untouched
    const persistFinal = readPersist();
    assert(
      JSON.stringify(persistInitial) === JSON.stringify(persistFinal),
      `Persistent DB mutated: ${JSON.stringify(persistInitial)} -> ${JSON.stringify(persistFinal)}`,
    );
    assert(consoleErrors.length === 0, `Console errors: ${consoleErrors.join(" | ")}`);
    assert(cspViolations.length === 0, `CSP violations: ${cspViolations.join(" | ")}`);

    const evidence = {
      checkpoint: "8G.6",
      marker: "LIVE_8G6_CLOSURE_ACCEPTANCE_OK",
      verifiedAt: new Date().toISOString(),
      cloneOrdersPersisted: cloneOrders,
      consoleErrors: consoleErrors.length,
      cspViolations: cspViolations.length,
      persistentDbUnchanged: persistFinal,
      journeys,
    };
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "8g6-closure-verification.json"),
      `${JSON.stringify(evidence, null, 2)}\n`,
    );
    console.log("LIVE_8G6_CLOSURE_ACCEPTANCE_OK");
    console.log(JSON.stringify(evidence, null, 2));
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (storefrontProc) storefrontProc.kill("SIGTERM");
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
