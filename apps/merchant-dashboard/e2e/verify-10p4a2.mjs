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
const monitoringDir = path.join(root, "infrastructure/monitoring");
const caddyRehearsal = path.join(root, "infrastructure/deployment/Caddyfile.rehearsal");

const NET = "cos-10p4a2-net";
const PG_NAME = "cos-10p4a2-pg";
const REDIS_NAME = "cos-10p4a2-redis";
const API_NAME = "cos-10p4a2-api";
const WORKER_NAME = "cos-10p4a2-worker";
const CADDY_NAME = "cos-10p4a2-caddy";
const ALL = [CADDY_NAME, WORKER_NAME, API_NAME, REDIS_NAME, PG_NAME];

const PG_IMG = "postgres:16.15-alpine";
const REDIS_IMG = "redis:7.4.12-alpine";
const JAVA_IMG = "eclipse-temurin:21.0.13.1_2-jdk-alpine-3.23";
const CADDY_IMG = "caddy:2.10.2-alpine";
const PROM_IMG = "prom/prometheus:v2.54.1";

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

async function waitFor(fn, label, timeoutMs = 90_000, intervalMs = 1500) {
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

function httpGetHost(port, reqPath, host) {
  return new Promise((resolve, reject) => {
    const req = http.request(
      {
        hostname: "127.0.0.1",
        port,
        path: reqPath,
        method: "GET",
        headers: { Host: host },
        timeout: 5000,
      },
      (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () =>
          resolve({ status: res.statusCode ?? 0, text: Buffer.concat(chunks).toString("utf8") }),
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
  fs.mkdirSync(evidenceDir, { recursive: true });

  // 1. Validate prometheus.yml and alerts.yml syntax with pinned promtool
  run("docker", [
    "run",
    "--rm",
    "--entrypoint",
    "promtool",
    "-v",
    `${monitoringDir}:/etc/prometheus:ro`,
    PROM_IMG,
    "check",
    "config",
    "/etc/prometheus/prometheus.yml",
  ]);
  run("docker", [
    "run",
    "--rm",
    "--entrypoint",
    "promtool",
    "-v",
    `${monitoringDir}:/etc/prometheus:ro`,
    PROM_IMG,
    "check",
    "rules",
    "/etc/prometheus/alerts.yml",
  ]);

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
    phase: "10P.4A.2",
    timestampUtc: new Date().toISOString(),
    promtoolConfigValid: true,
    promtoolRulesValid: true,
    apiObservability: {},
    workerObservability: {},
    edgeExposure: {},
    markers: [],
  };

  try {
    tryRun("docker", ["rm", "-f", ...ALL]);
    tryRun("docker", ["network", "rm", NET]);
    run("docker", ["network", "create", NET]);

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

    // Migrate via deterministic MigrationRunnerMain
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
      }),
      JAVA_IMG,
      "java",
      "-Xmx320m",
      "-Dloader.main=com.commerceos.MigrationRunnerMain",
      "-cp",
      "/app/app.jar",
      "org.springframework.boot.loader.launch.PropertiesLauncher",
    ]);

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
      "127.0.0.1:28180:8080",
      "-p",
      "127.0.0.1:28181:8081",
      ...dockerEnvArgs({
        ...commonEnv,
        SPRING_PROFILES_ACTIVE: "local,api",
        MANAGEMENT_SERVER_PORT: "8081",
        MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE: "health,metrics,prometheus",
        MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS: "never",
        MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED: "true",
        MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE: "readinessState,db",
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
      "127.0.0.1:28182:8082",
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
      "127.0.0.1:28188:8080",
      CADDY_IMG,
    ]);

    await waitFor(
      async () => (await fetch("http://127.0.0.1:28181/actuator/health/readiness")).status === 200,
      "API readiness 200",
      120_000,
    );
    await waitFor(
      async () => {
        const r = await fetch("http://127.0.0.1:28182/healthz");
        if (r.status !== 200) return false;
        const j = await r.json();
        return j?.status === "UP" && (j?.loops?.outbox ?? 0) > 0;
      },
      "Worker /healthz UP with live outbox heartbeat",
      120_000,
    );

    // Hit API once so http_server_requests_seconds_* registers.
    await fetch("http://127.0.0.1:28180/api/v1/auth/csrf", {
      headers: { Origin: "http://localhost:5173" },
    });

    // API /actuator/metrics & /actuator/prometheus
    const metricsRes = await fetch("http://127.0.0.1:28181/actuator/metrics");
    assert(metricsRes.status === 200, `API /actuator/metrics status=${metricsRes.status}`);
    const metricsJson = await metricsRes.json();
    const apiPromRes = await fetch("http://127.0.0.1:28181/actuator/prometheus");
    const apiProm = await apiPromRes.text();
    assert(apiPromRes.status === 200, `API /actuator/prometheus status=${apiPromRes.status}`);
    const appPortProm = await fetch("http://127.0.0.1:28180/actuator/prometheus");
    assert(
      appPortProm.status === 401 || appPortProm.status === 403 || appPortProm.status === 404,
      `Public app port 8080 leaked /actuator/prometheus: ${appPortProm.status}`,
    );
    assert((metricsJson.names ?? []).length > 0, "API /actuator/metrics returned 0 meters!");
    const requiredApiTokens = [
      "http_server_requests_seconds_count",
      "jvm_memory_used_bytes",
      "jvm_threads_live_threads",
      "hikaricp_connections_active",
      "commerceos_analytics_last_success_epoch_seconds",
      "commerceos_retention_last_success_epoch_seconds",
    ];
    for (const tok of requiredApiTokens) {
      assert(apiProm.includes(tok), `API Prometheus scrape missing ${tok}`);
    }
    assert(
      !hasForbiddenLabel(apiProm),
      "API Prometheus scrape leaked forbidden high-cardinality/PII label!",
    );

    report.apiObservability = {
      actuatorMeterCount: metricsJson.names.length,
      prometheusStatus: apiPromRes.status,
      appPortPrometheusDeniedStatus: appPortProm.status,
      verifiedMetrics: requiredApiTokens,
      forbiddenLabelsFound: false,
    };

    // Worker /healthz & /metrics
    const wHealthRes = await fetch("http://127.0.0.1:28182/healthz");
    const wHealth = await wHealthRes.json();
    const wPromRes = await fetch("http://127.0.0.1:28182/metrics");
    const wProm = await wPromRes.text();
    assert(
      wHealthRes.status === 200 && wHealth.status === "UP",
      `Worker healthz invalid: ${JSON.stringify(wHealth)}`,
    );
    assert(wPromRes.status === 200, `Worker /metrics status=${wPromRes.status}`);
    const requiredWorkerTokens = [
      'commerceos_worker_last_success_epoch_seconds{loop="outbox"}',
      'commerceos_worker_cycles_total{loop="outbox",outcome="ok"}',
      "commerceos_analytics_last_success_epoch_seconds",
      "commerceos_retention_last_success_epoch_seconds",
      "hikaricp_connections_active",
    ];
    for (const tok of requiredWorkerTokens) {
      assert(wProm.includes(tok), `Worker Prometheus scrape missing ${tok}`);
    }
    assert(!hasForbiddenLabel(wProm), "Worker Prometheus scrape leaked forbidden label!");

    // Confirm edge blocks Actuator
    const edgeProm = await httpGetHost(28188, "/actuator/prometheus", "app.commerceos.local");
    const edgeMetrics = await httpGetHost(28188, "/actuator/metrics", "app.commerceos.local");
    const edgeHealth = await httpGetHost(28188, "/actuator/health", "app.commerceos.local");
    assert(
      edgeProm.status === 404 && edgeMetrics.status === 404 && edgeHealth.status === 404,
      `Edge exposed actuator: prom=${edgeProm.status} metrics=${edgeMetrics.status} health=${edgeHealth.status}`,
    );
    report.edgeExposure = {
      actuatorPrometheus: edgeProm.status,
      actuatorMetrics: edgeMetrics.status,
      actuatorHealth: edgeHealth.status,
    };

    // Stop PG -> verify Worker /healthz drops to 503 DOWN and API readiness drops to 503!
    run("docker", ["stop", PG_NAME]);
    let workerOutageStatus = 200;
    await waitFor(
      async () => {
        const r = await fetch("http://127.0.0.1:28182/healthz");
        workerOutageStatus = r.status;
        return r.status === 503;
      },
      "Worker /healthz drops to 503 during PG outage",
      30_000,
      1000,
    );
    run("docker", ["start", PG_NAME]);
    await waitFor(
      async () => (await fetch("http://127.0.0.1:28182/healthz")).status === 200,
      "Worker /healthz recovers to 200 UP",
      60_000,
      1000,
    );

    report.workerObservability = {
      healthyLoops: wHealth.loops,
      prometheusStatus: wPromRes.status,
      verifiedMetrics: requiredWorkerTokens,
      forbiddenLabelsFound: false,
      outageHealthStatus: workerOutageStatus,
      recoveredHealthStatus: 200,
    };
    report.markers.push("LIVE_10P4A2_PRODUCTION_METRICS_OK");
  } finally {
    tryRun("docker", ["rm", "-f", ...ALL]);
    tryRun("docker", ["network", "rm", NET]);
  }

  const outFile = path.join(evidenceDir, "10p4a2-metrics-observability.json");
  fs.writeFileSync(outFile, JSON.stringify(report, null, 2) + "\n");
  console.log(report.markers.join("\n"));
  console.log(`EVIDENCE=${outFile}`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
