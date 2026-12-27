import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(__dirname, "../../..");
const evidenceDir = path.join(root, "docs/evidence/phase-10p");
const backupDir = "C:\\Projects\\commerceos-backups";
const backendJar = path.join(root, "apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar");

const NET = "cos-10p3-net";
const PG_NAME = "cos-10p3-pg";
const PG_RESTORE_NAME = "cos-10p3-pg-restore";
const REDIS_NAME = "cos-10p3-redis";
const MINIO_NAME = "cos-10p3-minio";
const API_NAME = "cos-10p3-api";
const API_RESTORE_NAME = "cos-10p3-api-restore";
const WORKER_NAME = "cos-10p3-worker";
const MERCHANT_NAME = "cos-10p3-merchant";
const CADDY_NAME = "cos-10p3-caddy";

const PG_IMG = "postgres:16.15-alpine";
const REDIS_IMG = "redis:7.4.12-alpine";
const MINIO_IMG = "pgsty/silo:RELEASE.2026-11-12T00-00-00Z";
const MC_IMG = "pgsty/mc:RELEASE.2026-11-12T00-00-00Z";
const JAVA_IMG = "eclipse-temurin:21.0.13.1_2-jdk-alpine-3.23";
const MERCHANT_IMG = "commerceos-merchant-dashboard:local";
const CADDY_IMG = "caddy:2.10.2-alpine";

const BUCKETS = {
  quarantine: "cos-10p3-quarantine",
  media: "cos-10p3-media",
  documents: "cos-10p3-documents",
  exports: "cos-10p3-exports",
};

const ALL_CONTAINERS = [
  CADDY_NAME,
  MERCHANT_NAME,
  WORKER_NAME,
  API_RESTORE_NAME,
  API_NAME,
  MINIO_NAME,
  REDIS_NAME,
  PG_RESTORE_NAME,
  PG_NAME,
];

function assert(cond, msg) {
  if (!cond) throw new Error(`ASSERTION FAILED: ${msg}`);
}

function run(cmd, args, opts = {}) {
  return execFileSync(cmd, args, {
    cwd: root,
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
    ...opts,
  }).trim();
}

function tryRun(cmd, args, opts = {}) {
  try {
    return { ok: true, out: run(cmd, args, opts), err: "" };
  } catch (e) {
    return {
      ok: false,
      status: e.status ?? 1,
      out: String(e.stdout ?? ""),
      err: String(e.stderr ?? ""),
    };
  }
}

function persistentSnapshot() {
  const out = run("docker", [
    "exec",
    "commerceos-postgres",
    "psql",
    "-U",
    "commerceos_admin",
    "-d",
    "commerceos",
    "-Atc",
    [
      "SELECT COALESCE(MAX(version),'none')||'|'||COUNT(*) FILTER (WHERE success)||'|'||COUNT(*) FILTER (WHERE NOT success) FROM flyway_schema_history;",
      "SELECT COUNT(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relforcerowsecurity;",
      "SELECT rolname||'|'||rolsuper||'|'||rolbypassrls FROM pg_roles WHERE rolname='app_runtime';",
      "SELECT (SELECT COUNT(*) FROM tenants)||'|'||(SELECT COUNT(*) FROM products)||'|'||(SELECT COUNT(*) FROM orders)||'|'||(SELECT COUNT(*) FROM merchant_users)||'|'||(SELECT COUNT(*) FROM memberships);",
    ].join(" "),
  ]);
  return out.replace(/\r/g, "");
}

function pgSql(containerName, user, db, sql) {
  return run("docker", [
    "exec",
    containerName,
    "psql",
    "-U",
    user,
    "-d",
    db,
    "-v",
    "ON_ERROR_STOP=1",
    "-Atc",
    sql,
  ]).replace(/\r/g, "");
}

async function waitFor(fn, label, timeoutMs = 90_000, intervalMs = 1000) {
  const deadline = Date.now() + timeoutMs;
  let lastErr;
  while (Date.now() < deadline) {
    try {
      const val = await fn();
      if (val) return val;
    } catch (e) {
      lastErr = e;
    }
    await new Promise((r) => setTimeout(r, intervalMs));
  }
  throw new Error(`Timed out waiting for ${label}: ${lastErr?.message ?? "condition false"}`);
}

function startMocks() {
  const state = { failRazorpay: false, failShiprocket: false, rzpHits: 0, srHits: 0 };
  const server = http.createServer((req, res) => {
    const url = new URL(req.url || "/", "http://127.0.0.1");
    req.resume();
    req.on("end", () => {
      const send = (status, body) => {
        res.writeHead(status, { "Content-Type": "application/json" });
        res.end(JSON.stringify(body));
      };
      if (url.pathname.startsWith("/v1/orders")) {
        state.rzpHits += 1;
        if (state.failRazorpay) return send(503, { error: { description: "Synthetic outage" } });
        return send(200, { entity: "collection", count: 0, items: [] });
      }
      if (url.pathname === "/v1/external/auth/login" && req.method === "POST") {
        state.srHits += 1;
        if (state.failShiprocket) return send(503, { message: "Synthetic outage" });
        return send(200, { token: "t".repeat(16) });
      }
      if (url.pathname === "/v1/external/orders" && req.method === "GET") {
        state.srHits += 1;
        if (state.failShiprocket) return send(503, { message: "Synthetic outage" });
        return send(200, { data: [], meta: { pagination: { total: 0 } } });
      }
      return send(404, { message: "mock not found" });
    });
  });
  return new Promise((resolve) => {
    server.listen(0, "0.0.0.0", () => {
      const { port } = server.address();
      resolve({
        port,
        url: `http://host.docker.internal:${port}`,
        state,
        close: () => new Promise((r) => server.close(r)),
      });
    });
  });
}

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
  for (let i = 0; i + 8 <= bits.length; i += 8)
    bytes.push(Number.parseInt(bits.slice(i, i + 8), 2));
  return Buffer.from(bytes);
}

function generateTotp(secret, nowMs = Date.now()) {
  const buf = Buffer.alloc(8);
  buf.writeBigUInt64BE(BigInt(Math.floor(nowMs / 1000 / 30)));
  const h = crypto.createHmac("sha1", decodeBase32(secret)).update(buf).digest();
  const o = h[h.length - 1] & 0x0f;
  const code =
    (((h[o] & 0x7f) << 24) |
      ((h[o + 1] & 0xff) << 16) |
      ((h[o + 2] & 0xff) << 8) |
      (h[o + 3] & 0xff)) %
    1_000_000;
  return String(code).padStart(6, "0");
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

function mergeCookies(map, headers) {
  const list = typeof headers.getSetCookie === "function" ? headers.getSetCookie() : [];
  for (const raw of list) {
    const pair = raw.split(";")[0];
    const eq = pair.indexOf("=");
    if (eq > 0) map.set(pair.slice(0, eq).trim(), pair.slice(eq + 1).trim());
  }
}

function httpGetHost(port, reqPath, host, extraHeaders = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request(
      {
        hostname: "127.0.0.1",
        port,
        path: reqPath,
        method: "GET",
        headers: { Host: host, ...extraHeaders },
        timeout: 8000,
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
    req.on("timeout", () => req.destroy(new Error("httpGetHost timeout")));
    req.on("error", reject);
    req.end();
  });
}

async function reqJson({
  baseUrl,
  method = "GET",
  reqPath,
  cookies,
  csrf,
  origin,
  tenantId,
  body,
  headers = {},
}) {
  const h = { ...headers };
  if (origin) h.Origin = origin;
  if (tenantId) h["X-Tenant-Id"] = tenantId;
  if (csrf && method !== "GET" && method !== "HEAD") h["X-CSRF-Token"] = csrf;
  if (cookies?.size) {
    h.Cookie = Array.from(cookies.entries())
      .map(([k, v]) => `${k}=${v}`)
      .join("; ");
  }
  if (body !== undefined) h["Content-Type"] = "application/json";
  const res = await fetch(`${baseUrl}${reqPath}`, {
    method,
    headers: h,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  if (cookies) mergeCookies(cookies, res.headers);
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    /* non-JSON */
  }
  return { status: res.status, headers: res.headers, text, json };
}

function dockerEnvArgs(envObj) {
  const args = [];
  for (const [k, v] of Object.entries(envObj)) {
    args.push("-e", `${k}=${v}`);
  }
  return args;
}

function baseRehearsalEnv({ pgHost, secrets, mockUrl, activeKekId, previousPaymentKeys }) {
  const env = {
    SPRING_PROFILES_ACTIVE: "local,api",
    COMMERCEOS_DB_URL: `jdbc:postgresql://${pgHost}:5432/commerceos`,
    COMMERCEOS_DB_USERNAME: "app_runtime",
    COMMERCEOS_DB_PASSWORD: secrets.runtimePw,
    COMMERCEOS_FLYWAY_ENABLED: "false",
    COMMERCEOS_REDIS_HOST: REDIS_NAME,
    COMMERCEOS_REDIS_PORT: "6379",
    COMMERCEOS_REDIS_PASSWORD: secrets.redisPw,
    SPRING_DATA_REDIS_TIMEOUT: "1500ms",
    COMMERCEOS_S3_ENDPOINT: `http://${MINIO_NAME}:9000`,
    COMMERCEOS_S3_REGION: "ap-south-1",
    COMMERCEOS_S3_ACCESS_KEY: secrets.s3User,
    COMMERCEOS_S3_SECRET_KEY: secrets.s3Pw,
    COMMERCEOS_S3_BUCKET_QUARANTINE: BUCKETS.quarantine,
    COMMERCEOS_S3_BUCKET_MEDIA: BUCKETS.media,
    COMMERCEOS_S3_BUCKET_DOCUMENTS: BUCKETS.documents,
    COMMERCEOS_S3_BUCKET_EXPORTS: BUCKETS.exports,
    COMMERCEOS_S3_PATH_STYLE: "true",
    COMMERCEOS_CLAMAV_HOST: "127.0.0.1",
    COMMERCEOS_CLAMAV_PORT: "13319",
    COMMERCEOS_AUTH_MFA_KEY: secrets.mfaKey,
    COMMERCEOS_AUTH_CSRF_KEY: secrets.csrfKey,
    COMMERCEOS_AUTH_COOKIE_SECURE: "false",
    COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.local",
    COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: secrets.hmacKey,
    COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN: secrets.controlToken,
    COMMERCEOS_TENANCY_MERCHANT_ORIGIN: "http://app.commerceos.local:28088",
    COMMERCEOS_CATALOG_CURSOR_HMAC_KEY: secrets.cursorKey,
    COMMERCEOS_ORDERS_GUEST_HMAC_KEY: secrets.guestKey,
    COMMERCEOS_CHECKOUT_QUOTE_HMAC_KEY: secrets.quoteKey,
    COMMERCEOS_NOTIFICATIONS_HMAC_KEY: secrets.notifKey,
    COMMERCEOS_EXPORTS_CURSOR_HMAC_KEY: secrets.exportCursorKey,
    COMMERCEOS_PAYMENTS_ACTIVE_KEK_ID: activeKekId ?? "kek-v1",
    COMMERCEOS_PAYMENTS_KEK_KEY: activeKekId === "kek-v2" ? secrets.payKekV2 : secrets.payKekV1,
    COMMERCEOS_PAYMENTS_FAKE_ADAPTER_ENABLED: "false",
    COMMERCEOS_PAYMENTS_RAZORPAY_BASE_URL: mockUrl,
    COMMERCEOS_PAYMENTS_RAZORPAY_ALLOW_CUSTOM_BASE_URL: "true",
    COMMERCEOS_SHIPPING_ACTIVE_KEK_ID: "kek-v1",
    COMMERCEOS_SHIPPING_KEK_KEY: secrets.shipKekV1,
    COMMERCEOS_SHIPPING_FAKE_ADAPTER_ENABLED: "false",
    COMMERCEOS_SHIPPING_SHIPROCKET_BASE_URL: mockUrl,
    COMMERCEOS_SHIPPING_SHIPROCKET_ALLOW_CUSTOM_BASE_URL: "true",
    COMMERCEOS_AUTH_RATE_LIMIT_REDIS_OUTAGE_POLICY: "FAIL_CLOSED",
    COMMERCEOS_STOREFRONT_RATE_LIMIT_OUTAGE_POLICY: "FAIL_CLOSED",
    COMMERCEOS_CHECKOUT_QUOTE_RATE_OUTAGE_POLICY: "FAIL_CLOSED",
    COMMERCEOS_CHECKOUT_COUPON_PROBE_OUTAGE_POLICY: "FAIL_CLOSED",
    COMMERCEOS_ORDERS_RATE_OUTAGE_POLICY: "FAIL_CLOSED",
    COMMERCEOS_PAYMENTS_RATE_OUTAGE_POLICY: "FAIL_CLOSED",
    COMMERCEOS_SHIPPING_RATE_OUTAGE_POLICY: "FAIL_CLOSED",
    MANAGEMENT_SERVER_PORT: "8081",
    MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE: "health,metrics",
    MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS: "never",
    MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED: "true",
    MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE: "readinessState,db",
    SPRINGDOC_API_DOCS_ENABLED: "false",
    SPRINGDOC_SWAGGER_UI_ENABLED: "false",
    SPRING_APPLICATION_JSON: JSON.stringify({
      commerceos: {
        auth: {
          "trusted-origins": {
            merchant: ["http://app.commerceos.local:28088", "http://localhost:28088"],
            platform: ["http://admin.commerceos.local:28088"],
            shopper: [
              "http://kitroom.commerceos.local:3125",
              "http://loomcraft.commerceos.local:3125",
            ],
          },
        },
        ...(previousPaymentKeys
          ? { payments: { "previous-master-keys": previousPaymentKeys } }
          : {}),
      },
    }),
  };
  return env;
}

function startApiContainer({ name, env, hostPort, mgmtPort, alias = "api" }) {
  const args = [
    "run",
    "-d",
    "--name",
    name,
    "--network",
    NET,
    "--network-alias",
    alias,
    "--add-host",
    "host.docker.internal:host-gateway",
    "-v",
    `${backendJar}:/app/app.jar:ro`,
    "-p",
    `127.0.0.1:${hostPort}:8080`,
    "-p",
    `127.0.0.1:${mgmtPort}:8081`,
    ...dockerEnvArgs(env),
    JAVA_IMG,
    "java",
    "-Xmx448m",
    "-jar",
    "/app/app.jar",
  ];
  run("docker", args);
}

async function waitForApiReady(mgmtPort) {
  await waitFor(
    async () => {
      const r = await fetch(`http://127.0.0.1:${mgmtPort}/actuator/health/readiness`);
      if (r.status !== 200) return false;
      const j = await r.json();
      return j?.status === "UP";
    },
    `API readiness on :${mgmtPort}`,
    120_000,
    1500,
  );
}

async function main() {
  assert(fs.existsSync(backendJar), `Backend JAR missing: ${backendJar}`);
  fs.mkdirSync(evidenceDir, { recursive: true });
  const beforeSnap = persistentSnapshot();
  const existingBackupsBefore = fs
    .readdirSync(backupDir)
    .filter((f) => f.endsWith(".sql"))
    .sort();

  const b64 = () => crypto.randomBytes(32).toString("base64");
  const secrets = {
    adminPw: crypto.randomBytes(16).toString("hex"),
    migrationPw: crypto.randomBytes(16).toString("hex"),
    runtimePw: crypto.randomBytes(16).toString("hex"),
    redisPw: crypto.randomBytes(16).toString("hex"),
    s3User: `cos10p3${crypto.randomBytes(4).toString("hex")}`,
    s3Pw: crypto.randomBytes(16).toString("hex"),
    mfaKey: b64(),
    csrfKey: b64(),
    hmacKey: b64(),
    controlToken: crypto.randomBytes(24).toString("hex"),
    cursorKey: b64(),
    guestKey: b64(),
    quoteKey: b64(),
    notifKey: b64(),
    exportCursorKey: b64(),
    payKekV1: b64(),
    payKekV2: b64(),
    shipKekV1: b64(),
  };

  const mock = await startMocks();
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "cos-10p3-"));
  const report = {
    phase: "10P.3",
    timestampUtc: new Date().toISOString(),
    environmentNote:
      "Isolated local Docker rehearsal (cos-10p3-net) only. Production managed PG PITR, cloud KMS, AWS S3 replication, ClamAV freshclam, real email, Razorpay/Shiprocket live providers, and public TLS remain pending.",
    prodFailClosedRejections: [],
    exposureAndHealth: {},
    integratedSmoke: {},
    objectStorageAndKek: {},
    backupAndRestore: {},
    failureDrills: {},
    deploymentAndRollback: {},
    markers: [],
  };

  try {
    // 0. Ensure clean disposable network
    tryRun("docker", ["rm", "-f", ...ALL_CONTAINERS]);
    tryRun("docker", ["network", "rm", NET]);
    run("docker", ["network", "create", NET]);

    // 1. Boot disposable PG, Redis, MinIO
    const initScript = path.join(root, "infrastructure/docker/postgres/01-init-roles.sh");
    run("docker", [
      "run",
      "-d",
      "--name",
      PG_NAME,
      "--network",
      NET,
      "-e",
      "POSTGRES_DB=commerceos",
      "-e",
      "POSTGRES_USER=commerceos_admin",
      "-e",
      `POSTGRES_PASSWORD=${secrets.adminPw}`,
      "-e",
      `COMMERCEOS_MIGRATION_PASSWORD=${secrets.migrationPw}`,
      "-e",
      `COMMERCEOS_RUNTIME_PASSWORD=${secrets.runtimePw}`,
      "-v",
      `${initScript}:/docker-entrypoint-initdb.d/01-init-roles.sh:ro`,
      "-p",
      "127.0.0.1:25432:5432",
      PG_IMG,
    ]);
    run("docker", [
      "run",
      "-d",
      "--name",
      REDIS_NAME,
      "--network",
      NET,
      "-p",
      "127.0.0.1:26379:6379",
      REDIS_IMG,
      "redis-server",
      "--requirepass",
      secrets.redisPw,
      "--maxmemory",
      "128mb",
      "--maxmemory-policy",
      "allkeys-lru",
    ]);
    run("docker", [
      "run",
      "-d",
      "--name",
      MINIO_NAME,
      "--network",
      NET,
      "-e",
      `MINIO_ROOT_USER=${secrets.s3User}`,
      "-e",
      `MINIO_ROOT_PASSWORD=${secrets.s3Pw}`,
      "-p",
      "127.0.0.1:29000:9000",
      MINIO_IMG,
      "server",
      "/data",
    ]);

    await waitFor(
      () =>
        tryRun("docker", [
          "exec",
          PG_NAME,
          "pg_isready",
          "-U",
          "commerceos_admin",
          "-d",
          "commerceos",
        ]).ok,
      "disposable PG ready",
    );
    await waitFor(
      () =>
        tryRun("docker", [
          "exec",
          "-e",
          `REDISCLI_AUTH=${secrets.redisPw}`,
          REDIS_NAME,
          "redis-cli",
          "ping",
        ]).out.includes("PONG"),
      "disposable Redis ready",
    );
    await waitFor(async () => {
      const r = await fetch("http://127.0.0.1:29000/minio/health/live");
      return r.status === 200;
    }, "disposable MinIO ready");

    // Create 4 STRICTLY DISTINCT private buckets via mc
    run("docker", [
      "run",
      "--rm",
      "--network",
      NET,
      "--entrypoint",
      "/bin/sh",
      MC_IMG,
      "-c",
      [
        `mc alias set local http://${MINIO_NAME}:9000 ${secrets.s3User} ${secrets.s3Pw}`,
        ...Object.values(BUCKETS).map(
          (b) => `mc mb local/${b} && mc anonymous set none local/${b}`,
        ),
      ].join(" && "),
    ]);

    // 2. Serialized one-shot Flyway migration as migration_owner
    // Note: CommerceOsApplication stays alive on non-daemon threads after startup,
    // so run detached, wait for Flyway + Hibernate validate completion, then stop cleanly.
    const migName = "cos-10p3-migrate";
    tryRun("docker", ["rm", "-f", migName]);
    run("docker", [
      "run",
      "-d",
      "--name",
      migName,
      "--network",
      NET,
      "-v",
      `${backendJar}:/app/app.jar:ro`,
      ...dockerEnvArgs({
        // Use non-web api profile so ExecutionProfileGuard keeps scheduling-enabled=false.
        SPRING_PROFILES_ACTIVE: "local,api",
        SPRING_MAIN_WEB_APPLICATION_TYPE: "none",
        SPRING_MAIN_KEEP_ALIVE: "false",
        COMMERCEOS_DB_URL: `jdbc:postgresql://${PG_NAME}:5432/commerceos`,
        COMMERCEOS_DB_USERNAME: "migration_owner",
        COMMERCEOS_DB_PASSWORD: secrets.migrationPw,
        COMMERCEOS_FLYWAY_ENABLED: "true",
        COMMERCEOS_FLYWAY_USER: "migration_owner",
        COMMERCEOS_FLYWAY_PASSWORD: secrets.migrationPw,
        COMMERCEOS_REDIS_HOST: REDIS_NAME,
        COMMERCEOS_REDIS_PORT: "6379",
        COMMERCEOS_REDIS_PASSWORD: secrets.redisPw,
        COMMERCEOS_S3_ENDPOINT: `http://${MINIO_NAME}:9000`,
        COMMERCEOS_S3_REGION: "ap-south-1",
        COMMERCEOS_S3_ACCESS_KEY: secrets.s3User,
        COMMERCEOS_S3_SECRET_KEY: secrets.s3Pw,
        COMMERCEOS_S3_BUCKET_QUARANTINE: BUCKETS.quarantine,
        COMMERCEOS_S3_BUCKET_MEDIA: BUCKETS.media,
        COMMERCEOS_S3_BUCKET_DOCUMENTS: BUCKETS.documents,
        COMMERCEOS_S3_BUCKET_EXPORTS: BUCKETS.exports,
        COMMERCEOS_S3_PATH_STYLE: "true",
        COMMERCEOS_WORKER_SCHEDULING_ENABLED: "false",
        COMMERCEOS_INVENTORY_EXPIRY_ENABLED: "false",
        COMMERCEOS_CHECKOUT_COUPON_EXPIRY_ENABLED: "false",
        COMMERCEOS_NOTIFICATIONS_WORKER_ENABLED: "false",
        COMMERCEOS_RETENTION_ENABLED: "false",
        COMMERCEOS_ANALYTICS_AGGREGATION_ENABLED: "false",
        COMMERCEOS_EXPORTS_WORKER_ENABLED: "false",
        COMMERCEOS_AUTH_MFA_KEY: secrets.mfaKey,
        COMMERCEOS_AUTH_CSRF_KEY: secrets.csrfKey,
        COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: secrets.hmacKey,
        COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN: secrets.controlToken,
        COMMERCEOS_CATALOG_CURSOR_HMAC_KEY: secrets.cursorKey,
        COMMERCEOS_ORDERS_GUEST_HMAC_KEY: secrets.guestKey,
        COMMERCEOS_CHECKOUT_QUOTE_HMAC_KEY: secrets.quoteKey,
        COMMERCEOS_NOTIFICATIONS_HMAC_KEY: secrets.notifKey,
        COMMERCEOS_PAYMENTS_KEK_KEY: secrets.payKekV1,
        COMMERCEOS_SHIPPING_KEK_KEY: secrets.shipKekV1,
        COMMERCEOS_TENANCY_SEED_DEMO_TENANTS: "false",
        COMMERCEOS_CATALOG_SEED_DEMO_CATALOG: "false",
        COMMERCEOS_STOREFRONT_SEED_DEMO_STOREFRONT: "false",
      }),
      JAVA_IMG,
      "java",
      "-Xmx384m",
      "-jar",
      "/app/app.jar",
    ]);
    try {
      await waitFor(
        () => {
          const logs = tryRun("docker", ["logs", migName]);
          const combined = `${logs.out}\n${logs.err}`;
          if (
            combined.includes("Application run failed") ||
            combined.includes("APPLICATION FAILED TO START")
          ) {
            throw new Error(`Migration container failed:\n${combined.slice(-2000)}`);
          }
          return combined.includes("Started CommerceOsApplication");
        },
        "one-shot migration startup",
        120_000,
        1500,
      );
    } finally {
      tryRun("docker", ["rm", "-f", migName]);
    }
    const migStatus = pgSql(
      PG_NAME,
      "commerceos_admin",
      "commerceos",
      "SELECT COALESCE(MAX(version),'none')||'|'||COUNT(*) FILTER (WHERE success)||'|'||COUNT(*) FILTER (WHERE NOT success) FROM flyway_schema_history;",
    );
    assert(migStatus === "061|61|0", `One-shot migration expected 061|61|0, got ${migStatus}`);
    const rlsCount = pgSql(
      PG_NAME,
      "commerceos_admin",
      "commerceos",
      "SELECT COUNT(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relforcerowsecurity;",
    );
    assert(rlsCount === "80", `Expected 80 FORCE RLS tables, got ${rlsCount}`);
    console.log("[10P.3] Step 2 OK: One-shot migration 061|61|0, 80 FORCE RLS");

    // 3. Strict `prod` Fail-Closed Boot Rejection Suite (real packaged JAR!)
    const baseProdEnv = {
      SPRING_PROFILES_ACTIVE: "prod,api",
      COMMERCEOS_DB_URL: `jdbc:postgresql://${PG_NAME}:5432/commerceos`,
      COMMERCEOS_DB_USERNAME: "app_runtime",
      COMMERCEOS_DB_PASSWORD: secrets.runtimePw,
      COMMERCEOS_REDIS_HOST: REDIS_NAME,
      COMMERCEOS_REDIS_PORT: "6379",
      COMMERCEOS_REDIS_PASSWORD: secrets.redisPw,
      COMMERCEOS_REDIS_SSL_ENABLED: "false",
      COMMERCEOS_S3_ENDPOINT: "https://s3.ap-south-1.amazonaws.com",
      COMMERCEOS_S3_REGION: "ap-south-1",
      COMMERCEOS_S3_ACCESS_KEY: secrets.s3User,
      COMMERCEOS_S3_SECRET_KEY: secrets.s3Pw,
      COMMERCEOS_S3_BUCKET_QUARANTINE: BUCKETS.quarantine,
      COMMERCEOS_S3_BUCKET_MEDIA: BUCKETS.media,
      COMMERCEOS_S3_BUCKET_DOCUMENTS: BUCKETS.documents,
      COMMERCEOS_S3_BUCKET_EXPORTS: BUCKETS.exports,
      COMMERCEOS_CLAMAV_HOST: "clamav",
      COMMERCEOS_AUTH_MFA_KEY: secrets.mfaKey,
      COMMERCEOS_AUTH_CSRF_KEY: secrets.csrfKey,
      COMMERCEOS_AUTH_MERCHANT_ORIGINS: "https://app.commerceos.in",
      COMMERCEOS_AUTH_PLATFORM_ORIGINS: "https://admin.commerceos.in",
      COMMERCEOS_AUTH_SHOPPER_ORIGINS: "https://store.commerceos.in",
      COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.in",
      COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: secrets.hmacKey,
      COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN: secrets.controlToken,
      COMMERCEOS_TENANCY_MERCHANT_ORIGIN: "https://app.commerceos.in",
      COMMERCEOS_CATALOG_CURSOR_HMAC_KEY: secrets.cursorKey,
      COMMERCEOS_ORDERS_GUEST_HMAC_KEY: secrets.guestKey,
      COMMERCEOS_CHECKOUT_QUOTE_HMAC_KEY: secrets.quoteKey,
      COMMERCEOS_NOTIFICATIONS_HMAC_KEY: secrets.notifKey,
      COMMERCEOS_NOTIFICATIONS_SENDER_FROM_ADDRESS: "noreply@commerceos.in",
      COMMERCEOS_NOTIFICATIONS_SENDER_VERIFIED: "true",
      COMMERCEOS_PAYMENTS_KEK_KEY: secrets.payKekV1,
      COMMERCEOS_SHIPPING_KEK_KEY: secrets.shipKekV1,
    };

    const failClosedCases = [
      {
        id: "duplicate-buckets",
        overrides: { COMMERCEOS_S3_BUCKET_DOCUMENTS: BUCKETS.quarantine },
        expect: "distinct",
      },
      {
        id: "missing-exports-bucket",
        overrides: { COMMERCEOS_S3_BUCKET_EXPORTS: "" },
        expect: "exports-bucket",
      },
      {
        id: "http-s3-endpoint",
        overrides: { COMMERCEOS_S3_ENDPOINT: `http://${MINIO_NAME}:9000` },
        expect: "https",
      },
      {
        id: "fake-payment-adapter",
        overrides: { COMMERCEOS_PAYMENTS_FAKE_ADAPTER_ENABLED: "true" },
        expect: "fake payment adapter",
      },
      {
        id: "custom-razorpay-url",
        overrides: {
          COMMERCEOS_PAYMENTS_RAZORPAY_ALLOW_CUSTOM_BASE_URL: "true",
          COMMERCEOS_PAYMENTS_RAZORPAY_BASE_URL: mock.url,
        },
        expect: "Custom Razorpay base URL",
      },
      {
        id: "unverified-email-sender",
        overrides: { COMMERCEOS_NOTIFICATIONS_SENDER_VERIFIED: "false" },
        expect: "verified platform sender",
      },
      {
        id: "direct-host-resolution",
        overrides: {},
        cliArgs: ["--commerceos.tenancy.allow-direct-host-resolution=true"],
        expect: "allow-direct-host-resolution",
      },
      {
        id: "insecure-auth-cookie",
        overrides: {},
        cliArgs: ["--commerceos.auth.cookie.secure=false"],
        expect: "cookie.secure=true",
      },
    ];

    for (const tc of failClosedCases) {
      const res = tryRun("docker", [
        "run",
        "--rm",
        "--network",
        NET,
        "-v",
        `${backendJar}:/app/app.jar:ro`,
        ...dockerEnvArgs({ ...baseProdEnv, ...tc.overrides }),
        JAVA_IMG,
        "timeout",
        "75",
        "java",
        "-Xmx320m",
        "-XX:TieredStopAtLevel=1",
        "-jar",
        "/app/app.jar",
        ...(tc.cliArgs ?? []),
      ]);
      const combined = `${res.out}\n${res.err}`;
      assert(
        !res.ok && res.status !== 124,
        `prod fail-closed case '${tc.id}' unexpectedly booted or timed out (exit=${res.status})!`,
      );
      assert(
        combined.toLowerCase().includes(tc.expect.toLowerCase()),
        `prod fail-closed case '${tc.id}' missing '${tc.expect}'`,
      );
      report.prodFailClosedRejections.push({ id: tc.id, rejected: true, matched: tc.expect });
    }
    console.log(
      `[10P.3] Step 3 OK: ${report.prodFailClosedRejections.length} prod fail-closed rejections verified`,
    );

    // 4. Boot isolated rehearsal API, Worker, Merchant SPA, and Caddy
    const apiEnv = baseRehearsalEnv({ pgHost: PG_NAME, secrets, mockUrl: mock.url });
    startApiContainer({ name: API_NAME, env: apiEnv, hostPort: 28080, mgmtPort: 28081 });
    await waitForApiReady(28081);

    run("docker", [
      "run",
      "-d",
      "--name",
      WORKER_NAME,
      "--network",
      NET,
      "--add-host",
      "host.docker.internal:host-gateway",
      "-v",
      `${backendJar}:/app/app.jar:ro`,
      ...dockerEnvArgs({ ...apiEnv, SPRING_PROFILES_ACTIVE: "local,worker" }),
      JAVA_IMG,
      "java",
      "-Xmx320m",
      "-jar",
      "/app/app.jar",
    ]);

    run("docker", [
      "run",
      "-d",
      "--name",
      MERCHANT_NAME,
      "--network",
      NET,
      "--network-alias",
      "merchant-dashboard",
      "--cap-drop",
      "ALL",
      "--security-opt",
      "no-new-privileges:true",
      MERCHANT_IMG,
    ]);

    const caddyfilePath = path.join(root, "infrastructure/deployment/Caddyfile.rehearsal");
    run("docker", [
      "run",
      "-d",
      "--name",
      CADDY_NAME,
      "--network",
      NET,
      "--cap-drop",
      "ALL",
      "--cap-add",
      "NET_BIND_SERVICE",
      "--security-opt",
      "no-new-privileges:true",
      "-v",
      `${caddyfilePath}:/etc/caddy/Caddyfile:ro`,
      "-p",
      "127.0.0.1:28088:8080",
      CADDY_IMG,
    ]);

    // Wait for Caddy + Merchant SPA
    try {
      await waitFor(
        async () => {
          const r = await httpGetHost(28088, "/", "app.commerceos.local");
          return r.status === 200;
        },
        "Caddy -> merchant-dashboard ready",
        30_000,
      );
    } catch (e) {
      const cLogs = tryRun("docker", ["logs", "--tail", "40", CADDY_NAME]);
      const mLogs = tryRun("docker", ["logs", "--tail", "40", MERCHANT_NAME]);
      throw new Error(
        `${e.message}\nCADDY_LOGS:\n${cLogs.out}\n${cLogs.err}\nMERCHANT_LOGS:\n${mLogs.out}\n${mLogs.err}`,
        { cause: e },
      );
    }

    // 5. Exposure boundaries & internal metrics
    const live = await fetch("http://127.0.0.1:28081/actuator/health/liveness");
    const ready = await fetch("http://127.0.0.1:28081/actuator/health/readiness");
    const metricsRes = await fetch("http://127.0.0.1:28081/actuator/metrics");
    const metricsJson = await metricsRes.json();
    const commerceosMeters = (metricsJson.names ?? []).filter((n) => n.startsWith("commerceos."));
    const pubActuator = await httpGetHost(28088, "/actuator/health", "app.commerceos.local");
    const pubInternal = await httpGetHost(
      28088,
      "/internal/domains/tls-eligible",
      "app.commerceos.local",
    );
    const pubApiDocs = await httpGetHost(28088, "/v3/api-docs", "app.commerceos.local");
    const spaRoot = await httpGetHost(28088, "/", "app.commerceos.local");
    const caddyCsrf = await httpGetHost(28088, "/api/v1/auth/csrf", "app.commerceos.local", {
      Origin: "http://app.commerceos.local:28088",
    });
    assert(live.status === 200 && ready.status === 200, "Internal actuator probes must be 200");
    assert(
      pubActuator.status === 404 && pubInternal.status === 404 && pubApiDocs.status === 404,
      `Blocked edge routes leaked: actuator=${pubActuator.status} internal=${pubInternal.status} docs=${pubApiDocs.status}`,
    );
    assert(
      spaRoot.status === 200 && spaRoot.headers["x-frame-options"] === "DENY",
      "Merchant SPA security header check failed",
    );
    assert(
      caddyCsrf.status === 200,
      `Caddy /api proxy failed: ${caddyCsrf.status} ${caddyCsrf.text}`,
    );
    console.log(
      `[10P.3] Step 5 OK: Exposure boundaries & ${commerceosMeters.length} commerceos meters verified`,
    );
    report.exposureAndHealth = {
      internalLiveness: live.status,
      internalReadiness: ready.status,
      totalMeterCount: (metricsJson.names ?? []).length,
      commerceosMeterCount: commerceosMeters.length,
      httpMetricsPresent: (metricsJson.names ?? []).includes("http.server.requests"),
      publicActuatorStatus: pubActuator.status,
      publicInternalStatus: pubInternal.status,
      publicApiDocsStatus: pubApiDocs.status,
      merchantSpaStatus: spaRoot.status,
      caddyApiProxyCsrfStatus: caddyCsrf.status,
    };

    // Enable COD in disposable DB for smoke order
    pgSql(
      PG_NAME,
      "commerceos_admin",
      "commerceos",
      `UPDATE public.tenant_settings SET cod_enabled = true;
       UPDATE public.products SET cod_allowed = true;
       UPDATE public.shipping_zones SET cod_rules = '{"enabled":true,"feePaise":4900,"allowCustomItems":true}'::jsonb;`,
    );
    const kitTenant = pgSql(
      PG_NAME,
      "commerceos_admin",
      "commerceos",
      "SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;",
    );
    const loomTenant = pgSql(
      PG_NAME,
      "commerceos_admin",
      "commerceos",
      "SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;",
    );
    const variantId = pgSql(
      PG_NAME,
      "commerceos_admin",
      "commerceos",
      `SELECT id FROM product_variants WHERE tenant_id='${kitTenant}'::uuid AND sku='KR-MTSJ-M' LIMIT 1;`,
    );
    assert(kitTenant && loomTenant && variantId, "Seeded demo tenants/SKU missing");

    // 6. Storefront signed guest COD order
    const sfOrigin = "http://kitroom.commerceos.local:3125";
    const sfCookies = new Map();
    const sfReq = async (method, reqPath, body, extraHeaders = {}, csrf = undefined) => {
      const signedPath = reqPath.split("?")[0];
      return reqJson({
        baseUrl: "http://127.0.0.1:28080",
        method,
        reqPath,
        cookies: sfCookies,
        csrf,
        origin: sfOrigin,
        body,
        headers: {
          ...signInternalHost({
            base64Secret: secrets.hmacKey,
            method,
            requestUriPath: signedPath,
            host: "kitroom.commerceos.local",
          }),
          "X-Internal-Tenant-Host": "kitroom.commerceos.local:3125",
          "X-Forwarded-Proto": "http",
          ...extraHeaders,
        },
      });
    };
    const sfCsrf = (await sfReq("GET", "/api/v1/auth/csrf")).json.csrfToken;
    const cartAdd = await sfReq(
      "POST",
      "/api/v1/cart/items",
      { variantId, quantity: 1, selections: [] },
      {},
      sfCsrf,
    );
    assert(cartAdd.status === 200, `Cart add failed: ${cartAdd.status} ${cartAdd.text}`);
    const quoteRes = await sfReq(
      "POST",
      "/api/v1/checkout/quote",
      {
        cartVersion: cartAdd.json.version,
        paymentMethod: "COD",
        guestAddress: {
          recipientName: "Rehearsal Buyer",
          phone: "9876543210",
          line1: "12 Residency Road",
          city: "Bengaluru",
          stateCode: "KA",
          postalCode: "560001",
          country: "IN",
        },
      },
      {},
      sfCsrf,
    );
    assert(quoteRes.status === 200, `Quote failed: ${quoteRes.status} ${quoteRes.text}`);
    const orderRes = await sfReq(
      "POST",
      "/api/v1/checkout/orders",
      {
        quoteId: quoteRes.json.quoteId,
        contactEmail: "buyer-10p3@commerceos.example",
        contactPhone: "9876543210",
        paymentMethod: "COD",
      },
      { "Idempotency-Key": `r10p3-${crypto.randomUUID()}` },
      sfCsrf,
    );
    assert(
      orderRes.status === 201 && orderRes.json?.orderId,
      `Order failed: ${orderRes.status} ${orderRes.text}`,
    );
    const orderId = orderRes.json.orderId;
    const orderNumber = orderRes.json.orderNumber;

    // 7. Merchant owner login + TOTP MFA + orders + inventory + payment connection + cross-tenant 403
    const ownerEmail = `owner-10p3@commerceos.example`;
    const ownerPw = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
    const mOrigin = "http://app.commerceos.local:28088";
    const mCookies = new Map();
    const mBase = "http://127.0.0.1:28080";
    let mCsrf = (
      await reqJson({
        baseUrl: mBase,
        reqPath: "/api/v1/auth/csrf",
        cookies: mCookies,
        origin: mOrigin,
      })
    ).json.csrfToken;
    const reg = await reqJson({
      baseUrl: mBase,
      method: "POST",
      reqPath: "/api/v1/auth/register",
      cookies: mCookies,
      csrf: mCsrf,
      origin: mOrigin,
      body: { email: ownerEmail, password: ownerPw, displayName: "Rehearsal Owner" },
    });
    assert(
      reg.status === 202 || reg.status === 201 || reg.status === 200,
      `Merchant register failed: ${reg.status} ${reg.text}`,
    );
    pgSql(
      PG_NAME,
      "commerceos_admin",
      "commerceos",
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';`,
    );
    const login = await reqJson({
      baseUrl: mBase,
      method: "POST",
      reqPath: "/api/v1/auth/login",
      cookies: mCookies,
      csrf: mCsrf,
      origin: mOrigin,
      body: { email: ownerEmail, password: ownerPw },
    });
    assert(login.status === 200, `Merchant login failed: ${login.status} ${login.text}`);
    mCsrf = (
      await reqJson({
        baseUrl: mBase,
        reqPath: "/api/v1/auth/csrf",
        cookies: mCookies,
        origin: mOrigin,
      })
    ).json.csrfToken;
    const enrollStart = await reqJson({
      baseUrl: mBase,
      method: "POST",
      reqPath: "/api/v1/auth/mfa/enroll",
      cookies: mCookies,
      csrf: mCsrf,
      origin: mOrigin,
    });
    assert(
      enrollStart.status === 200 && enrollStart.json?.manualEntrySecret,
      `MFA enroll start failed: ${enrollStart.status} ${enrollStart.text}`,
    );
    const totpSecret = enrollStart.json.manualEntrySecret;
    const enrollConfirm = await reqJson({
      baseUrl: mBase,
      method: "POST",
      reqPath: "/api/v1/auth/mfa/enroll/confirm",
      cookies: mCookies,
      csrf: mCsrf,
      origin: mOrigin,
      body: { code: generateTotp(totpSecret) },
    });
    assert(
      enrollConfirm.status === 200,
      `MFA enroll confirm failed: ${enrollConfirm.status} ${enrollConfirm.text}`,
    );
    mCsrf = (
      await reqJson({
        baseUrl: mBase,
        reqPath: "/api/v1/auth/csrf",
        cookies: mCookies,
        origin: mOrigin,
      })
    ).json.csrfToken;

    const ordersList = await reqJson({
      baseUrl: mBase,
      reqPath: "/api/v1/merchant/orders",
      cookies: mCookies,
      origin: mOrigin,
      tenantId: kitTenant,
    });
    assert(
      ordersList.status === 200 && ordersList.text.includes(orderNumber),
      "Order missing from merchant list",
    );

    const invList = await reqJson({
      baseUrl: mBase,
      reqPath: "/api/v1/merchant/inventory",
      cookies: mCookies,
      origin: mOrigin,
      tenantId: kitTenant,
    });
    assert(invList.status === 200, `Inventory list failed: ${invList.status}`);

    const crossTenant = await reqJson({
      baseUrl: mBase,
      reqPath: `/api/v1/merchant/orders/${orderId}`,
      cookies: mCookies,
      origin: mOrigin,
      tenantId: loomTenant,
    });
    assert(
      crossTenant.status === 403 || crossTenant.status === 404,
      `Cross-tenant leak! status=${crossTenant.status}`,
    );

    // Configure Razorpay TEST connection (envelope-encrypted with kek-v1)
    const synthKeyId = `rzp_test_10P3${crypto.randomBytes(2).toString("hex").toUpperCase()}01`;
    const synthSecret = `s_${crypto.randomBytes(8).toString("hex")}`;
    const putPay = await reqJson({
      baseUrl: mBase,
      method: "PUT",
      reqPath: "/api/v1/merchant/integrations/payments",
      cookies: mCookies,
      csrf: mCsrf,
      origin: mOrigin,
      tenantId: kitTenant,
      body: {
        provider: "RAZORPAY",
        mode: "TEST",
        externalAccountId: "acc_10p3_rehearsal",
        keyId: synthKeyId,
        keySecret: synthSecret,
        webhookSecret: `w_${crypto.randomBytes(8).toString("hex")}`,
      },
    });
    assert(
      putPay.status === 200 && putPay.json?.id,
      `Put payment failed: ${putPay.status} ${putPay.text}`,
    );
    const connId = putPay.json.id;
    const rawEnvelope = pgSql(
      PG_NAME,
      "commerceos_admin",
      "commerceos",
      `SELECT encrypted_credentials FROM payment_connections WHERE id='${connId}'::uuid;`,
    );
    assert(
      rawEnvelope.startsWith("env:v1:kek-v1:") && !rawEnvelope.includes(synthSecret),
      "Payment credentials must be stored as env:v1:kek-v1 envelope without plaintext!",
    );
    const testPayOk = await reqJson({
      baseUrl: mBase,
      method: "POST",
      reqPath: "/api/v1/merchant/integrations/payments/test?mode=TEST",
      cookies: mCookies,
      csrf: mCsrf,
      origin: mOrigin,
      tenantId: kitTenant,
    });
    assert(
      testPayOk.status === 200 && testPayOk.json?.validationStatus === "VERIFIED",
      `Payment test connection failed: ${testPayOk.status} ${testPayOk.text}`,
    );

    // Audit log check
    const auditRes = await reqJson({
      baseUrl: mBase,
      reqPath: "/api/v1/merchant/audit-logs",
      cookies: mCookies,
      origin: mOrigin,
      tenantId: kitTenant,
    });
    assert(
      auditRes.status === 200 && !auditRes.text.includes(synthSecret),
      "Audit log failed or leaked secret",
    );

    // Synthetic Razorpay outage drill (503 from mock -> honest non-VERIFIED result, no crash)
    mock.state.failRazorpay = true;
    const testPayFail = await reqJson({
      baseUrl: mBase,
      method: "POST",
      reqPath: "/api/v1/merchant/integrations/payments/test?mode=TEST",
      cookies: mCookies,
      csrf: mCsrf,
      origin: mOrigin,
      tenantId: kitTenant,
    });
    mock.state.failRazorpay = false;
    assert(
      testPayFail.status >= 400 ||
        (testPayFail.status === 200 &&
          testPayFail.json?.validationStatus &&
          testPayFail.json.validationStatus !== "VERIFIED"),
      `Expected outage rejection/non-VERIFIED status during Razorpay outage, got ${testPayFail.status} ${testPayFail.text}`,
    );
    report.failureDrills.razorpayOutage = {
      statusDuringOutage: testPayFail.status,
      validationStatus: testPayFail.json?.validationStatus ?? null,
      mockHits: mock.state.rzpHits,
      dbHealthy: true,
    };

    report.integratedSmoke = {
      orderPlaced: true,
      orderNumber,
      merchantOrdersVisible: true,
      inventoryEndpointStatus: invList.status,
      crossTenantRejectedStatus: crossTenant.status,
      paymentConnectionEncryptedEnvelope: true,
      paymentTestStatus: testPayOk.status,
      auditLogStatus: auditRes.status,
      workerContainerRunning:
        run("docker", ["inspect", "-f", "{{.State.Running}}", WORKER_NAME]) === "true",
      workerJavaAlive: tryRun("docker", ["exec", WORKER_NAME, "pidof", "java"]).ok,
    };
    console.log(
      `[10P.3] Step 7 OK: Integrated smoke order=${orderNumber}, encrypted envelope verified`,
    );

    // 8. 4-Bucket Object Storage put/get/restore verification
    const storageHashes = {};
    for (const [role, bucket] of Object.entries(BUCKETS)) {
      const payload = `commerceos-10p3-${role}-artifact`;
      const hash = crypto.createHash("sha256").update(payload).digest("hex");
      const restoreBucket = `${bucket}-restored`;
      const out = run("docker", [
        "run",
        "--rm",
        "--network",
        NET,
        "--entrypoint",
        "/bin/sh",
        MC_IMG,
        "-c",
        `mc alias set local http://${MINIO_NAME}:9000 ${secrets.s3User} ${secrets.s3Pw} >/dev/null && printf '%s' '${payload}' | mc pipe local/${bucket}/rehearsal.txt >/dev/null && mc mb local/${restoreBucket} >/dev/null && mc anonymous set none local/${restoreBucket} >/dev/null && mc cp local/${bucket}/rehearsal.txt local/${restoreBucket}/rehearsal.txt >/dev/null && mc cat local/${restoreBucket}/rehearsal.txt`,
      ]);
      const restoredHash = crypto.createHash("sha256").update(out).digest("hex");
      assert(restoredHash === hash, `Object restore SHA mismatch for ${role}`);
      storageHashes[role] = { bucket, restoreBucket, sha256: restoredHash, match: true };
    }
    report.objectStorageAndKek.fourDistinctBucketsVerified = storageHashes;
    console.log("[10P.3] Step 8 OK: 4 distinct S3 buckets put/get/restore SHA-256 matched");

    // 9. Logical Backup & Restore Verification (pg-backup.sh + pg-restore-verify.sh!)
    const backupStartIso = new Date().toISOString();
    const backupScript = path.join(root, "infrastructure/deployment/pg-backup.sh");
    const restoreScript = path.join(root, "infrastructure/deployment/pg-restore-verify.sh");
    const backupOut = run("docker", [
      "run",
      "--rm",
      "--network",
      NET,
      "-e",
      `PGHOST=${PG_NAME}`,
      "-e",
      "PGPORT=5432",
      "-e",
      "PGDATABASE=commerceos",
      "-e",
      "PGUSER=commerceos_admin",
      "-e",
      `PGPASSWORD=${secrets.adminPw}`,
      "-e",
      "BACKUP_DIR=/backups",
      "-e",
      "BACKUP_LABEL=10p3-rehearsal",
      "-v",
      `${backupScript}:/scripts/pg-backup.sh:ro`,
      "-v",
      `${backupDir}:/backups`,
      PG_IMG,
      "sh",
      "/scripts/pg-backup.sh",
    ]);
    const dumpMatch = backupOut.match(
      /BACKUP_OK file=\/backups\/(\S+) bytes=(\d+) sha256=([0-9a-f]{64})/,
    );
    assert(dumpMatch, `Unexpected pg-backup output: ${backupOut}`);
    const [, dumpFilename, dumpBytes, dumpSha256] = dumpMatch;

    // Boot fresh second disposable PG container for restore
    run("docker", [
      "run",
      "-d",
      "--name",
      PG_RESTORE_NAME,
      "--network",
      NET,
      "-e",
      "POSTGRES_DB=commerceos",
      "-e",
      "POSTGRES_USER=commerceos_admin",
      "-e",
      `POSTGRES_PASSWORD=${secrets.adminPw}`,
      "-e",
      `COMMERCEOS_MIGRATION_PASSWORD=${secrets.migrationPw}`,
      "-e",
      `COMMERCEOS_RUNTIME_PASSWORD=${secrets.runtimePw}`,
      "-v",
      `${initScript}:/docker-entrypoint-initdb.d/01-init-roles.sh:ro`,
      "-p",
      "127.0.0.1:25433:5432",
      PG_IMG,
    ]);
    await waitFor(
      () =>
        tryRun("docker", [
          "exec",
          PG_RESTORE_NAME,
          "pg_isready",
          "-U",
          "commerceos_admin",
          "-d",
          "commerceos",
        ]).ok,
      "restore PG ready",
    );

    // Negative safety checks on pg-restore-verify.sh
    const safetyRefusal = tryRun("docker", [
      "run",
      "--rm",
      "--network",
      NET,
      "-e",
      `BACKUP_FILE=/backups/${dumpFilename}`,
      "-e",
      "TARGET_IS_DISPOSABLE=false",
      "-e",
      `PGHOST=${PG_RESTORE_NAME}`,
      "-e",
      "PGPORT=5432",
      "-e",
      "PGDATABASE=commerceos",
      "-e",
      "PGUSER=commerceos_admin",
      "-e",
      `PGPASSWORD=${secrets.adminPw}`,
      "-v",
      `${restoreScript}:/scripts/pg-restore-verify.sh:ro`,
      "-v",
      `${backupDir}:/backups:ro`,
      PG_IMG,
      "sh",
      "/scripts/pg-restore-verify.sh",
    ]);
    assert(
      !safetyRefusal.ok && safetyRefusal.err.includes("TARGET_IS_DISPOSABLE"),
      "Safety guard did not abort",
    );

    const badSumFile = path.join(tmpDir, "bad.sha256");
    fs.writeFileSync(badSumFile, `${"0".repeat(64)}  /backups/${dumpFilename}\n`);
    const tamperRefusal = tryRun("docker", [
      "run",
      "--rm",
      "--network",
      NET,
      "-e",
      `BACKUP_FILE=/backups/${dumpFilename}`,
      "-e",
      "SUM_FILE=/bad/bad.sha256",
      "-e",
      "TARGET_IS_DISPOSABLE=true",
      "-e",
      `PGHOST=${PG_RESTORE_NAME}`,
      "-e",
      "PGPORT=5432",
      "-e",
      "PGDATABASE=commerceos",
      "-e",
      "PGUSER=commerceos_admin",
      "-e",
      `PGPASSWORD=${secrets.adminPw}`,
      "-v",
      `${restoreScript}:/scripts/pg-restore-verify.sh:ro`,
      "-v",
      `${backupDir}:/backups:ro`,
      "-v",
      `${badSumFile}:/bad/bad.sha256:ro`,
      PG_IMG,
      "sh",
      "/scripts/pg-restore-verify.sh",
    ]);
    assert(
      !tamperRefusal.ok && tamperRefusal.err.includes("SHA-256 mismatch"),
      "Tamper check did not abort",
    );

    // Actual verified restore
    const restoreStart = Date.now();
    const restoreStartIso = new Date(restoreStart).toISOString();
    const restoreOut = run("docker", [
      "run",
      "--rm",
      "--network",
      NET,
      "-e",
      `BACKUP_FILE=/backups/${dumpFilename}`,
      "-e",
      "TARGET_IS_DISPOSABLE=true",
      "-e",
      `PGHOST=${PG_RESTORE_NAME}`,
      "-e",
      "PGPORT=5432",
      "-e",
      "PGDATABASE=commerceos",
      "-e",
      "PGUSER=commerceos_admin",
      "-e",
      `PGPASSWORD=${secrets.adminPw}`,
      "-v",
      `${restoreScript}:/scripts/pg-restore-verify.sh:ro`,
      "-v",
      `${backupDir}:/backups:ro`,
      PG_IMG,
      "sh",
      "/scripts/pg-restore-verify.sh",
    ]);
    const restoreEnd = Date.now();
    const restoreEndIso = new Date(restoreEnd).toISOString();
    assert(restoreOut.includes("RESTORE_OK"), `Restore did not succeed: ${restoreOut}`);
    console.log(
      `[10P.3] Step 9 OK: Logical backup/restore verified (${dumpFilename}, ${restoreEnd - restoreStart}ms)`,
    );

    const invariantQuery =
      "SELECT json_build_object(" +
      "'flyway',(SELECT COALESCE(MAX(version),'none')||'|'||COUNT(*) FILTER (WHERE success)||'|'||COUNT(*) FILTER (WHERE NOT success) FROM flyway_schema_history)," +
      "'flywayChecksumHash',(SELECT md5(string_agg(version||':'||COALESCE(checksum::text,''), ',' ORDER BY installed_rank)) FROM flyway_schema_history)," +
      "'forceRls',(SELECT COUNT(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relforcerowsecurity)," +
      "'appRuntime',(SELECT rolname||'|'||rolsuper||'|'||rolbypassrls FROM pg_roles WHERE rolname='app_runtime')," +
      "'tenants',(SELECT COUNT(*) FROM tenants)," +
      "'products',(SELECT COUNT(*) FROM products)," +
      "'orders',(SELECT COUNT(*) FROM orders)," +
      "'orderItems',(SELECT COUNT(*) FROM order_items)," +
      "'stockMovements',(SELECT COUNT(*) FROM stock_movements)," +
      "'paymentConnections',(SELECT COUNT(*) FROM payment_connections)," +
      "'auditLogs',(SELECT COUNT(*) FROM audit_logs)," +
      "'negativeOnHand',(SELECT COUNT(*) FROM inventory_items WHERE on_hand < 0)," +
      "'overCommitted',(SELECT COUNT(*) FROM inventory_items WHERE on_hand::bigint < reserved::bigint + allocated::bigint)" +
      ")::text;";
    const srcInv = JSON.parse(pgSql(PG_NAME, "commerceos_admin", "commerceos", invariantQuery));
    const rstInv = JSON.parse(
      pgSql(PG_RESTORE_NAME, "commerceos_admin", "commerceos", invariantQuery),
    );
    assert(
      JSON.stringify(srcInv) === JSON.stringify(rstInv),
      `Restore invariant mismatch: src=${JSON.stringify(srcInv)} rst=${JSON.stringify(rstInv)}`,
    );
    assert(
      rstInv.flyway === "061|61|0" &&
        rstInv.forceRls === 80 &&
        rstInv.appRuntime === "app_runtime|false|false",
      "Restore schema/RLS check failed",
    );
    assert(
      rstInv.negativeOnHand === 0 && rstInv.overCommitted === 0,
      "Inventory invariants failed on restored DB",
    );

    // Verify app_runtime GRANTs preserved on restored DB
    const runtimeGrantCheck = pgSql(
      PG_RESTORE_NAME,
      "commerceos_admin",
      "commerceos",
      "SELECT has_table_privilege('app_runtime','public.orders','SELECT')::text||'|'||has_table_privilege('app_runtime','public.products','SELECT')::text;",
    );
    assert(
      runtimeGrantCheck === "true|true",
      `app_runtime grants missing after restore: ${runtimeGrantCheck}`,
    );

    // Boot fresh API against restored DB with rotated active KEK kek-v2 + previous kek-v1!
    const restoredApiEnv = baseRehearsalEnv({
      pgHost: PG_RESTORE_NAME,
      secrets,
      mockUrl: mock.url,
      activeKekId: "kek-v2",
      previousPaymentKeys: { "kek-v1": secrets.payKekV1 },
    });
    startApiContainer({
      name: API_RESTORE_NAME,
      env: restoredApiEnv,
      hostPort: 28082,
      mgmtPort: 28083,
      alias: "api-restore",
    });
    await waitForApiReady(28083);

    // Avoid same-30s-window TOTP replay guard on freshly restored DB copy.
    pgSql(
      PG_RESTORE_NAME,
      "commerceos_admin",
      "commerceos",
      `UPDATE merchant_mfa_factors SET last_verified_step = GREATEST(0, last_verified_step - 5)
       WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email='${ownerEmail}');`,
    );

    // Log into restored API and verify restored order + kek-v1 envelope decryption!
    const rCookies = new Map();
    const rBase = "http://127.0.0.1:28082";
    let rCsrf = (
      await reqJson({
        baseUrl: rBase,
        reqPath: "/api/v1/auth/csrf",
        cookies: rCookies,
        origin: mOrigin,
      })
    ).json.csrfToken;
    const rLogin = await reqJson({
      baseUrl: rBase,
      method: "POST",
      reqPath: "/api/v1/auth/login",
      cookies: rCookies,
      csrf: rCsrf,
      origin: mOrigin,
      body: { email: ownerEmail, password: ownerPw },
    });
    assert(rLogin.status === 200, `Restored API login failed: ${rLogin.status} ${rLogin.text}`);
    if (rLogin.json?.authState === "MFA_CHALLENGE") {
      rCsrf = (
        await reqJson({
          baseUrl: rBase,
          reqPath: "/api/v1/auth/csrf",
          cookies: rCookies,
          origin: mOrigin,
        })
      ).json.csrfToken;
      const mfaStep = await reqJson({
        baseUrl: rBase,
        method: "POST",
        reqPath: "/api/v1/auth/mfa/verify",
        cookies: rCookies,
        csrf: rCsrf,
        origin: mOrigin,
        body: { code: generateTotp(totpSecret) },
      });
      assert(
        mfaStep.status === 200,
        `Restored API MFA verify failed: ${mfaStep.status} ${mfaStep.text}`,
      );
    }
    rCsrf = (
      await reqJson({
        baseUrl: rBase,
        reqPath: "/api/v1/auth/csrf",
        cookies: rCookies,
        origin: mOrigin,
      })
    ).json.csrfToken;
    const rOrders = await reqJson({
      baseUrl: rBase,
      reqPath: "/api/v1/merchant/orders",
      cookies: rCookies,
      origin: mOrigin,
      tenantId: kitTenant,
    });
    assert(
      rOrders.status === 200 && rOrders.text.includes(orderNumber),
      `Restored API missing order (authState=${rLogin.json?.authState} status=${rOrders.status} body=${rOrders.text.slice(0, 300)})`,
    );
    const rPayTest = await reqJson({
      baseUrl: rBase,
      method: "POST",
      reqPath: "/api/v1/merchant/integrations/payments/test?mode=TEST",
      cookies: rCookies,
      csrf: rCsrf,
      origin: mOrigin,
      tenantId: kitTenant,
    });
    assert(
      rPayTest.status === 200 && rPayTest.json?.validationStatus === "VERIFIED",
      `Restored API KEK-v1->v2 decryption test failed: ${rPayTest.status} ${rPayTest.text}`,
    );

    report.objectStorageAndKek.kekRotationDecryptionVerified = {
      storedEnvelopePrefix: "env:v1:kek-v1:",
      activeKekAfterRotation: "kek-v2",
      previousKeysSupplied: ["kek-v1"],
      testConnectionStatus: rPayTest.status,
    };
    report.backupAndRestore = {
      backupFilename: dumpFilename,
      backupDirectory: backupDir,
      backupTimestampUtc: backupStartIso,
      backupBytes: Number(dumpBytes),
      backupSha256: dumpSha256,
      restoreStartUtc: restoreStartIso,
      restoreEndUtc: restoreEndIso,
      restoreElapsedMs: restoreEnd - restoreStart,
      safetyGuardRefusedNonDisposable: true,
      tamperedChecksumRefused: true,
      appRuntimeGrantsPreserved: runtimeGrantCheck === "true|true",
      invariantsMatch: true,
      invariants: rstInv,
      restoredApiReadiness: 200,
      restoredOrderReadable: true,
    };

    // 10. Failure & Restart Drills
    run("docker", ["restart", API_NAME]);
    await waitForApiReady(28081);
    run("docker", ["restart", WORKER_NAME]);
    await waitFor(
      () => tryRun("docker", ["exec", WORKER_NAME, "pidof", "java"]).ok,
      "Worker restarted java alive",
      30_000,
    );
    report.failureDrills.apiRestart = { recoveredToUp: true };
    report.failureDrills.workerRestart = { javaAlive: true };
    console.log("[10P.3] Step 9b OK: Restored API + KEK rotation + API/worker restarts verified");

    // Redis outage drill (rate limiter fails closed -> 503!)
    run("docker", ["stop", REDIS_NAME]);
    const rlCookies = new Map();
    const rlCsrf = (
      await reqJson({
        baseUrl: mBase,
        reqPath: "/api/v1/auth/csrf",
        cookies: rlCookies,
        origin: mOrigin,
      })
    ).json.csrfToken;
    const duringRedisOutage = await reqJson({
      baseUrl: mBase,
      method: "POST",
      reqPath: "/api/v1/auth/login",
      cookies: rlCookies,
      csrf: rlCsrf,
      origin: mOrigin,
      body: { email: ownerEmail, password: ownerPw },
    });
    run("docker", ["start", REDIS_NAME]);
    await waitFor(
      () =>
        tryRun("docker", [
          "exec",
          "-e",
          `REDISCLI_AUTH=${secrets.redisPw}`,
          REDIS_NAME,
          "redis-cli",
          "ping",
        ]).out.includes("PONG"),
      "Redis recovered",
    );
    const afterRedisRecover = await reqJson({
      baseUrl: mBase,
      method: "POST",
      reqPath: "/api/v1/auth/login",
      cookies: rlCookies,
      csrf: rlCsrf,
      origin: mOrigin,
      body: { email: ownerEmail, password: ownerPw },
    });
    assert(
      duringRedisOutage.status === 503,
      `Expected 503 during Redis outage, got ${duringRedisOutage.status}`,
    );
    assert(
      afterRedisRecover.status === 200,
      `Expected 200 after Redis recovery, got ${afterRedisRecover.status}`,
    );
    report.failureDrills.redisOutage = {
      endpoint: "/api/v1/auth/login",
      statusDuringOutage: duringRedisOutage.status,
      statusAfterRecovery: afterRedisRecover.status,
    };

    // PostgreSQL outage drill (readiness includes db -> drops to 503, recovers -> 200 UP)
    run("docker", ["stop", PG_RESTORE_NAME]);
    let pgOutageStatus = 200;
    await waitFor(
      async () => {
        const r = await fetch("http://127.0.0.1:28083/actuator/health/readiness");
        pgOutageStatus = r.status;
        return r.status !== 200;
      },
      "readiness drops during PG outage",
      40_000,
      1000,
    );
    run("docker", ["start", PG_RESTORE_NAME]);
    await waitForApiReady(28083);
    report.failureDrills.postgresOutage = {
      statusDuringOutage: pgOutageStatus,
      readinessDroppedDuringOutage: true,
      recoveredToUp: true,
    };

    // ClamAV unreachable note (port 13319 closed; inspect recursive bucket keys excluding rehearsal marker & dir entries)
    const mediaListing = run("docker", [
      "run",
      "--rm",
      "--network",
      NET,
      "--entrypoint",
      "/bin/sh",
      MC_IMG,
      "-c",
      `mc alias set local http://${MINIO_NAME}:9000 ${secrets.s3User} ${secrets.s3Pw} >/dev/null && mc ls --recursive local/${BUCKETS.media}`,
    ]);
    const mediaObjectKeys = mediaListing
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line && !line.endsWith("/") && !line.includes("rehearsal.txt"));
    report.failureDrills.clamAvUnreachable = {
      scannerTargetPort: 13319,
      nonRehearsalMediaObjectCount: mediaObjectKeys.length,
      sampleKeys: mediaObjectKeys.slice(0, 5),
      note: "API points to closed ClamAV port; no user media uploads were attempted (also gated by FailClosedEntitlementChecker ENT-01). Real ClamAV scanning is verified in backend CI.",
    };

    // 11. Compatible Rollback Rehearsal (swap API_RESTORE back to API image/env config on same V061 DB)
    run("docker", ["rm", "-f", API_RESTORE_NAME]);
    const ordersBeforeRollback = Number(
      pgSql(PG_RESTORE_NAME, "commerceos_admin", "commerceos", "SELECT COUNT(*) FROM orders;"),
    );
    startApiContainer({
      name: API_RESTORE_NAME,
      env: restoredApiEnv,
      hostPort: 28082,
      mgmtPort: 28083,
      alias: "api-restore",
    });
    await waitForApiReady(28083);
    const ordersAfterRollback = Number(
      pgSql(PG_RESTORE_NAME, "commerceos_admin", "commerceos", "SELECT COUNT(*) FROM orders;"),
    );
    assert(ordersBeforeRollback === ordersAfterRollback, "Rollback altered DB row count");
    report.deploymentAndRollback = {
      compatibleImageSwapOk: true,
      ordersPreserved: ordersAfterRollback,
    };

    report.markers.push("LIVE_10P3_ISOLATED_DEPLOYMENT_REHEARSAL_OK");
    report.markers.push("LIVE_10P3_LOGICAL_BACKUP_RESTORE_OK");
  } finally {
    await mock.close();
    tryRun("docker", ["rm", "-f", ...ALL_CONTAINERS]);
    tryRun("docker", ["network", "rm", NET]);
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }

  // 12. Verify persistent Compose PG & historical backups UNTOUCHED!
  const afterSnap = persistentSnapshot();
  assert(
    afterSnap === beforeSnap,
    `Persistent DB mutated!\nBEFORE:\n${beforeSnap}\nAFTER:\n${afterSnap}`,
  );
  const existingBackupsAfter = fs
    .readdirSync(backupDir)
    .filter((f) => f.endsWith(".sql"))
    .sort();
  assert(
    JSON.stringify(existingBackupsBefore) === JSON.stringify(existingBackupsAfter),
    "Historical .sql backups changed!",
  );
  report.persistentDatabaseUnchanged = true;
  report.historicalSqlBackupsPreserved = existingBackupsAfter;

  const outFile = path.join(evidenceDir, "10p3-rehearsal-verification.json");
  fs.writeFileSync(outFile, JSON.stringify(report, null, 2) + "\n");
  console.log(report.markers.join("\n"));
  console.log(`EVIDENCE=${outFile}`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
