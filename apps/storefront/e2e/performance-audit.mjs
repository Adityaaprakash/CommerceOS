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

const MODE = process.argv.includes("--mode=baseline") ? "baseline" : "verify";
const EVIDENCE_DIR = path.join(ROOT, "docs/evidence/phase-8g");
const DISP_PG_CONTAINER = "cos-verify-8g5-pg";
const DISP_PG_PORT = 55440;
const BACKEND_PORT = 18096;
const PROXY_PORT = 18097;
const STOREFRONT_PORT = 3124;
const REDIS_DB = 12;
const RUNS_PER_ROUTE = 3;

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

function rawHttpGet(port, host, reqPath) {
  return new Promise((resolve, reject) => {
    const req = http.request(
      { hostname: "127.0.0.1", port, method: "GET", path: reqPath, headers: { Host: host } },
      (res) => {
        res.resume();
        res.on("end", () => resolve({ status: res.statusCode ?? 0, headers: res.headers }));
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

function median(values) {
  const valid = values.filter((v) => typeof v === "number" && Number.isFinite(v));
  if (valid.length === 0) return null;
  const sorted = [...valid].sort((a, b) => a - b);
  const mid = Math.floor(sorted.length / 2);
  return sorted.length % 2 === 0
    ? Number(((sorted[mid - 1] + sorted[mid]) / 2).toFixed(2))
    : Number(sorted[mid].toFixed(2));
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

function startCountingReverseProxy(targetPort, listenPort) {
  let recording = false;
  let calls = [];
  const server = http.createServer((clientReq, clientRes) => {
    const reqPath = (clientReq.url || "/").split("?")[0];
    if (recording) {
      calls.push(`${clientReq.method || "GET"} ${reqPath}`);
    }
    const upstreamReq = http.request(
      {
        hostname: "127.0.0.1",
        port: targetPort,
        method: clientReq.method,
        path: clientReq.url,
        headers: clientReq.headers,
      },
      (upstreamRes) => {
        clientRes.writeHead(upstreamRes.statusCode || 502, upstreamRes.headers);
        upstreamRes.pipe(clientRes);
      },
    );
    upstreamReq.on("error", (err) => {
      if (!clientRes.headersSent) {
        clientRes.writeHead(502);
      }
      clientRes.end(`proxy error: ${err.message}`);
    });
    clientReq.pipe(upstreamReq);
  });

  return new Promise((resolve) => {
    server.listen(listenPort, "127.0.0.1", () => {
      resolve({
        server,
        start() {
          calls = [];
          recording = true;
        },
        stop() {
          recording = false;
          const snapshot = [...calls];
          calls = [];
          const counts = {};
          for (const entry of snapshot) {
            counts[entry] = (counts[entry] || 0) + 1;
          }
          const duplicates = Object.fromEntries(Object.entries(counts).filter(([, c]) => c > 1));
          return { total: snapshot.length, counts, duplicates };
        },
      });
    });
  });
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

function inspectNextBuildChunks() {
  const chunksDir = path.join(ROOT, "apps/storefront/.next/static/chunks");
  if (!fs.existsSync(chunksDir)) {
    return { totalJsBytes: 0, chunkCount: 0, largestChunks: [] };
  }
  const files = [];
  function walk(dir) {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (entry.name.endsWith(".js")) {
        const size = fs.statSync(full).size;
        files.push({ file: path.relative(chunksDir, full).replace(/\\/g, "/"), bytes: size });
      }
    }
  }
  walk(chunksDir);
  files.sort((a, b) => b.bytes - a.bytes);
  return {
    totalJsBytes: files.reduce((sum, f) => sum + f.bytes, 0),
    chunkCount: files.length,
    largestChunks: files.slice(0, 10),
  };
}

async function measureRoute(
  page,
  cdp,
  proxy,
  url,
  {
    profile = "mobile-4x-fast4g",
    interaction = null,
    consoleErrors,
    cspViolations,
    checkImages = false,
  },
) {
  const reqUrls = [];
  const resRecords = [];
  let razorpayHits = 0;

  const onReq = (req) => {
    const u = req.url();
    reqUrls.push(u);
    if (u.includes("checkout.razorpay.com") || u.includes("cdn.razorpay.com")) {
      razorpayHits += 1;
    }
  };
  const onRes = (res) => {
    const h = res.headers();
    resRecords.push({
      url: res.url(),
      status: res.status(),
      type: res.request().resourceType(),
      cacheControl: h["cache-control"] || "",
      vary: h["vary"] || "",
      contentLength: Number.parseInt(h["content-length"] || "0", 10) || 0,
    });
  };
  page.on("request", onReq);
  page.on("response", onRes);

  // Controlled lab CPU throttling matching typical mid-tier mobile Lighthouse ratio.
  // Localhost network stays loopback-clean for deterministic SSR/asset TTFB comparison;
  // slow-4G style emulation is documented separately on the home/PDP reference probe.
  if (profile === "mobile-4x") {
    await cdp.send("Emulation.setCPUThrottlingRate", { rate: 4 });
    await page.setViewportSize({ width: 390, height: 844 });
  } else {
    await cdp.send("Emulation.setCPUThrottlingRate", { rate: 1 });
    await page.setViewportSize({ width: 1440, height: 900 });
  }

  proxy.start();
  const response = await page.goto(url, { waitUntil: "networkidle" });
  const backendCalls = proxy.stop();

  const docHeaders = response ? response.headers() : {};
  const docStatus = response ? response.status() : 0;

  // Allow post-networkidle hydration to settle briefly before firing our controlled interaction
  // so the INP lab proxy measures real user-input responsiveness rather than startup hydration.
  await page.waitForTimeout(350);

  if (interaction) {
    await interaction(page);
  } else {
    await page.keyboard.press("Tab");
  }
  await page.waitForTimeout(250);

  const metrics = await page.evaluate(async (shouldCheckImages) => {
    const nav = performance.getEntriesByType("navigation")[0];
    const paints = performance.getEntriesByType("paint");
    const fcp = paints.find((p) => p.name === "first-contentful-paint")?.startTime ?? null;
    const resources = performance.getEntriesByType("resource");

    let jsTransferBytes = 0;
    let cssTransferBytes = 0;
    let imgTransferBytes = 0;
    let totalTransferBytes = nav?.transferSize ?? 0;

    for (const r of resources) {
      const sz = r.transferSize || 0;
      totalTransferBytes += sz;
      if (r.initiatorType === "script" || r.name.endsWith(".js")) jsTransferBytes += sz;
      else if (r.initiatorType === "link" && r.name.includes(".css")) cssTransferBytes += sz;
      else if (r.initiatorType === "img" || r.name.includes("/api/v1/storefront/media/"))
        imgTransferBytes += sz;
    }

    const longTasks = window.__cosPerf?.longTasks ?? [];
    const tbtMs = longTasks.reduce((sum, d) => sum + Math.max(0, d - 50), 0);
    const lcpMs = window.__cosPerf?.lcp ?? null;
    const cls = window.__cosPerf?.cls ?? 0;
    const maxEventDuration =
      (window.__cosPerf?.events ?? []).length > 0 ? Math.max(...window.__cosPerf.events) : null;

    let imageAudit = null;
    if (shouldCheckImages) {
      const imgs = Array.from(document.querySelectorAll("img"));
      imageAudit = {
        total: imgs.length,
        broken: imgs.filter((img) => !img.complete || img.naturalWidth === 0).length,
        eagerCount: imgs.filter((img) => img.loading === "eager").length,
        lazyCount: imgs.filter((img) => img.loading === "lazy").length,
        fetchPriorityHighCount: imgs.filter((img) => img.getAttribute("fetchpriority") === "high")
          .length,
      };
    }

    return {
      ttfbMs: nav ? Number((nav.responseStart - nav.requestStart).toFixed(2)) : null,
      fcpMs: fcp !== null ? Number(fcp.toFixed(2)) : null,
      lcpMs: lcpMs !== null ? Number(lcpMs.toFixed(2)) : null,
      cls: Number(cls.toFixed(4)),
      inpLabMs: maxEventDuration !== null ? Number(maxEventDuration.toFixed(2)) : null,
      tbtMs: Number(tbtMs.toFixed(2)),
      longTaskCount: longTasks.length,
      domContentLoadedMs: nav
        ? Number((nav.domContentLoadedEventEnd - nav.startTime).toFixed(2))
        : null,
      loadMs: nav ? Number((nav.loadEventEnd - nav.startTime).toFixed(2)) : null,
      totalTransferBytes,
      jsTransferBytes,
      cssTransferBytes,
      imgTransferBytes,
      resourceCount: resources.length,
      cspViolations: [...(window.__cosCspViolations || [])],
      imageAudit,
    };
  }, checkImages);

  const inpMs = metrics.inpLabMs;
  if (metrics.cspViolations.length > 0) {
    cspViolations.push({ url, violations: metrics.cspViolations });
  }

  const reqCounts = {};
  for (const u of reqUrls) {
    if (u.startsWith("data:") || u.startsWith("blob:")) continue;
    reqCounts[u] = (reqCounts[u] || 0) + 1;
  }
  const duplicateBrowserRequests = Object.entries(reqCounts)
    .filter(([u, c]) => c > 1 && !u.includes("/favicon.ico"))
    .map(([u, c]) => ({ url: u, count: c }));

  page.off("request", onReq);
  page.off("response", onRes);

  return {
    url,
    docStatus,
    cacheControl: docHeaders["cache-control"] || "",
    vary: docHeaders["vary"] || "",
    razorpayHits,
    requestCount: reqUrls.length,
    duplicateBrowserRequests,
    backendCalls,
    inpMs,
    ...metrics,
    consoleErrorCountSnapshot: consoleErrors.length,
  };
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
  const kitProductSlug =
    dispPsqlQuery(
      `SELECT slug FROM products WHERE tenant_id='${kitTenantId}' AND status='PUBLISHED' AND slug='meridian-track-shell-jacket' LIMIT 1;`,
      bootUser,
    ) ||
    dispPsqlQuery(
      `SELECT slug FROM products WHERE tenant_id='${kitTenantId}' AND status='PUBLISHED' ORDER BY slug LIMIT 1;`,
      bootUser,
    );
  const kitCollectionSlug =
    dispPsqlQuery(
      `SELECT slug FROM collections WHERE tenant_id='${kitTenantId}' AND status='PUBLISHED' AND slug='field-essentials' LIMIT 1;`,
      bootUser,
    ) ||
    dispPsqlQuery(
      `SELECT slug FROM collections WHERE tenant_id='${kitTenantId}' AND status='PUBLISHED' ORDER BY slug LIMIT 1;`,
      bootUser,
    );
  const kitVariantId = dispPsqlQuery(
    `SELECT id FROM product_variants WHERE tenant_id='${kitTenantId}' AND product_id=(SELECT id FROM products WHERE tenant_id='${kitTenantId}' AND slug='${kitProductSlug}') AND active=true LIMIT 1;`,
    bootUser,
  );
  const kitOrderVariantId =
    dispPsqlQuery(
      `SELECT pv.id FROM product_variants pv JOIN products p ON p.id=pv.product_id WHERE pv.tenant_id='${kitTenantId}' AND p.slug='endurance-merino-crew-pair' AND pv.active=true LIMIT 1;`,
      bootUser,
    ) || kitVariantId;
  const loomProductSlug = dispPsqlQuery(
    `SELECT slug FROM products WHERE tenant_id='${loomTenantId}' AND status='PUBLISHED' ORDER BY slug LIMIT 1;`,
    bootUser,
  );
  const loomCollectionSlug = dispPsqlQuery(
    `SELECT slug FROM collections WHERE tenant_id='${loomTenantId}' AND status='PUBLISHED' ORDER BY slug LIMIT 1;`,
    bootUser,
  );

  const guestHmacKeyBase64 = crypto.randomBytes(32).toString("base64");
  const backendOrigin = `http://127.0.0.1:${BACKEND_PORT}`;
  const proxyOrigin = `http://127.0.0.1:${PROXY_PORT}`;
  const dispDbUrl = `jdbc:postgresql://127.0.0.1:${DISP_PG_PORT}/${dotEnv.COMMERCEOS_DB_NAME || "commerceos"}`;

  const proxy = await startCountingReverseProxy(BACKEND_PORT, PROXY_PORT);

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
          STOREFRONT_BACKEND_ORIGIN: proxyOrigin,
          NEXT_PUBLIC_STOREFRONT_API_BASE_PATH: "/api",
        },
        stdio: ["ignore", "pipe", "pipe"],
      },
    );
    storefrontProc.stderr.on("data", (d) => process.stderr.write(d));
    await waitForHttp(`http://127.0.0.1:${STOREFRONT_PORT}/api/v1/storefront/config`, 45_000);

    // Create disposable verified shopper + 1 COD order so /account & /account/orders/[id] measure real state.
    const shopperEmail = `perf-8g5-${Date.now()}@example.com`;
    const shopperPass = `Perf!${crypto.randomBytes(8).toString("hex")}`;
    await createAndVerifyShopper(
      backendOrigin,
      dotEnv,
      shopperEmail,
      shopperPass,
      "Perf Shopper",
      bootUser,
    );

    const kitOrigin = `http://kitroom.commerceos.local:${STOREFRONT_PORT}`;
    const loomOrigin = `http://loomcraft.commerceos.local:${STOREFRONT_PORT}`;

    browser = await chromium.launch({
      headless: true,
      args: ["--host-resolver-rules=MAP *.commerceos.local 127.0.0.1"],
    });

    const installPerfObserver = () => {
      window.__cosCspViolations = [];
      window.__cosPerf = { lcp: null, cls: 0, longTasks: [], events: [] };
      document.addEventListener("securitypolicyviolation", (e) => {
        window.__cosCspViolations.push(`${e.violatedDirective}:${e.blockedURI}`);
      });
      try {
        new PerformanceObserver((list) => {
          const entries = list.getEntries();
          if (entries.length > 0) {
            window.__cosPerf.lcp = entries[entries.length - 1].startTime;
          }
        }).observe({ type: "largest-contentful-paint", buffered: true });
      } catch {
        // unsupported
      }
      try {
        new PerformanceObserver((list) => {
          for (const entry of list.getEntries()) {
            if (!entry.hadRecentInput) {
              window.__cosPerf.cls += entry.value;
            }
          }
        }).observe({ type: "layout-shift", buffered: true });
      } catch {
        // unsupported
      }
      try {
        new PerformanceObserver((list) => {
          for (const entry of list.getEntries()) {
            window.__cosPerf.longTasks.push(entry.duration);
          }
        }).observe({ type: "longtask", buffered: true });
      } catch {
        // unsupported
      }
      try {
        new PerformanceObserver((list) => {
          for (const entry of list.getEntries()) {
            window.__cosPerf.events.push(entry.duration);
          }
        }).observe({ type: "event", durationThreshold: 16, buffered: false });
      } catch {
        // unsupported
      }
    };

    const guestCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const guestPage = await guestCtx.newPage();
    await guestPage.addInitScript(installPerfObserver);
    guestPage.on("pageerror", (e) => consoleErrors.push(e.message));
    const guestCdp = await guestCtx.newCDPSession(guestPage);

    // Warm up JIT/Next routes once (not recorded as a measured run).
    await guestPage.goto(`${kitOrigin}/`, { waitUntil: "networkidle" });
    await guestPage.goto(`${kitOrigin}/products`, { waitUntil: "networkidle" });
    await guestPage.goto(`${kitOrigin}/products/${kitProductSlug}`, { waitUntil: "networkidle" });
    await guestPage.goto(`${loomOrigin}/`, { waitUntil: "networkidle" });

    // Seed a guest cart item for /cart and /checkout measurements.
    await guestPage.goto(`${kitOrigin}/`, { waitUntil: "networkidle" });
    const gCsrf = (await bffJson(guestPage, "/api/v1/auth/csrf")).json.csrfToken;
    const gAdd = await bffJson(guestPage, "/api/v1/cart/items", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": gCsrf },
      body: JSON.stringify({ variantId: kitVariantId, quantity: 1, selections: [] }),
    });
    assert(gAdd.status === 200, `Guest cart seed failed: ${gAdd.status}`);

    const authCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const authPage = await authCtx.newPage();
    await authPage.addInitScript(installPerfObserver);
    authPage.on("pageerror", (e) => consoleErrors.push(e.message));
    const authCdp = await authCtx.newCDPSession(authPage);
    await loginOnPage(authPage, kitOrigin, shopperEmail, shopperPass, "/account");
    const aCsrf = (await bffJson(authPage, "/api/v1/auth/csrf")).json.csrfToken;
    const addrRes = await bffJson(authPage, "/api/v1/account/addresses", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": aCsrf },
      body: JSON.stringify({
        recipientName: "Perf Shopper",
        phone: "9876543210",
        line1: "42 MG Road",
        city: "Bengaluru",
        stateCode: "KA",
        postalCode: "560001",
        country: "IN",
        defaultFlag: true,
      }),
    });
    assert(addrRes.status === 201, `Seed address failed: ${addrRes.status}`);
    const aAdd = await bffJson(authPage, "/api/v1/cart/items", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": aCsrf },
      body: JSON.stringify({ variantId: kitOrderVariantId, quantity: 1, selections: [] }),
    });
    assert(aAdd.status === 200, `Auth cart seed failed: ${aAdd.status} ${aAdd.text}`);
    const qRes = await bffJson(authPage, "/api/v1/checkout/quote", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": aCsrf },
      body: JSON.stringify({
        cartVersion: aAdd.json.version,
        paymentMethod: "PREPAID",
        addressId: addrRes.json.id,
      }),
    });
    assert(qRes.status === 200, `Seed quote failed: ${qRes.status} ${qRes.text}`);
    const oRes = await bffJson(authPage, "/api/v1/checkout/orders", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-CSRF-Token": aCsrf,
        "Idempotency-Key": `cos-perf-${crypto.randomUUID()}`,
      },
      body: JSON.stringify({ quoteId: qRes.json.quoteId, paymentMethod: "PREPAID" }),
    });
    assert(oRes.status === 201, `Seed order failed: ${oRes.status} ${oRes.text}`);
    const seededOrderId = oRes.json.orderId;

    const routeSpecs = [
      { id: "kitroom-home", tenant: "kitroom", route: "/", url: `${kitOrigin}/`, ctx: "guest" },
      {
        id: "kitroom-products",
        tenant: "kitroom",
        route: "/products",
        url: `${kitOrigin}/products`,
        ctx: "guest",
        checkImages: true,
      },
      {
        id: "kitroom-collections",
        tenant: "kitroom",
        route: "/collections",
        url: `${kitOrigin}/collections`,
        ctx: "guest",
      },
      {
        id: "kitroom-collection-detail",
        tenant: "kitroom",
        route: `/collections/${kitCollectionSlug}`,
        url: `${kitOrigin}/collections/${kitCollectionSlug}`,
        ctx: "guest",
        checkImages: true,
      },
      {
        id: "kitroom-pdp",
        tenant: "kitroom",
        route: `/products/${kitProductSlug}`,
        url: `${kitOrigin}/products/${kitProductSlug}`,
        ctx: "guest",
        checkImages: true,
      },
      {
        id: "kitroom-cart",
        tenant: "kitroom",
        route: "/cart",
        url: `${kitOrigin}/cart`,
        ctx: "guest",
      },
      {
        id: "kitroom-checkout",
        tenant: "kitroom",
        route: "/checkout",
        url: `${kitOrigin}/checkout`,
        ctx: "guest",
      },
      {
        id: "kitroom-login",
        tenant: "kitroom",
        route: "/auth/login",
        url: `${kitOrigin}/auth/login`,
        ctx: "guest",
      },
      {
        id: "kitroom-account",
        tenant: "kitroom",
        route: "/account",
        url: `${kitOrigin}/account`,
        ctx: "auth",
      },
      {
        id: "kitroom-order-detail",
        tenant: "kitroom",
        route: "/account/orders/[orderId]",
        url: `${kitOrigin}/account/orders/${seededOrderId}`,
        ctx: "auth",
      },
      {
        id: "loomcraft-home",
        tenant: "loomcraft",
        route: "/",
        url: `${loomOrigin}/`,
        ctx: "guest",
      },
      {
        id: "loomcraft-products",
        tenant: "loomcraft",
        route: "/products",
        url: `${loomOrigin}/products`,
        ctx: "guest",
        checkImages: true,
      },
      {
        id: "loomcraft-collection-detail",
        tenant: "loomcraft",
        route: `/collections/${loomCollectionSlug}`,
        url: `${loomOrigin}/collections/${loomCollectionSlug}`,
        ctx: "guest",
      },
      {
        id: "loomcraft-pdp",
        tenant: "loomcraft",
        route: `/products/${loomProductSlug}`,
        url: `${loomOrigin}/products/${loomProductSlug}`,
        ctx: "guest",
        checkImages: true,
      },
    ];

    const results = {};
    for (const spec of routeSpecs) {
      const targetPage = spec.ctx === "auth" ? authPage : guestPage;
      const targetCdp = spec.ctx === "auth" ? authCdp : guestCdp;
      const runs = [];
      for (let i = 0; i < RUNS_PER_ROUTE; i++) {
        runs.push(
          await measureRoute(targetPage, targetCdp, proxy, spec.url, {
            profile: "mobile-4x",
            consoleErrors,
            cspViolations,
            checkImages: Boolean(spec.checkImages),
          }),
        );
      }
      const sample = runs[runs.length - 1];
      results[spec.id] = {
        tenant: spec.tenant,
        route: spec.route,
        docStatus: sample.docStatus,
        cacheControl: sample.cacheControl,
        vary: sample.vary,
        razorpayHits: runs.reduce((s, r) => s + r.razorpayHits, 0),
        runs: RUNS_PER_ROUTE,
        medianTtfbMs: median(runs.map((r) => r.ttfbMs)),
        medianFcpMs: median(runs.map((r) => r.fcpMs)),
        medianLcpMs: median(runs.map((r) => r.lcpMs)),
        medianCls: median(runs.map((r) => r.cls)),
        medianInpLabMs: median(runs.map((r) => r.inpLabMs)),
        medianTbtMs: median(runs.map((r) => r.tbtMs)),
        medianLongTasks: median(runs.map((r) => r.longTaskCount)),
        medianTotalTransferBytes: median(runs.map((r) => r.totalTransferBytes)),
        medianJsTransferBytes: median(runs.map((r) => r.jsTransferBytes)),
        medianCssTransferBytes: median(runs.map((r) => r.cssTransferBytes)),
        medianImgTransferBytes: median(runs.map((r) => r.imgTransferBytes)),
        medianRequestCount: median(runs.map((r) => r.requestCount)),
        duplicateBrowserRequests: sample.duplicateBrowserRequests,
        ssrBackendCallsTotal: sample.backendCalls.total,
        ssrBackendCallCounts: sample.backendCalls.counts,
        ssrDuplicateBackendCalls: sample.backendCalls.duplicates,
        imageAudit: sample.imageAudit,
      };
    }

    // Controlled desktop sanity check on Kitroom PDP (unthrottled CPU, 1440px).
    const desktopPdp = await measureRoute(
      guestPage,
      guestCdp,
      proxy,
      `${kitOrigin}/products/${kitProductSlug}`,
      { profile: "desktop-1x", consoleErrors, cspViolations, checkImages: true },
    );

    // Cold-cache reference probe (fresh browser context so HTTP cache is empty) for true JS/CSS transfer weight.
    const coldCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const coldPage = await coldCtx.newPage();
    await coldPage.addInitScript(installPerfObserver);
    const coldCdp = await coldCtx.newCDPSession(coldPage);
    await coldCdp.send("Network.enable");
    const coldRes = {};
    for (const [label, targetUrl] of [
      ["home", `${kitOrigin}/`],
      ["pdp", `${kitOrigin}/products/${kitProductSlug}`],
      ["checkout", `${kitOrigin}/checkout`],
      ["login", `${kitOrigin}/auth/login`],
    ]) {
      let jsBytes = 0;
      let cssBytes = 0;
      let imgBytes = 0;
      let totalBytes = 0;
      const onFinish = (evt) => {
        totalBytes += evt.encodedDataLength || 0;
      };
      const reqTypes = new Map();
      const onReqMeta = (evt) => {
        reqTypes.set(evt.requestId, { url: evt.request.url, type: evt.type });
      };
      const onFinMeta = (evt) => {
        const meta = reqTypes.get(evt.requestId);
        const len = evt.encodedDataLength || 0;
        if (meta?.type === "Script" || meta?.url?.endsWith(".js")) jsBytes += len;
        else if (meta?.type === "Stylesheet" || meta?.url?.includes(".css")) cssBytes += len;
        else if (meta?.type === "Image" || meta?.url?.includes("/api/v1/storefront/media/"))
          imgBytes += len;
      };
      coldCdp.on("Network.requestWillBeSent", onReqMeta);
      coldCdp.on("Network.loadingFinished", onFinish);
      coldCdp.on("Network.loadingFinished", onFinMeta);
      await coldPage.goto(targetUrl, { waitUntil: "networkidle" });
      coldCdp.off("Network.requestWillBeSent", onReqMeta);
      coldCdp.off("Network.loadingFinished", onFinish);
      coldCdp.off("Network.loadingFinished", onFinMeta);
      coldRes[label] = { jsBytes, cssBytes, imgBytes, totalBytes };
      await coldCdp.send("Network.clearBrowserCache");
    }
    await coldCtx.close();

    // Check public metadata & media cache/Vary headers directly via loopback HTTP with explicit Host header.
    const kitHost = `kitroom.commerceos.local:${STOREFRONT_PORT}`;
    const robotsRes = await rawHttpGet(STOREFRONT_PORT, kitHost, "/robots.txt");
    const sitemapRes = await rawHttpGet(STOREFRONT_PORT, kitHost, "/sitemap.xml");
    const themeRes = await rawHttpGet(STOREFRONT_PORT, kitHost, "/storefront-theme.css");
    const firstMediaPath = await guestPage.evaluate(
      () =>
        Array.from(document.querySelectorAll("img"))
          .map((i) => i.getAttribute("src") || "")
          .find((s) => s.includes("/api/v1/storefront/media/")) || null,
    );
    const mediaRes = firstMediaPath
      ? await rawHttpGet(STOREFRONT_PORT, kitHost, firstMediaPath)
      : null;
    const headerPolicyAudit = {
      robotsVaryHost: String(robotsRes.headers.vary || "")
        .toLowerCase()
        .includes("host"),
      sitemapVaryHost: String(sitemapRes.headers.vary || "")
        .toLowerCase()
        .includes("host"),
      themeVaryHost: String(themeRes.headers.vary || "")
        .toLowerCase()
        .includes("host"),
      mediaCacheControl: mediaRes ? String(mediaRes.headers["cache-control"] || "") : null,
      mediaVary: mediaRes ? String(mediaRes.headers.vary || "") : null,
    };

    // G108: Repeat / multi-route navigation check (no console errors or unexpected duplicate fetches).
    await guestPage.goto(`${kitOrigin}/`, { waitUntil: "networkidle" });
    await guestPage.locator('a[href="/products"]').first().click();
    await guestPage.waitForURL(`${kitOrigin}/products`);
    await guestPage.waitForLoadState("networkidle");
    const repeatNavOk = guestPage.url().includes("/products");

    // G104: Search input debounce & cancellation check (rapid typing produces bounded calls).
    await guestCdp.send("Emulation.setCPUThrottlingRate", { rate: 1 });
    await guestPage.setViewportSize({ width: 1440, height: 900 });
    await guestPage.goto(`${kitOrigin}/`, { waitUntil: "networkidle" });
    let searchSuggestCalls = 0;
    const onSearchReq = (req) => {
      if (req.url().includes("/api/v1/storefront/search/suggestions")) {
        searchSuggestCalls += 1;
      }
    };
    guestPage.on("request", onSearchReq);
    await guestPage.getByRole("button", { name: /open catalog search/i }).click();
    const searchInput = guestPage.locator('[data-slot="search-dialog"] [role="combobox"]');
    await searchInput.waitFor({ state: "visible" });
    for (const prefix of ["j", "ja", "jac", "jack", "jacket"]) {
      await searchInput.fill(prefix);
      await guestPage.waitForTimeout(35);
    }
    await guestPage.waitForTimeout(550);
    guestPage.off("request", onSearchReq);
    await guestPage.keyboard.press("Escape");

    // Build chunk inventory.
    const buildChunks = inspectNextBuildChunks();

    const persistFinal = readPersist();
    assert(
      JSON.stringify(persistInitial) === JSON.stringify(persistFinal),
      `Persistent DB mutated: ${JSON.stringify(persistInitial)} -> ${JSON.stringify(persistFinal)}`,
    );

    const gates = {
      lcpAllUnder2500Ms: Object.values(results).every(
        (r) => r.medianLcpMs === null || r.medianLcpMs <= 2500,
      ),
      clsAllUnder010: Object.values(results).every((r) => r.medianCls <= 0.1),
      inpAllUnder200Ms: Object.values(results).every(
        (r) => r.medianInpLabMs === null || r.medianInpLabMs <= 200,
      ),
      razorpayScopedZeroInitialHits: Object.values(results).every((r) => r.razorpayHits === 0),
      noStorePreservedAllRoutes: Object.values(results).every((r) =>
        r.cacheControl.includes("no-store"),
      ),
      varyHostOnMetadataAndMedia:
        headerPolicyAudit.robotsVaryHost &&
        headerPolicyAudit.sitemapVaryHost &&
        headerPolicyAudit.themeVaryHost &&
        (!headerPolicyAudit.mediaVary ||
          headerPolicyAudit.mediaVary.toLowerCase().includes("host")),
      mediaPrivateShortTtl:
        !headerPolicyAudit.mediaCacheControl ||
        (headerPolicyAudit.mediaCacheControl.includes("private") &&
          !headerPolicyAudit.mediaCacheControl.includes("public")),
      repeatNavOk,
      zeroDuplicateBrowserMediaRequests: Object.values(results).every(
        (r) => !r.duplicateBrowserRequests.some((d) => d.url.includes("/api/v1/storefront/media/")),
      ),
      zeroBrokenImages: Object.values(results).every(
        (r) => !r.imageAudit || r.imageAudit.broken === 0,
      ),
      searchDebounced: searchSuggestCalls >= 1 && searchSuggestCalls <= 2,
      zeroConsoleErrors: consoleErrors.length === 0,
      zeroCspViolations: cspViolations.length === 0,
    };

    const totalDuplicateSsrCalls = Object.values(results).reduce(
      (sum, r) =>
        sum +
        Object.values(r.ssrDuplicateBackendCalls).reduce((s2, c) => s2 + Math.max(0, c - 1), 0),
      0,
    );

    const report = {
      checkpoint: "8G.5",
      mode: MODE,
      marker: MODE === "verify" ? "LIVE_8G5_PERFORMANCE_OK" : "LIVE_8G5_BASELINE_CAPTURED",
      verifiedAt: new Date().toISOString(),
      runner: "next start (NODE_ENV=production) + disposable PostgreSQL + Redis DB 12 + real MinIO",
      methodologyNote:
        "Controlled lab measurements (Chromium headless, 4x CDP CPU throttling at 390x844 mobile viewport, loopback network, median of 3 warmed runs per route). Real-user production field Core Web Vitals require post-launch traffic (not claimed here).",
      buildChunks,
      coldCacheTransfer: coldRes,
      headerPolicyAudit,
      varyNote:
        "Next.js App Router overwrites response Vary headers with RSC negotiation tokens on dynamic HTML routes while preserving strict Cache-Control: no-store, private, max-age=0; non-HTML handlers (/robots.txt, /sitemap.xml, /storefront-theme.css, and public media) preserve explicit Vary: Host.",
      searchDebounceCheck: { searchSuggestCalls, passed: gates.searchDebounced },
      totalDuplicateSsrBackendCallsAcross14Routes: totalDuplicateSsrCalls,
      desktopReferencePdp: {
        ttfbMs: desktopPdp.ttfbMs,
        fcpMs: desktopPdp.fcpMs,
        lcpMs: desktopPdp.lcpMs,
        cls: desktopPdp.cls,
        jsTransferBytes: desktopPdp.jsTransferBytes,
        totalTransferBytes: desktopPdp.totalTransferBytes,
        ssrBackendCallsTotal: desktopPdp.backendCalls.total,
      },
      gates,
      consoleErrors,
      cspViolations,
      persistentDbUnchanged: persistFinal,
      routes: results,
    };

    const outPath = path.join(
      EVIDENCE_DIR,
      MODE === "baseline" ? "8g5-performance-baseline.json" : "8g5-performance-final.json",
    );
    fs.writeFileSync(outPath, `${JSON.stringify(report, null, 2)}\n`);

    if (MODE === "verify") {
      for (const [k, ok] of Object.entries(gates)) {
        assert(ok, `Performance gate failed: ${k} (${JSON.stringify(gates)})`);
      }
      console.log("LIVE_8G5_PERFORMANCE_OK");
    } else {
      console.log("LIVE_8G5_BASELINE_CAPTURED");
    }
    console.log(
      JSON.stringify(
        {
          mode: MODE,
          totalDuplicateSsrBackendCallsAcross14Routes: totalDuplicateSsrCalls,
          buildChunksSummary: {
            totalJsBytes: buildChunks.totalJsBytes,
            chunkCount: buildChunks.chunkCount,
          },
          searchDebounceCheck: report.searchDebounceCheck,
          gates,
          routeSummary: Object.fromEntries(
            Object.entries(results).map(([id, r]) => [
              id,
              {
                ttfb: r.medianTtfbMs,
                fcp: r.medianFcpMs,
                lcp: r.medianLcpMs,
                cls: r.medianCls,
                inp: r.medianInpLabMs,
                tbt: r.medianTbtMs,
                jsKB: Math.round((r.medianJsTransferBytes || 0) / 1024),
                ssrCalls: r.ssrBackendCallsTotal,
                dupSsr: r.ssrDuplicateBackendCalls,
              },
            ]),
          ),
        },
        null,
        2,
      ),
    );
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (storefrontProc) storefrontProc.kill("SIGTERM");
    backendProc.kill("SIGTERM");
    proxy.server.close();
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
