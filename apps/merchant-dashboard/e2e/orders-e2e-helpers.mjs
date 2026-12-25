import { execSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import path from "node:path";
import {
  apiPort,
  assert,
  docker,
  envFile,
  pg,
  pgPort,
  redis,
  redisPort,
  root,
  serve,
  spaPort,
  waitFor,
} from "./verify-9c2.mjs";

export const minioPort = 19000;
export const storefrontPort = 3125;

export function signInternalHost({ base64Secret, method, requestUriPath, host }) {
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

function mergeCookies(existingMap, responseHeaders) {
  const setCookies =
    typeof responseHeaders.getSetCookie === "function" ? responseHeaders.getSetCookie() : [];
  for (const raw of setCookies) {
    const pair = raw.split(";")[0];
    const eq = pair.indexOf("=");
    if (eq > 0) {
      existingMap.set(pair.slice(0, eq).trim(), pair.slice(eq + 1).trim());
    }
  }
}

export async function storefrontRequest({
  apiOrigin,
  base64Secret,
  tenantHost,
  port = storefrontPort,
  origin,
  method = "GET",
  requestPath,
  cookieMap,
  csrfToken,
  body,
  extraHeaders = {},
}) {
  const signedPath = requestPath.split("?")[0];
  const headers = {
    ...signInternalHost({
      base64Secret,
      method,
      requestUriPath: signedPath,
      host: tenantHost,
    }),
    "X-Internal-Tenant-Host": `${tenantHost}:${port}`,
    "X-Forwarded-Proto": "http",
    Origin: origin,
    ...extraHeaders,
  };
  if (cookieMap && cookieMap.size > 0) {
    headers.Cookie = Array.from(cookieMap.entries())
      .map(([k, v]) => `${k}=${v}`)
      .join("; ");
  }
  if (csrfToken && method !== "GET" && method !== "HEAD") {
    headers["X-CSRF-Token"] = csrfToken;
  }
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
  }
  const response = await fetch(`${apiOrigin}${requestPath}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  if (cookieMap) {
    mergeCookies(cookieMap, response.headers);
  }
  const text = await response.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    /* non-JSON response */
  }
  return { status: response.status, headers: response.headers, text, json };
}

export async function placeGuestOrder({
  apiOrigin,
  base64Secret,
  tenantHost,
  port = storefrontPort,
  items,
  paymentMethod = "COD",
  guestAddress = {
    recipientName: "Asha Rao",
    phone: "9876543210",
    line1: "42 MG Road",
    line2: "Indiranagar",
    city: "Bengaluru",
    stateCode: "KA",
    postalCode: "560001",
    country: "IN",
  },
  contactEmail = "asha.buyer@commerceos.example",
  contactPhone = "9876543210",
}) {
  const origin = `http://${tenantHost}:${port}`;
  const cookieMap = new Map();

  const csrfRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    port,
    origin,
    method: "GET",
    requestPath: "/api/v1/auth/csrf",
    cookieMap,
  });
  assert(csrfRes.status === 200 && csrfRes.json?.csrfToken, `CSRF failed: ${csrfRes.status}`);
  const csrfToken = csrfRes.json.csrfToken;

  let cartVersion = 0;
  for (const item of items) {
    const addRes = await storefrontRequest({
      apiOrigin,
      base64Secret,
      tenantHost,
      port,
      origin,
      method: "POST",
      requestPath: "/api/v1/cart/items",
      cookieMap,
      csrfToken,
      body: {
        variantId: item.variantId,
        quantity: item.quantity,
        selections: item.selections ?? [],
      },
    });
    assert(
      addRes.status === 200 && addRes.json?.version >= 1,
      `Add cart item failed (${addRes.status}): ${addRes.text}`,
    );
    cartVersion = addRes.json.version;
  }

  const quoteRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    port,
    origin,
    method: "POST",
    requestPath: "/api/v1/checkout/quote",
    cookieMap,
    csrfToken,
    body: {
      cartVersion,
      guestAddress,
      paymentMethod,
    },
  });
  assert(
    quoteRes.status === 200 && quoteRes.json?.quoteId,
    `Quote creation failed (${quoteRes.status}): ${quoteRes.text}`,
  );

  const orderRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    port,
    origin,
    method: "POST",
    requestPath: "/api/v1/checkout/orders",
    cookieMap,
    csrfToken,
    extraHeaders: {
      "Idempotency-Key": `e2e-order-${crypto.randomUUID()}`,
    },
    body: {
      quoteId: quoteRes.json.quoteId,
      contactEmail,
      contactPhone,
      paymentMethod,
    },
  });
  assert(
    orderRes.status === 201 && orderRes.json?.orderId,
    `Place order failed (${orderRes.status}): ${orderRes.text}`,
  );
  return orderRes.json;
}

export async function bootDisposableOrdersStack({
  withMinio = false,
  mutateDb,
  extraEnv = {},
} = {}) {
  const containers = [];
  const config = envFile();
  const origin = `http://localhost:${spaPort}`;
  const apiOrigin = `http://127.0.0.1:${apiPort}`;
  const minioName = `cos-9d-minio-${crypto.randomBytes(4).toString("hex")}`;

  for (const existing of [pg, redis]) {
    try {
      docker(["rm", "-f", existing], { stdio: "ignore" });
    } catch {
      /* ignore */
    }
  }

  docker(
    [
      "run",
      "-d",
      "--name",
      pg,
      "-e",
      "POSTGRES_USER=commerceos_admin",
      "-e",
      "POSTGRES_PASSWORD",
      "-e",
      "POSTGRES_DB=commerceos",
      "-p",
      `127.0.0.1:${pgPort}:5432`,
      "postgres:16.15-alpine",
    ],
    {
      env: { ...process.env, POSTGRES_PASSWORD: config.POSTGRES_BOOTSTRAP_PASSWORD },
      stdio: "ignore",
    },
  );
  containers.push(pg);
  await waitFor(() => {
    docker(["exec", pg, "pg_isready", "-h", "127.0.0.1", "-U", "commerceos_admin"], {
      stdio: "ignore",
    });
    return true;
  }, "isolated PostgreSQL");

  const rolesSql = docker([
    "compose",
    "exec",
    "-T",
    "postgres",
    "pg_dumpall",
    "--roles-only",
    "-U",
    "commerceos_admin",
  ])
    .split(/\r?\n/)
    .filter(
      (line) =>
        line.trim() &&
        !line.includes("CREATE ROLE commerceos_admin") &&
        !line.includes("ALTER ROLE commerceos_admin"),
    )
    .join("\n");
  execSync(`docker exec -i ${pg} psql -U commerceos_admin -d commerceos -v ON_ERROR_STOP=1`, {
    cwd: root,
    input: rolesSql,
    stdio: ["pipe", "pipe", "pipe"],
  });

  const dumpSql = docker(
    ["compose", "exec", "-T", "postgres", "pg_dump", "-U", "commerceos_admin", "-d", "commerceos"],
    { maxBuffer: 64 * 1024 * 1024 },
  );
  execSync(`docker exec -i ${pg} psql -U commerceos_admin -d commerceos -v ON_ERROR_STOP=1`, {
    cwd: root,
    input: dumpSql,
    maxBuffer: 64 * 1024 * 1024,
    stdio: ["pipe", "pipe", "pipe"],
  });

  docker(
    ["run", "-d", "--name", redis, "-p", `127.0.0.1:${redisPort}:6379`, "redis:7.4.12-alpine"],
    { stdio: "ignore" },
  );
  containers.push(redis);
  await waitFor(() => {
    docker(["exec", redis, "redis-cli", "ping"], { stdio: "ignore" });
    return true;
  }, "isolated Redis");

  const env = {
    ...process.env,
    ...config,
    COMMERCEOS_DB_URL: `jdbc:postgresql://127.0.0.1:${pgPort}/commerceos`,
    COMMERCEOS_REDIS_HOST: "127.0.0.1",
    COMMERCEOS_REDIS_PORT: String(redisPort),
    COMMERCEOS_REDIS_PASSWORD: "",
    COMMERCEOS_TENANCY_SEED_DEMO_TENANTS: "false",
    COMMERCEOS_CATALOG_SEED_DEMO_CATALOG: "false",
    COMMERCEOS_STOREFRONT_SEED_DEMO_STOREFRONT: "false",
    COMMERCEOS_AUTH_TRUSTED_ORIGINS_MERCHANT: origin,
    COMMERCEOS_AUTH_SHOPPER_ORIGINS: `http://kitroom.commerceos.local:${storefrontPort},http://loomcraft.commerceos.local:${storefrontPort}`,
    COMMERCEOS_ORDERS_GUEST_TOKEN_HMAC_KEY: crypto.randomBytes(32).toString("base64"),
    ...extraEnv,
  };

  if (withMinio) {
    const minioUser = `cos9d${crypto.randomBytes(3).toString("hex")}`;
    const minioPass = crypto.randomBytes(16).toString("hex");
    docker(
      [
        "run",
        "-d",
        "--name",
        minioName,
        "-e",
        `MINIO_ROOT_USER=${minioUser}`,
        "-e",
        `MINIO_ROOT_PASSWORD=${minioPass}`,
        "-p",
        `127.0.0.1:${minioPort}:9000`,
        "pgsty/silo:RELEASE.2026-11-12T00-00-00Z",
        "server",
        "/data",
      ],
      { stdio: "ignore" },
    );
    containers.push(minioName);
    await waitFor(async () => {
      const res = await fetch(`http://127.0.0.1:${minioPort}/minio/health/ready`);
      return res.status === 200;
    }, "isolated MinIO");
    execSync(
      `docker exec ${minioName} sh -c "mkdir -p /data/commerceos-quarantine /data/commerceos-media"`,
      { cwd: root, stdio: "ignore" },
    );
    env.COMMERCEOS_S3_ENDPOINT = `http://127.0.0.1:${minioPort}`;
    env.COMMERCEOS_S3_ACCESS_KEY = minioUser;
    env.COMMERCEOS_S3_SECRET_KEY = minioPass;
    env.COMMERCEOS_S3_BUCKET_QUARANTINE = "commerceos-quarantine";
    env.COMMERCEOS_S3_BUCKET_MEDIA = "commerceos-media";
  }

  if (mutateDb) {
    await mutateDb();
  }

  const backend = spawn(
    "java",
    [
      "-jar",
      path.join(root, "apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar"),
      "--spring.profiles.active=local",
      `--server.port=${apiPort}`,
    ],
    { cwd: root, env, stdio: "ignore" },
  );
  await waitFor(async () => (await fetch(`${apiOrigin}/actuator/health`)).status < 500, "backend");
  const server = await serve();

  return { containers, backend, server, origin, apiOrigin, config };
}

export async function apiFetchInPage(page, apiPath, tenantId, opts = {}) {
  return page.evaluate(
    async ({ path: reqPath, tenant, method, body, extraHeaders }) => {
      const s = await (await fetch("/api/v1/auth/session", { credentials: "include" })).json();
      const headers = { "X-Tenant-Id": tenant, ...extraHeaders };
      if (method && method !== "GET" && method !== "HEAD") {
        if (body !== undefined) {
          headers["Content-Type"] = "application/json";
        }
        headers["X-CSRF-Token"] = s.csrfToken;
      }
      const res = await fetch(`/api/v1${reqPath}`, {
        method: method ?? "GET",
        credentials: "include",
        headers,
        body: body !== undefined ? JSON.stringify(body) : undefined,
      });
      return {
        status: res.status,
        text: await res.text(),
      };
    },
    { path: apiPath, tenant: tenantId, ...opts },
  );
}
