import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(__dirname, "../../..");
const evidenceDir = path.join(root, "docs/evidence/phase-10p");
const backendJar = path.join(root, "apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar");
const initScript = path.join(root, "infrastructure/docker/postgres/01-init-roles.sh");
const caddyRehearsal = path.join(root, "infrastructure/deployment/Caddyfile.rehearsal");
const alertsPath = path.join(root, "infrastructure/monitoring/alerts.yml");

const NET = "cos-10p4a5-net";
const PG_NAME = "cos-10p4a5-pg";
const REDIS_NAME = "cos-10p4a5-redis";
const API_NAME = "cos-10p4a5-api";
const WORKER_NAME = "cos-10p4a5-worker";
const MERCHANT_NAME = "cos-10p4a5-merchant";
const CADDY_NAME = "cos-10p4a5-caddy";
const ALL = [CADDY_NAME, MERCHANT_NAME, WORKER_NAME, API_NAME, REDIS_NAME, PG_NAME];

const PG_IMG = "postgres:16.15-alpine";
const REDIS_IMG = "redis:7.4.12-alpine";
const JAVA_IMG = "eclipse-temurin:21.0.13.1_2-jdk-alpine-3.23";
const CADDY_IMG = "caddy:2.11.9-alpine";
const MERCHANT_IMG = "commerceos-merchant-dashboard:local";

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

function tryRun(cmd, args) {
  try {
    return { ok: true, out: run(cmd, args), err: "" };
  } catch (e) {
    return { ok: false, out: String(e.stdout ?? ""), err: String(e.stderr ?? "") };
  }
}

async function waitFor(fn, label, timeoutMs = 120_000, intervalMs = 1500) {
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
  throw new Error(`Timed out waiting for ${label}: ${lastErr?.message ?? "false"}`);
}

function httpRequestHost(port, reqPath, host, method = "GET", extraHeaders = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request(
      {
        hostname: "127.0.0.1",
        port,
        path: reqPath,
        method,
        headers: { Host: host, ...extraHeaders },
        timeout: 5000,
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
    req.on("timeout", () => req.destroy(new Error("timeout")));
    req.on("error", reject);
    req.end();
  });
}

function dockerEnvArgs(envObj) {
  const args = [];
  for (const [k, v] of Object.entries(envObj)) args.push("-e", `${k}=${v}`);
  return args;
}

function hasForbiddenLabel(promText) {
  const forbidden = /(tenant_id|order_id|customer_id|email|session_id|secret|token|signed_url)=/i;
  return forbidden.test(promText);
}

async function main() {
  assert(fs.existsSync(backendJar), `Missing JAR: ${backendJar}`);
  assert(fs.existsSync(alertsPath), `Missing alerts file: ${alertsPath}`);
  fs.mkdirSync(evidenceDir, { recursive: true });

  const b64 = () => crypto.randomBytes(32).toString("base64");
  const secrets = {
    adminPw: crypto.randomBytes(16).toString("hex"),
    migPw: crypto.randomBytes(16).toString("hex"),
    rtPw: crypto.randomBytes(16).toString("hex"),
    redisPw: crypto.randomBytes(16).toString("hex"),
    mfaKey: b64(),
    csrfKey: b64(),
    hmacKey: b64(),
    ctrlTok: crypto.randomBytes(24).toString("hex"),
    cursorKey: b64(),
    guestKey: b64(),
    quoteKey: b64(),
    notifKey: b64(),
    payKek: b64(),
    shipKek: b64(),
  };

  const report = {
    phase: "10P.4A.5",
    timestampUtc: new Date().toISOString(),
    caddyImage: CADDY_IMG,
    merchantImage: MERCHANT_IMG,
    migration: {},
    api: {},
    worker: {},
    prometheusAlignment: {},
    edgeExposure: {},
    merchantSpa: {},
    markers: [],
  };

  try {
    tryRun("docker", ["rm", "-f", ...ALL]);
    tryRun("docker", ["network", "rm", NET]);
    run("docker", ["network", "create", NET]);

    // 1. Disposable PostgreSQL & Redis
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
      `COMMERCEOS_MIGRATION_PASSWORD=${secrets.migPw}`,
      "-e",
      `COMMERCEOS_RUNTIME_PASSWORD=${secrets.rtPw}`,
      "-v",
      `${initScript}:/docker-entrypoint-initdb.d/01-init-roles.sh:ro`,
      PG_IMG,
    ]);
    run("docker", [
      "run",
      "-d",
      "--name",
      REDIS_NAME,
      "--network",
      NET,
      REDIS_IMG,
      "redis-server",
      "--requirepass",
      secrets.redisPw,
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
      "PG ready",
    );

    // 2. Deterministic MigrationRunnerMain execution
    const migStart = Date.now();
    run("docker", [
      "run",
      "--rm",
      "--network",
      NET,
      "-v",
      `${backendJar}:/app/app.jar:ro`,
      ...dockerEnvArgs({
        COMMERCEOS_DB_URL: `jdbc:postgresql://${PG_NAME}:5432/commerceos`,
        COMMERCEOS_FLYWAY_USER: "migration_owner",
        COMMERCEOS_FLYWAY_PASSWORD: secrets.migPw,
        COMMERCEOS_MIGRATION_TIMEOUT_SECONDS: "180",
      }),
      JAVA_IMG,
      "java",
      "-Xmx320m",
      "-Dloader.main=com.commerceos.MigrationRunnerMain",
      "-cp",
      "/app/app.jar",
      "org.springframework.boot.loader.launch.PropertiesLauncher",
    ]);
    const migMs = Date.now() - migStart;

    const flywaySnap = run("docker", [
      "exec",
      PG_NAME,
      "psql",
      "-U",
      "commerceos_admin",
      "-d",
      "commerceos",
      "-Atc",
      "SELECT (SELECT max(version) FROM flyway_schema_history WHERE success) || '|' || (SELECT count(*) FROM flyway_schema_history WHERE success) || '|' || (SELECT count(*) FROM flyway_schema_history WHERE NOT success);",
    ]);
    const forceRls = Number(
      run("docker", [
        "exec",
        PG_NAME,
        "psql",
        "-U",
        "commerceos_admin",
        "-d",
        "commerceos",
        "-Atc",
        "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relrowsecurity AND c.relforcerowsecurity;",
      ]),
    );
    const rtRole = run("docker", [
      "exec",
      PG_NAME,
      "psql",
      "-U",
      "commerceos_admin",
      "-d",
      "commerceos",
      "-Atc",
      "SELECT rolname || '|' || rolsuper || '|' || rolbypassrls FROM pg_roles WHERE rolname='app_runtime';",
    ]);
    assert(flywaySnap === "061|61|0", `Unexpected flyway state: ${flywaySnap}`);
    assert(forceRls === 80, `Expected 80 FORCE RLS tables, got ${forceRls}`);
    assert(rtRole === "app_runtime|false|false", `Unsafe app_runtime flags: ${rtRole}`);
    report.migration = {
      exitCode: 0,
      wallMs: migMs,
      flyway: flywaySnap,
      forceRlsTables: forceRls,
      appRuntimeRole: rtRole,
    };

    // 3. Boot API, Worker, hardened nginx merchant-dashboard, and Caddy 2.11.9 edge
    const commonEnv = {
      COMMERCEOS_DB_URL: `jdbc:postgresql://${PG_NAME}:5432/commerceos`,
      COMMERCEOS_DB_USERNAME: "app_runtime",
      COMMERCEOS_DB_PASSWORD: secrets.rtPw,
      COMMERCEOS_FLYWAY_ENABLED: "false",
      COMMERCEOS_REDIS_HOST: REDIS_NAME,
      COMMERCEOS_REDIS_PORT: "6379",
      COMMERCEOS_REDIS_PASSWORD: secrets.redisPw,
      COMMERCEOS_S3_ENDPOINT: "http://127.0.0.1:19000",
      COMMERCEOS_S3_REGION: "ap-south-1",
      COMMERCEOS_S3_ACCESS_KEY: "a".repeat(12),
      COMMERCEOS_S3_SECRET_KEY: "b".repeat(16),
      COMMERCEOS_S3_BUCKET_QUARANTINE: "q-bucket",
      COMMERCEOS_S3_BUCKET_MEDIA: "m-bucket",
      COMMERCEOS_S3_BUCKET_DOCUMENTS: "d-bucket",
      COMMERCEOS_S3_BUCKET_EXPORTS: "e-bucket",
      COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.local",
      COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: secrets.hmacKey,
      COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN: secrets.ctrlTok,
      COMMERCEOS_TENANCY_SEED_DEMO_TENANTS: "false",
      COMMERCEOS_CATALOG_SEED_DEMO_CATALOG: "false",
      COMMERCEOS_STOREFRONT_SEED_DEMO_STOREFRONT: "false",
      COMMERCEOS_AUTH_MFA_KEY: secrets.mfaKey,
      COMMERCEOS_AUTH_CSRF_KEY: secrets.csrfKey,
      COMMERCEOS_CATALOG_CURSOR_HMAC_KEY: secrets.cursorKey,
      COMMERCEOS_ORDERS_GUEST_HMAC_KEY: secrets.guestKey,
      COMMERCEOS_CHECKOUT_QUOTE_HMAC_KEY: secrets.quoteKey,
      COMMERCEOS_NOTIFICATIONS_HMAC_KEY: secrets.notifKey,
      COMMERCEOS_PAYMENTS_KEK_KEY: secrets.payKek,
      COMMERCEOS_SHIPPING_KEK_KEY: secrets.shipKek,
    };

    run("docker", [
      "run",
      "-d",
      "--name",
      API_NAME,
      "--network",
      NET,
      "--network-alias",
      "api",
      "-v",
      `${backendJar}:/app/app.jar:ro`,
      "-p",
      "127.0.0.1:28280:8080",
      "-p",
      "127.0.0.1:28281:8081",
      ...dockerEnvArgs({
        ...commonEnv,
        SPRING_PROFILES_ACTIVE: "local,api",
        MANAGEMENT_SERVER_PORT: "8081",
        MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE: "health,metrics,prometheus",
        MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS: "never",
        MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED: "true",
        MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE: "readinessState,db",
        COMMERCEOS_TENANCY_MERCHANT_ORIGIN: "http://app.commerceos.local:28288",
        SPRING_APPLICATION_JSON: JSON.stringify({
          management: {
            metrics: {
              distribution: {
                "percentiles-histogram": {
                  "http.server.requests": true,
                },
              },
            },
          },
          commerceos: {
            auth: {
              "trusted-origins": {
                merchant: ["http://app.commerceos.local:28288"],
              },
            },
          },
        }),
      }),
      JAVA_IMG,
      "java",
      "-Xmx448m",
      "-jar",
      "/app/app.jar",
    ]);

    run("docker", [
      "run",
      "-d",
      "--name",
      WORKER_NAME,
      "--network",
      NET,
      "--network-alias",
      "worker",
      "-v",
      `${backendJar}:/app/app.jar:ro`,
      "-p",
      "127.0.0.1:28282:8082",
      ...dockerEnvArgs({
        ...commonEnv,
        SPRING_PROFILES_ACTIVE: "local,worker",
        COMMERCEOS_WORKER_MANAGEMENT_PORT: "8082",
        COMMERCEOS_WORKER_OUTBOX_POLL_DELAY_MS: "2000",
        COMMERCEOS_ANALYTICS_POLL_DELAY_MS: "2000",
      }),
      JAVA_IMG,
      "java",
      "-Xmx384m",
      "-jar",
      "/app/app.jar",
    ]);

    const merchantUid = run("docker", ["run", "--rm", "--entrypoint", "id", MERCHANT_IMG, "-u"]);
    assert(merchantUid === "1001", `Merchant image UID must be 1001, got ${merchantUid}`);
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
      `${caddyRehearsal}:/etc/caddy/Caddyfile:ro`,
      "-p",
      "127.0.0.1:28288:8080",
      CADDY_IMG,
    ]);

    await waitFor(
      async () => (await fetch("http://127.0.0.1:28281/actuator/health/readiness")).status === 200,
      "API readiness 200",
    );
    await waitFor(async () => {
      const r = await fetch("http://127.0.0.1:28282/healthz");
      if (r.status !== 200) return false;
      const j = await r.json();
      return j?.status === "UP" && (j?.loops?.outbox ?? 0) > 0;
    }, "Worker /healthz UP with outbox heartbeat");
    await waitFor(
      async () => (await httpRequestHost(28288, "/healthz", "app.commerceos.local")).status === 200,
      "Merchant SPA via Caddy ready",
      30_000,
      1000,
    );

    // 4. API & Worker health + Prometheus scrape alignment with alerts.yml
    const edgeCsrf = await httpRequestHost(
      28288,
      "/api/v1/auth/csrf",
      "app.commerceos.local",
      "GET",
      {
        Origin: "http://app.commerceos.local:28288",
      },
    );
    assert(
      edgeCsrf.status === 200,
      `Edge /api/v1/auth/csrf status=${edgeCsrf.status} body=${edgeCsrf.text}`,
    );

    const apiLive = await fetch("http://127.0.0.1:28281/actuator/health/liveness");
    const apiReady = await fetch("http://127.0.0.1:28281/actuator/health/readiness");
    const apiPromRes = await fetch("http://127.0.0.1:28281/actuator/prometheus");
    const apiProm = await apiPromRes.text();
    const appPortProm = await fetch("http://127.0.0.1:28280/actuator/prometheus");
    assert(apiLive.status === 200 && apiReady.status === 200, "API probes not 200");
    assert(apiPromRes.status === 200, `API /actuator/prometheus status=${apiPromRes.status}`);
    assert(
      appPortProm.status === 401 || appPortProm.status === 403 || appPortProm.status === 404,
      `App port leaked prometheus: ${appPortProm.status}`,
    );
    assert(!hasForbiddenLabel(apiProm), "Forbidden label in API metrics");

    const wHealthRes = await fetch("http://127.0.0.1:28282/healthz");
    const wHealth = await wHealthRes.json();
    const wPromRes = await fetch("http://127.0.0.1:28282/metrics");
    const wProm = await wPromRes.text();
    assert(wHealthRes.status === 200 && wHealth.status === "UP", "Worker healthz not UP");
    assert(wPromRes.status === 200, `Worker /metrics status=${wPromRes.status}`);
    assert(!hasForbiddenLabel(wProm), "Forbidden label in worker metrics");

    const alertsText = fs.readFileSync(alertsPath, "utf8");
    const alwaysEmittedAlertMetrics = [
      "http_server_requests_seconds_count",
      "http_server_requests_seconds_bucket",
      "hikaricp_connections_active",
      "hikaricp_connections_max",
      "commerceos_worker_last_success_epoch_seconds",
      "commerceos_worker_cycles_total",
      "commerceos_analytics_last_success_epoch_seconds",
      "commerceos_retention_last_success_epoch_seconds",
    ];
    const combinedProm = `${apiProm}\n${wProm}`;
    for (const m of alwaysEmittedAlertMetrics) {
      assert(alertsText.includes(m), `alerts.yml missing expected metric ${m}`);
      assert(combinedProm.includes(m), `Live scrape missing alert metric ${m}`);
    }
    const eventOrExternalMetrics = [
      "commerceos_payments_reconciliation_oldest_webhook_age_seconds",
      "commerceos_payments_refunds_backlog_exceptions",
      "commerceos_payments_refunds_backlog_ambiguous",
      "commerceos_notifications_dead_letter_total",
      "commerceos_exports_jobs_failed_total",
      "commerceos_backup_last_success_epoch_seconds",
      "probe_ssl_earliest_cert_expiry",
    ];

    report.api = {
      livenessStatus: apiLive.status,
      readinessStatus: apiReady.status,
      prometheusStatus: apiPromRes.status,
      appPortPrometheusDeniedStatus: appPortProm.status,
      forbiddenLabelsFound: false,
    };
    report.worker = {
      healthzStatus: wHealthRes.status,
      healthzBodyStatus: wHealth.status,
      loops: wHealth.loops,
      prometheusStatus: wPromRes.status,
      forbiddenLabelsFound: false,
    };
    report.prometheusAlignment = {
      verifiedAlwaysEmittedMetrics: alwaysEmittedAlertMetrics,
      deferredEventOrExternalMetrics: eventOrExternalMetrics,
    };

    // 5. Edge blocking & merchant SPA headers through Caddy 2.11.9
    const blockedPaths = [
      "/actuator/health",
      "/actuator/prometheus",
      "/actuator/metrics",
      "/internal/domains/tls-eligible",
      "/v3/api-docs",
    ];
    const blockedResults = {};
    for (const bp of blockedPaths) {
      const r = await httpRequestHost(28288, bp, "app.commerceos.local");
      assert(r.status === 404, `Edge leaked ${bp}: HTTP ${r.status}`);
      blockedResults[bp] = r.status;
    }
    const spaRes = await httpRequestHost(28288, "/orders", "app.commerceos.local", "HEAD");
    assert(spaRes.status === 200, `Merchant SPA /orders HEAD status=${spaRes.status}`);
    assert(
      String(spaRes.headers["x-frame-options"] ?? "").toUpperCase() === "DENY",
      `Missing X-Frame-Options: DENY on SPA`,
    );
    assert(
      String(spaRes.headers["cache-control"] ?? "").includes("no-store"),
      `Missing no-store Cache-Control on SPA`,
    );
    report.edgeExposure = {
      blockedPaths: blockedResults,
      csrfProxyStatus: edgeCsrf.status,
    };
    report.merchantSpa = {
      uid: merchantUid,
      capDropAll: true,
      noNewPrivileges: true,
      spaOrdersHeadStatus: spaRes.status,
      xFrameOptions: spaRes.headers["x-frame-options"],
      cacheControl: spaRes.headers["cache-control"],
    };

    report.markers.push("LIVE_10P4A5_INTEGRATED_STACK_OK");
    report.markers.push("PHASE_10P4A_ENGINEERING_PREPARATION_VERIFIED");
  } finally {
    tryRun("docker", ["rm", "-f", ...ALL]);
    tryRun("docker", ["network", "rm", NET]);
  }

  const outFile = path.join(evidenceDir, "10p4a5-integrated-verification.json");
  fs.writeFileSync(outFile, JSON.stringify(report, null, 2) + "\n");
  console.log(report.markers.join("\n"));
  console.log(`EVIDENCE=${outFile}`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
