import { execSync, spawn } from "node:child_process";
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

const DIST_DIR = path.join(ROOT, "apps/merchant-dashboard/dist");
const EVIDENCE_DIR = path.join(ROOT, "docs/evidence/phase-9a");
const DISP_PG_CONTAINER = "cos-verify-9a1-pg";
const DISP_PG_PORT = 55442;
const BACKEND_PORT = 18099;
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

function persistentPsqlQuery(sql) {
  return execSync(
    `docker compose exec -T postgres psql -U commerceos_admin -d commerceos -t -A -c ${JSON.stringify(sql)}`,
    { cwd: ROOT, encoding: "utf8" },
  ).trim();
}

function assert(cond, msg) {
  if (!cond) throw new Error(`ASSERTION_FAILED: ${msg}`);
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

    // SPA fallback strictly excludes /api/** (handled above)
    const indexHtml = path.join(resolvedDist, "index.html");
    res.writeHead(200, {
      "Content-Type": "text/html; charset=utf-8",
      "X-Content-Type-Options": "nosniff",
      "Cache-Control": "no-store",
    });
    fs.createReadStream(indexHtml).pipe(res);
  });

  return new Promise((resolve) => {
    server.listen(listenPort, "127.0.0.1", () => resolve(server));
  });
}

async function main() {
  assert(fs.existsSync(path.join(DIST_DIR, "index.html")), "dist/index.html missing — run build");
  const dotEnv = loadDotEnv(path.join(ROOT, ".env"));
  const readPersist = () => ({
    orders: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM orders;"), 10),
    carts: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM carts;"), 10),
    shoppers: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM shopper_identities;"), 10),
    merchantUsers: Number.parseInt(persistentPsqlQuery("SELECT count(*) FROM merchant_users;"), 10),
    flyway: Number.parseInt(
      persistentPsqlQuery("SELECT count(*) FROM flyway_schema_history WHERE success=true;"),
      10,
    ),
  });
  const persistInitial = readPersist();
  await startDisposablePostgresClone(dotEnv);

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
        COMMERCEOS_AUTH_TRUSTED_ORIGINS_MERCHANT: `http://localhost:${MERCHANT_PORT}`,
      },
      stdio: ["ignore", "pipe", "pipe"],
    },
  );
  backendProc.stderr.on("data", (d) => process.stderr.write(`[api-err] ${d}`));

  let spaServer = null;
  let browser = null;
  const consoleErrors = [];

  try {
    await waitForHttp(`${backendOrigin}/actuator/health`, 90_000);
    spaServer = await startMerchantSpaProxy(DIST_DIR, BACKEND_PORT, MERCHANT_PORT);
    const origin = `http://localhost:${MERCHANT_PORT}`;

    browser = await chromium.launch({ headless: true });
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await ctx.newPage();
    page.on("pageerror", (e) => consoleErrors.push(e.message));
    page.on("console", (msg) => {
      if (msg.type() === "error") consoleErrors.push(msg.text());
    });

    // Direct load, refresh, module route, back/forward, not-found route
    await page.goto(`${origin}/`, { waitUntil: "networkidle" });
    assert(
      (await page.getByRole("heading", { level: 1 }).textContent())?.includes("Merchant workspace"),
      "Overview heading missing",
    );
    await page.goto(`${origin}/orders`, { waitUntil: "networkidle" });
    assert(
      (await page.getByRole("heading", { name: "Orders" }).textContent()) === "Orders",
      "Direct /orders SPA refresh failed",
    );
    await page.goto(`${origin}/auth/login`, { waitUntil: "networkidle" });
    assert(
      (await page.getByRole("heading", { name: /merchant sign in/i }).count()) === 1,
      "Public /auth/login route missing",
    );
    await page.goBack({ waitUntil: "networkidle" });
    assert(page.url().endsWith("/orders"), "Back navigation failed");
    await page.goto(`${origin}/does-not-exist`, { waitUntil: "networkidle" });
    assert(
      (await page.getByRole("heading", { name: /page not found/i }).count()) === 1,
      "Not-found fallback missing",
    );

    // Live API boundary checks against real Spring Boot (no mocked auth)
    const apiCheck = await page.evaluate(async () => {
      const sRes = await fetch("/api/v1/auth/session", { credentials: "include" });
      const sJson = await sRes.json();
      const cRes = await fetch("/api/v1/auth/csrf", { credentials: "include" });
      const cJson = await cRes.json();
      return {
        sessionStatus: sRes.status,
        sessionAudience: sJson.audience,
        sessionAuthenticated: sJson.authenticated,
        csrfStatus: cRes.status,
        csrfAudience: cJson.audience,
        csrfHeaderName: cJson.headerName,
        hasCsrfToken: typeof cJson.csrfToken === "string" && cJson.csrfToken.length > 0,
        localStorageLen: window.localStorage.length,
        sessionStorageLen: window.sessionStorage.length,
      };
    });
    assert(
      apiCheck.sessionStatus === 200 &&
        apiCheck.sessionAudience === "MERCHANT" &&
        apiCheck.sessionAuthenticated === false,
      `Unexpected session payload: ${JSON.stringify(apiCheck)}`,
    );
    assert(
      apiCheck.csrfStatus === 200 &&
        apiCheck.csrfAudience === "MERCHANT" &&
        apiCheck.csrfHeaderName === "X-CSRF-Token" &&
        apiCheck.hasCsrfToken,
      `Unexpected CSRF payload: ${JSON.stringify(apiCheck)}`,
    );
    assert(
      apiCheck.localStorageLen === 0 && apiCheck.sessionStorageLen === 0,
      "Browser storage unexpectedly populated",
    );
    assert(consoleErrors.length === 0, `Console errors: ${consoleErrors.join(" | ")}`);

    // Check production dist contains zero secret-like env markers
    const distFiles = fs
      .readdirSync(path.join(DIST_DIR, "assets"))
      .filter((f) => f.endsWith(".js"));
    for (const f of distFiles) {
      const body = fs.readFileSync(path.join(DIST_DIR, "assets", f), "utf8");
      assert(
        !body.includes(dotEnv.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET || "NEVER_MATCH_EMPTY"),
        `Secret leaked in ${f}`,
      );
    }

    const persistFinal = readPersist();
    assert(
      JSON.stringify(persistInitial) === JSON.stringify(persistFinal),
      `Persistent DB mutated: ${JSON.stringify(persistInitial)} -> ${JSON.stringify(persistFinal)}`,
    );

    const evidence = {
      checkpoint: "9A.1",
      marker: "LIVE_9A1_FOUNDATION_OK",
      verifiedAt: new Date().toISOString(),
      apiBoundary: {
        sessionStatus: apiCheck.sessionStatus,
        sessionAudience: apiCheck.sessionAudience,
        sessionAuthenticated: apiCheck.sessionAuthenticated,
        csrfStatus: apiCheck.csrfStatus,
        csrfAudience: apiCheck.csrfAudience,
        csrfHeaderName: apiCheck.csrfHeaderName,
        hasCsrfToken: apiCheck.hasCsrfToken,
      },
      storageClean: true,
      distSecretScanClean: true,
      consoleErrors: 0,
      persistentDbUnchanged: persistFinal,
    };
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "9a1-foundation-verification.json"),
      `${JSON.stringify(evidence, null, 2)}\n`,
    );
    console.log("LIVE_9A1_FOUNDATION_OK");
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
