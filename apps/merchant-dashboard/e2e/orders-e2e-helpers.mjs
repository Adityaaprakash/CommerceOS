import { execSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import http from "node:http";
import net from "node:net";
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
export const clamAvPort = 13310;
export const mockRazorpayPort = 19110;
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

function pingClamAvTcp(host, port) {
  return new Promise((resolve) => {
    const socket = net.createConnection({ host, port });
    const chunks = [];
    const timer = setTimeout(() => {
      socket.destroy();
      resolve(false);
    }, 3000);
    socket.once("error", () => {
      clearTimeout(timer);
      resolve(false);
    });
    socket.once("connect", () => {
      socket.write(Buffer.from("zPING\0"));
    });
    socket.on("data", (chunk) => {
      chunks.push(chunk);
      const reply = Buffer.concat(chunks).toString("utf8");
      if (reply.includes("PONG")) {
        clearTimeout(timer);
        socket.end();
        resolve(true);
      }
    });
  });
}

async function waitForClamAvReady(containerName, port, timeoutMs = 240_000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const ok = await pingClamAvTcp("127.0.0.1", port);
      if (ok) return;
    } catch {
      /* ignore while starting */
    }
    await new Promise((r) => setTimeout(r, 2000));
  }
  let logs = "";
  try {
    logs = docker(["logs", "--tail", "40", containerName]);
  } catch {
    /* ignore */
  }
  throw new Error(`Timed out waiting for ClamAV (${containerName}): ${logs}`);
}

export function startMockRazorpayServer(port = mockRazorpayPort) {
  let seq = 0;
  const orders = new Map();
  const payments = new Map();
  const refunds = new Map();

  const server = http.createServer((req, res) => {
    const url = new URL(req.url || "/", `http://127.0.0.1:${port}`);
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      const raw = Buffer.concat(chunks).toString("utf8");
      let body = {};
      try {
        body = raw ? JSON.parse(raw) : {};
      } catch {
        /* ignore non-json */
      }
      const sendJson = (status, data) => {
        res.writeHead(status, { "Content-Type": "application/json" });
        res.end(JSON.stringify(data));
      };

      if (req.method === "GET" && url.pathname === "/v1/orders") {
        const receipt = url.searchParams.get("receipt");
        const items = receipt
          ? Array.from(orders.values()).filter((o) => o.receipt === receipt)
          : Array.from(orders.values());
        return sendJson(200, { entity: "collection", count: items.length, items });
      }
      if (req.method === "POST" && url.pathname === "/v1/orders") {
        const id = `order_mock_${++seq}_${crypto.randomBytes(3).toString("hex")}`;
        const order = {
          id,
          entity: "order",
          amount: Number(body.amount ?? 0),
          currency: body.currency ?? "INR",
          receipt: body.receipt ?? "",
          status: "created",
        };
        orders.set(id, order);
        return sendJson(200, order);
      }
      const orderPaymentsMatch = /^\/v1\/orders\/([^/]+)\/payments$/.exec(url.pathname);
      if (req.method === "GET" && orderPaymentsMatch) {
        const items = Array.from(payments.values()).filter(
          (p) => p.order_id === orderPaymentsMatch[1],
        );
        return sendJson(200, { entity: "collection", count: items.length, items });
      }
      const paymentMatch = /^\/v1\/payments\/([^/]+)$/.exec(url.pathname);
      if (req.method === "GET" && paymentMatch) {
        const pay = payments.get(paymentMatch[1]);
        if (!pay) return sendJson(404, { error: { code: "BAD_REQUEST_ERROR" } });
        return sendJson(200, pay);
      }
      const refundCreateMatch = /^\/v1\/payments\/([^/]+)\/refund$/.exec(url.pathname);
      if (req.method === "POST" && refundCreateMatch) {
        const pay = payments.get(refundCreateMatch[1]);
        const id = `rfnd_mock_${++seq}`;
        const rf = {
          id,
          payment_id: refundCreateMatch[1],
          amount: Number(body.amount ?? pay?.amount ?? 0),
          currency: pay?.currency ?? "INR",
          receipt: body.receipt ?? "",
          status: "processed",
          speed_requested: body.speed ?? "normal",
          speed_processed: body.speed ?? "normal",
          created_at: Math.floor(Date.now() / 1000),
        };
        refunds.set(id, rf);
        return sendJson(200, rf);
      }
      const refundGetMatch = /^\/v1\/refunds\/([^/]+)$/.exec(url.pathname);
      if (req.method === "GET" && refundGetMatch) {
        const rf = refunds.get(refundGetMatch[1]);
        if (!rf) return sendJson(404, { error: { code: "BAD_REQUEST_ERROR" } });
        return sendJson(200, rf);
      }
      return sendJson(404, { error: { code: "NOT_FOUND", description: url.pathname } });
    });
  });

  return new Promise((resolve) => {
    server.listen(port, "127.0.0.1", () => {
      resolve({
        port,
        baseUrl: `http://127.0.0.1:${port}`,
        seedCapturedPayment(providerOrderId, providerPaymentId) {
          const ord = orders.get(providerOrderId);
          payments.set(providerPaymentId, {
            id: providerPaymentId,
            entity: "payment",
            order_id: providerOrderId,
            amount: ord?.amount ?? 0,
            currency: ord?.currency ?? "INR",
            status: "captured",
            captured: true,
            method: "upi",
          });
        },
        close() {
          return new Promise((done) => server.close(done));
        },
      });
    });
  });
}

export async function bootDisposableOrdersStack({
  withMinio = false,
  withClamAv = false,
  withRazorpay = false,
  withWorker = false,
  mutateDb,
  extraEnv = {},
} = {}) {
  const containers = [];
  const config = envFile();
  const origin = `http://localhost:${spaPort}`;
  const apiOrigin = `http://127.0.0.1:${apiPort}`;
  const minioName = `cos-9d-minio-${crypto.randomBytes(4).toString("hex")}`;
  const clamName = `cos-9e-clamav-${crypto.randomBytes(4).toString("hex")}`;
  let mockRazorpay = null;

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
      `docker exec ${minioName} sh -c "mkdir -p /data/commerceos-quarantine /data/commerceos-media /data/commerceos-exports"`,
      { cwd: root, stdio: "ignore" },
    );
    env.COMMERCEOS_S3_ENDPOINT = `http://127.0.0.1:${minioPort}`;
    env.COMMERCEOS_S3_ACCESS_KEY = minioUser;
    env.COMMERCEOS_S3_SECRET_KEY = minioPass;
    env.COMMERCEOS_S3_BUCKET_QUARANTINE = "commerceos-quarantine";
    env.COMMERCEOS_S3_BUCKET_MEDIA = "commerceos-media";
    env.COMMERCEOS_S3_BUCKET_EXPORTS = "commerceos-exports";
  }

  if (withClamAv) {
    docker(
      [
        "run",
        "-d",
        "--name",
        clamName,
        "-e",
        "CLAMAV_NO_FRESHCLAM=true",
        "-e",
        "CLAMD_STARTUP_TIMEOUT=180",
        "-p",
        `127.0.0.1:${clamAvPort}:3310`,
        "clamav/clamav:1.5.5-debian13-slim",
      ],
      { stdio: "ignore" },
    );
    containers.push(clamName);
    await waitForClamAvReady(clamName, clamAvPort);
    env.COMMERCEOS_CLAMAV_HOST = "127.0.0.1";
    env.COMMERCEOS_CLAMAV_PORT = String(clamAvPort);
  }

  if (withRazorpay) {
    mockRazorpay = await startMockRazorpayServer(mockRazorpayPort);
    env.COMMERCEOS_PAYMENTS_RAZORPAY_BASE_URL = mockRazorpay.baseUrl;
    env.COMMERCEOS_PAYMENTS_RAZORPAY_ALLOW_CUSTOM_BASE_URL = "true";
    env.COMMERCEOS_PAYMENTS_KEK_KEY =
      env.COMMERCEOS_PAYMENTS_KEK_KEY || crypto.randomBytes(32).toString("base64");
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

  let worker = null;
  if (withWorker) {
    const workerEnv = {
      ...env,
      COMMERCEOS_WORKER_SCHEDULING_ENABLED: "true",
      COMMERCEOS_OUTBOX_POLL_DELAY_MS: "1000",
      COMMERCEOS_ANALYTICS_POLL_DELAY_MS: "1000",
      COMMERCEOS_EXPORTS_POLL_DELAY_MS: "1000",
      COMMERCEOS_EXPORTS_WORKER_ENABLED: "true",
      COMMERCEOS_ANALYTICS_AGGREGATION_ENABLED: "true",
    };
    worker = spawn(
      "java",
      [
        "-jar",
        path.join(root, "apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar"),
        "--spring.profiles.active=local,worker",
      ],
      { cwd: root, env: workerEnv, stdio: "ignore" },
    );
  }
  const server = await serve();

  return { containers, backend, worker, server, origin, apiOrigin, config, mockRazorpay };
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

export async function createVerifiedShopper({
  apiOrigin,
  base64Secret,
  tenantHost,
  tenantSlug,
  displayName,
  email,
  password,
  phone,
  runSql,
  marketingConsent = true,
  address = {
    recipientName: displayName,
    phone,
    line1: "42 MG Road",
    line2: "Indiranagar",
    city: "Bengaluru",
    stateCode: "KA",
    postalCode: "560001",
    country: "IN",
  },
}) {
  const origin = `http://${tenantHost}:${storefrontPort}`;
  const cookieMap = new Map();

  let csrfRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "GET",
    requestPath: "/api/v1/auth/csrf",
    cookieMap,
  });
  assert(
    csrfRes.status === 200 && csrfRes.json?.csrfToken,
    `Initial CSRF failed: ${csrfRes.status}`,
  );

  const regRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "POST",
    requestPath: "/api/v1/auth/register",
    cookieMap,
    csrfToken: csrfRes.json.csrfToken,
    body: { displayName, email, password },
  });
  assert(regRes.status === 202, `Shopper register failed (${regRes.status}): ${regRes.text}`);

  runSql(
    `UPDATE shopper_identities si SET verified_at = now()
     FROM tenants t
     WHERE si.tenant_id = t.id AND t.slug = '${tenantSlug}' AND si.normalized_email = '${email.toLowerCase()}';`,
  );

  const loginRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "POST",
    requestPath: "/api/v1/auth/login",
    cookieMap,
    csrfToken: csrfRes.json.csrfToken,
    body: { email, password },
  });
  assert(loginRes.status === 200, `Shopper login failed (${loginRes.status}): ${loginRes.text}`);

  csrfRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "GET",
    requestPath: "/api/v1/auth/csrf",
    cookieMap,
  });
  assert(csrfRes.status === 200 && csrfRes.json?.csrfToken, "Post-login CSRF failed");
  const csrfToken = csrfRes.json.csrfToken;

  const profileRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "GET",
    requestPath: "/api/v1/account/profile",
    cookieMap,
  });
  assert(
    profileRes.status === 200 && profileRes.json?.id,
    `Get profile failed: ${profileRes.text}`,
  );

  const patchRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "PATCH",
    requestPath: "/api/v1/account/profile",
    cookieMap,
    csrfToken,
    extraHeaders: { "If-Match": String(profileRes.json.version) },
    body: { displayName, phone, marketingConsent },
  });
  assert(patchRes.status === 200, `Patch profile failed (${patchRes.status}): ${patchRes.text}`);

  const addrRes = await storefrontRequest({
    apiOrigin,
    base64Secret,
    tenantHost,
    origin,
    method: "POST",
    requestPath: "/api/v1/account/addresses",
    cookieMap,
    csrfToken,
    body: address,
  });
  assert(
    addrRes.status === 201 && addrRes.json?.id,
    `Create address failed (${addrRes.status}): ${addrRes.text}`,
  );

  return {
    customerId: profileRes.json.id,
    addressId: addrRes.json.id,
    origin,
    cookieMap,
    csrfToken,
    tenantHost,
    apiOrigin,
    base64Secret,
  };
}

export async function placeShopperOrder(shopper, items, paymentMethod = "COD") {
  let cartVersion = 0;
  for (const item of items) {
    const addRes = await storefrontRequest({
      apiOrigin: shopper.apiOrigin,
      base64Secret: shopper.base64Secret,
      tenantHost: shopper.tenantHost,
      origin: shopper.origin,
      method: "POST",
      requestPath: "/api/v1/cart/items",
      cookieMap: shopper.cookieMap,
      csrfToken: shopper.csrfToken,
      body: {
        variantId: item.variantId,
        quantity: item.quantity,
        selections: item.selections ?? [],
      },
    });
    assert(
      addRes.status === 200 && addRes.json?.version >= 1,
      `Shopper cart failed: ${addRes.text}`,
    );
    cartVersion = addRes.json.version;
  }

  const quoteRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: "/api/v1/checkout/quote",
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    body: {
      cartVersion,
      addressId: shopper.addressId,
      paymentMethod,
    },
  });
  assert(
    quoteRes.status === 200 && quoteRes.json?.quoteId,
    `Shopper quote failed: ${quoteRes.text}`,
  );

  const orderRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: "/api/v1/checkout/orders",
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    extraHeaders: { "Idempotency-Key": `e2e-acct-ord-${crypto.randomUUID()}` },
    body: { quoteId: quoteRes.json.quoteId },
  });
  assert(
    orderRes.status === 201 && orderRes.json?.orderId,
    `Shopper order failed: ${orderRes.text}`,
  );
  return orderRes.json;
}

export async function configureTestRazorpayAndCaptureOrder({
  ownerPage,
  tenantId,
  shopper,
  orderId,
  mockRazorpay,
  keySecret = "sec_test_mock9eSecret01",
}) {
  const existingConn = await apiFetchInPage(ownerPage, "/merchant/integrations/payments", tenantId);
  assert(
    existingConn.status === 200,
    `List payment connections failed (${existingConn.status}): ${existingConn.text}`,
  );
  const parsedExisting = JSON.parse(existingConn.text || "{}");
  const liveConn = (parsedExisting.connections ?? []).find((c) => c.mode === "LIVE");
  const putRes = await apiFetchInPage(ownerPage, "/merchant/integrations/payments", tenantId, {
    method: "PUT",
    extraHeaders: liveConn?.version !== undefined ? { "If-Match": String(liveConn.version) } : {},
    body: {
      provider: "RAZORPAY",
      mode: "LIVE",
      keyId: "rzp_live_mock9eLiveKey01",
      keySecret,
      externalAccountId: "acc_mock_9e01",
      webhookSecret: "whsec_mock9eSecret01",
    },
  });
  assert(putRes.status === 200, `Configure Razorpay failed (${putRes.status}): ${putRes.text}`);

  const testRes = await apiFetchInPage(
    ownerPage,
    "/merchant/integrations/payments/test?mode=LIVE",
    tenantId,
    { method: "POST" },
  );
  assert(testRes.status === 200, `Test Razorpay failed (${testRes.status}): ${testRes.text}`);

  const attemptRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: `/api/v1/checkout/orders/${orderId}/payment-attempts`,
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    extraHeaders: { "Idempotency-Key": `e2e-pay-att-${crypto.randomUUID()}` },
    body: { checkoutChannel: "WEB" },
  });
  assert(
    (attemptRes.status === 200 || attemptRes.status === 201) && attemptRes.json?.providerOrderId,
    `Initiate payment attempt failed (${attemptRes.status}): ${attemptRes.text}`,
  );
  const attempt = attemptRes.json;
  const rzpPaymentId = `pay_mock_${crypto.randomBytes(6).toString("hex")}`;
  mockRazorpay.seedCapturedPayment(attempt.providerOrderId, rzpPaymentId);
  const signature = crypto
    .createHmac("sha256", keySecret)
    .update(`${attempt.providerOrderId}|${rzpPaymentId}`, "utf8")
    .digest("hex");

  const verifyRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: "/api/v1/payments/verify",
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    body: {
      attemptId: attempt.attemptId,
      razorpayOrderId: attempt.providerOrderId,
      razorpayPaymentId: rzpPaymentId,
      razorpaySignature: signature,
    },
  });
  assert(
    verifyRes.status === 200,
    `Payment verification failed (${verifyRes.status}): ${verifyRes.text}`,
  );
  return verifyRes.json;
}

export async function fulfilOrderViaMerchantApi({
  merchantPage,
  tenantId,
  orderId,
  items,
  action = "deliver",
  carrier = "Delhivery",
}) {
  const createRes = await apiFetchInPage(
    merchantPage,
    `/merchant/orders/${orderId}/shipments`,
    tenantId,
    {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `e2e-ship-${crypto.randomUUID()}` },
      body: {
        items,
        carrier,
        trackingNumber: `AWB-${crypto.randomBytes(4).toString("hex").toUpperCase()}`,
      },
    },
  );
  assert(
    createRes.status === 201,
    `Create shipment failed (${createRes.status}): ${createRes.text}`,
  );
  const shipment = JSON.parse(createRes.text);

  const packRes = await apiFetchInPage(
    merchantPage,
    `/merchant/shipments/${shipment.id}/pack`,
    tenantId,
    {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `e2e-pack-${crypto.randomUUID()}` },
    },
  );
  assert(packRes.status === 200, `Pack shipment failed (${packRes.status}): ${packRes.text}`);
  if (action === "pack") {
    return JSON.parse(packRes.text);
  }

  const dispRes = await apiFetchInPage(
    merchantPage,
    `/merchant/shipments/${shipment.id}/dispatch`,
    tenantId,
    {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `e2e-disp-${crypto.randomUUID()}` },
      body: { carrier },
    },
  );
  assert(dispRes.status === 200, `Dispatch shipment failed (${dispRes.status}): ${dispRes.text}`);
  if (action === "dispatch") {
    return JSON.parse(dispRes.text);
  }

  const delivRes = await apiFetchInPage(
    merchantPage,
    `/merchant/shipments/${shipment.id}/deliver`,
    tenantId,
    {
      method: "POST",
      extraHeaders: { "Idempotency-Key": `e2e-deliv-${crypto.randomUUID()}` },
    },
  );
  assert(delivRes.status === 200, `Deliver shipment failed (${delivRes.status}): ${delivRes.text}`);
  return JSON.parse(delivRes.text);
}

export async function uploadReturnEvidenceViaPresignedPost({
  shopper,
  returnRequestId,
  filename,
  contentType,
  bytes,
  complete = true,
}) {
  const initRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: `/api/v1/account/returns/${returnRequestId}/evidence/uploads`,
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
    body: { contentType, sizeBytes: bytes.length },
  });
  assert(
    initRes.status === 200 && initRes.json?.evidenceId && initRes.json?.url,
    `Initiate evidence upload failed (${initRes.status}): ${initRes.text}`,
  );
  const init = initRes.json;

  const form = new FormData();
  for (const [k, v] of Object.entries(init.formFields ?? {})) {
    form.append(k, String(v));
  }
  form.append("file", new Blob([bytes], { type: contentType }), filename);

  const storageRes = await fetch(init.url, { method: "POST", body: form });
  assert(
    storageRes.status >= 200 && storageRes.status < 300,
    `Presigned S3 POST failed (${storageRes.status})`,
  );

  if (!complete) {
    return { evidenceId: init.evidenceId, completeStatus: null };
  }

  const completeRes = await storefrontRequest({
    apiOrigin: shopper.apiOrigin,
    base64Secret: shopper.base64Secret,
    tenantHost: shopper.tenantHost,
    origin: shopper.origin,
    method: "POST",
    requestPath: `/api/v1/account/returns/evidence/${init.evidenceId}/complete`,
    cookieMap: shopper.cookieMap,
    csrfToken: shopper.csrfToken,
  });
  return {
    evidenceId: init.evidenceId,
    completeStatus: completeRes.status,
    completeText: completeRes.text,
  };
}
