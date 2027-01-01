import { execFileSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import tls from "node:tls";
import { createRequire } from "node:module";
import { assert, disposable, docker, root, snapshot, spaPort } from "./verify-9c2.mjs";
import { disposeContainers, registerMerchantUser } from "./verify-9c5.mjs";
import {
  apiFetchInPage,
  bootDisposableOrdersStack,
  storefrontPort,
  storefrontRequest,
} from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-10c");
const storefrontPortB = 3126;
const caddyHttpsPort = 28444;

function sqlLiteral(value) {
  return `'${String(value).replace(/'/g, "''")}'`;
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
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
  for (let i = 0; i + 8 <= bits.length; i += 8) {
    bytes.push(Number.parseInt(bits.slice(i, i + 8), 2));
  }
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

function challengeDigest(tenantId, domainId, normalizedHost, generation, token) {
  return crypto
    .createHash("sha256")
    .update(
      `commerceos:domain-txt-proof:v1:${tenantId}:${domainId}:${normalizedHost}:${generation}:${token}`,
      "utf8",
    )
    .digest("hex");
}

function persistentFlywayState() {
  return execFileSync(
    "docker",
    [
      "compose",
      "exec",
      "-T",
      "postgres",
      "psql",
      "-U",
      "commerceos_admin",
      "-d",
      "commerceos",
      "-t",
      "-A",
      "-c",
      "SELECT COALESCE(MAX(version),'none') || '|' || COUNT(*) FILTER (WHERE success) || '|' || COUNT(*) FILTER (WHERE NOT success) FROM public.flyway_schema_history WHERE version IS NOT NULL;",
    ],
    { cwd: root, encoding: "utf8" },
  ).trim();
}

function localStorefrontGet(port, hostHeader, urlPath, extraHeaders = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request(
      {
        hostname: "127.0.0.1",
        port,
        path: urlPath,
        method: "GET",
        headers: { Host: hostHeader, ...extraHeaders },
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

async function waitForHttp(url, timeoutMs = 45000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(url);
      if (res.status < 500) return;
    } catch {
      /* retry */
    }
    await sleep(300);
  }
  throw new Error(`Timed out waiting for ${url}`);
}

async function waitForDomainOutboxPublished(tenantId, domainId, timeoutMs = 25000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const published = Number.parseInt(
      disposable(
        `SELECT COUNT(*)::int FROM public.outbox_events WHERE tenant_id = ${sqlLiteral(tenantId)}::uuid AND type = 'DOMAIN_ROUTING_INVALIDATED' AND aggregate_id = ${sqlLiteral(domainId)} AND state = 'PUBLISHED';`,
      ),
      10,
    );
    if (published >= 1) return published;
    await sleep(400);
  }
  throw new Error("Timed out waiting for PUBLISHED DOMAIN_ROUTING_INVALIDATED outbox event");
}

function tlsProbe(sniHost, caPem) {
  return new Promise((resolve) => {
    const socket = tls.connect(
      {
        host: "127.0.0.1",
        port: caddyHttpsPort,
        servername: sniHost,
        ca: caPem || undefined,
        rejectUnauthorized: Boolean(caPem),
        timeout: 6000,
      },
      () => {
        const cert = socket.getPeerCertificate();
        const result = {
          ok: true,
          authorized: socket.authorized,
          subjectAltName: cert?.subjectaltname ?? "",
        };
        socket.end();
        resolve(result);
      },
    );
    socket.on("timeout", () => {
      socket.destroy();
      resolve({ ok: false, error: "TIMEOUT" });
    });
    socket.on("error", (err) => {
      resolve({ ok: false, error: err.code || err.message });
    });
  });
}

async function waitForLocalCa(containerName, sniHost, destPath, timeoutMs = 25000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      execFileSync(
        "docker",
        ["cp", `${containerName}:/data/caddy/pki/authorities/local/root.crt`, destPath],
        { stdio: "ignore" },
      );
      if (fs.existsSync(destPath) && fs.statSync(destPath).size > 100) {
        return fs.readFileSync(destPath, "utf8");
      }
    } catch {
      await tlsProbe(sniHost, null);
    }
    await sleep(400);
  }
  throw new Error("Timed out waiting for ephemeral Caddy local root CA cert");
}

function startStorefrontServer(port, backendOrigin, config) {
  const nextBin = path.join(root, "apps/storefront/node_modules/next/dist/bin/next");
  return spawn(process.execPath, [nextBin, "start", "--port", String(port)], {
    cwd: path.join(root, "apps/storefront"),
    env: {
      ...process.env,
      ...config,
      NODE_ENV: "production",
      STOREFRONT_BACKEND_ORIGIN: backendOrigin,
      STOREFRONT_API_TIMEOUT_MS: "10000",
      NEXT_PUBLIC_STOREFRONT_API_BASE_PATH: "/api",
      COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.local",
      COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      STOREFRONT_TRUST_FORWARDED_HOST: "false",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });
}

async function enrollAndLogin(browser, origin, email, password, workspaceLabel = /Kitroom/i) {
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    reducedMotion: "reduce",
  });
  const page = await context.newPage();
  await page.goto(`${origin}/auth/login`);
  await page.getByLabel("Work email").fill(email);
  await page.getByLabel("Password", { exact: true }).fill(password);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  const mfaBtn = page.getByRole("button", { name: /start authenticator setup/i });
  const heading = page.getByRole("heading", { name: /merchant workspace/i });
  const pickerBtn = page.getByRole("button", { name: workspaceLabel });
  await Promise.race([
    mfaBtn.waitFor({ timeout: 15000 }).catch(() => {}),
    pickerBtn.waitFor({ timeout: 15000 }).catch(() => {}),
    heading.waitFor({ timeout: 15000 }).catch(() => {}),
  ]);
  if (await mfaBtn.isVisible().catch(() => false)) {
    await mfaBtn.click();
    await page.getByRole("heading", { level: 1, name: /scan authenticator qr code/i }).waitFor();
    const secret = (await page.locator("code").textContent())?.trim() ?? "";
    await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
    await page.getByLabel(/6-digit verification code/i).fill(generateTotp(secret));
    await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
    await page.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
    await page.getByLabel(/i have saved these recovery codes/i).check();
    await page.getByRole("button", { name: /finish & open workspace/i }).click();
  }
  await Promise.race([
    pickerBtn.waitFor({ timeout: 15000 }).catch(() => {}),
    heading.waitFor({ timeout: 15000 }).catch(() => {}),
  ]);
  if (await pickerBtn.isVisible().catch(() => false)) {
    await pickerBtn.click();
  }
  await heading.waitFor({ timeout: 15000 });
  return { context, page };
}

async function main() {
  fs.mkdirSync(evidenceDir, { recursive: true });
  const beforePersistent = snapshot();
  const beforeFlyway = persistentFlywayState();
  assert(
    beforeFlyway === "064|64|0",
    `Expected persistent DB at V064 (064|64|0), got ${beforeFlyway}`,
  );

  const internalToken = crypto.randomBytes(32).toString("base64url");
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), "cos-10c6-caddy-"));
  const caddyfilePath = path.join(tempDir, "Caddyfile.10c6");
  const caOutPath = path.join(tempDir, "caddy-local-root.crt");
  const caddyName = `cos-10c6-caddy-${crypto.randomBytes(3).toString("hex")}`;

  const stack = await bootDisposableOrdersStack({
    withWorker: true,
    extraEnv: {
      COMMERCEOS_FLYWAY_ENABLED: "true",
      COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN: internalToken,
      COMMERCEOS_AUTH_MERCHANT_ORIGINS: `http://localhost:${spaPort}`,
      COMMERCEOS_WORKER_OUTBOX_POLL_DELAY_MS: "500",
      SPRING_DATA_REDIS_TIMEOUT: "500ms",
    },
  });

  let sfProcA;
  let sfProcB;
  let browser;
  let redisContainerName;
  const results = {
    startedAt: new Date().toISOString(),
    marker: "PENDING",
    checks: {},
    outboxPublished: 0,
    persistentFlywayBefore: beforeFlyway,
    caddyImage: "caddy:2.11.9-alpine",
    productionAcmeUsed: false,
    hostTrustStoreModified: false,
  };

  try {
    const { origin, apiOrigin, config, containers } = stack;
    redisContainerName = containers.find((c) => c.includes("redis")) ?? null;
    const apiPortNum = new URL(apiOrigin).port;

    const caddyConfig = `{
\tadmin off
\tlocal_certs
\ton_demand_tls {
\t\task http://127.0.0.1:8082/internal/domains/tls-eligible
\t}
\tlog {
\t\toutput stdout
\t\tformat json
\t}
}

http://127.0.0.1:8082 {
\tbind 127.0.0.1
\t@allowed {
\t\tmethod GET
\t\tpath /internal/domains/tls-eligible
\t}
\thandle @allowed {
\t\trequest_header -Cookie
\t\trequest_header -Authorization
\t\trequest_header -X-Internal-Control-Token
\t\trequest_header -X-Forwarded-Host
\t\trequest_header -X-Forwarded-For
\t\treverse_proxy host.docker.internal:${apiPortNum} {
\t\t\theader_up X-Internal-Control-Token {$COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN}
\t\t}
\t}
\thandle {
\t\trespond "Not Found" 404
\t}
}

https:// {
\ttls internal {
\t\ton_demand
\t}
\trespond "TLS_OK:{http.request.host}" 200
}
`;
    fs.writeFileSync(caddyfilePath, caddyConfig, "utf8");
    execFileSync(
      "docker",
      [
        "run",
        "-d",
        "--rm",
        "--name",
        caddyName,
        "--cap-drop",
        "ALL",
        "--cap-add",
        "NET_BIND_SERVICE",
        "--security-opt",
        "no-new-privileges:true",
        "--add-host=host.docker.internal:host-gateway",
        "-e",
        `COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN=${internalToken}`,
        "-p",
        `127.0.0.1:${caddyHttpsPort}:443`,
        "-v",
        `${caddyfilePath}:/etc/caddy/Caddyfile:ro`,
        "caddy:2.11.9-alpine",
      ],
      { cwd: root, stdio: "pipe" },
    );

    sfProcA = startStorefrontServer(storefrontPort, apiOrigin, config);
    sfProcB = startStorefrontServer(storefrontPortB, apiOrigin, config);
    await Promise.all([
      waitForHttp(`http://127.0.0.1:${storefrontPort}/robots.txt`),
      waitForHttp(`http://127.0.0.1:${storefrontPortB}/robots.txt`),
    ]);

    const suffix = crypto.randomBytes(3).toString("hex");
    const password = `IntPass#${suffix}2026`;
    const ownerEmail = `int-owner-${suffix}@commerceos.example`;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const customHost = `shop.kitroom-c6-${suffix}.example`;
    const disconnectedHost = `gone.kitroom-c6-${suffix}.example`;
    const customDomainId = crypto.randomUUID();
    const goneDomainId = crypto.randomUUID();
    const rawToken = `cos-verify-v1-c6-${suffix}`;

    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Closure Owner");
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email = ${sqlLiteral(ownerEmail)};
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),${sqlLiteral(kitTenant)}::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email=${sqlLiteral(ownerEmail)};`,
    );

    const kitBefore = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "kitroom.commerceos.local",
      origin: `http://kitroom.commerceos.local:${storefrontPort}`,
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    const loomBefore = await storefrontRequest({
      apiOrigin,
      base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
      tenantHost: "loomcraft.commerceos.local",
      origin: `http://loomcraft.commerceos.local:${storefrontPort}`,
      method: "GET",
      requestPath: "/api/v1/storefront/config",
    });
    const kitBrand = kitBefore.json.theme.settings.brandName;
    const loomBrand = loomBefore.json.theme.settings.brandName;

    // 1. Open merchant /domains UI & verify permanent subdomain + Phase 10E runtime gate.
    browser = await chromium.launch({ headless: true });
    const { page } = await enrollAndLogin(browser, origin, ownerEmail, password, /Kitroom/i);
    await page.getByRole("link", { name: /^Domains$/i }).click();
    await page.getByRole("heading", { level: 1, name: /^Domains$/i }).waitFor({ timeout: 15000 });
    await page.getByText("kitroom.commerceos.local").first().waitFor();
    assert(
      (await page.getByText(/BLOCKED_BY_PENDING_PHASE_10E/).count()) >= 1,
      "Phase 10E notice missing in /domains",
    );
    const blockedReg = await apiFetchInPage(page, "/merchant/domains", kitTenant, {
      method: "POST",
      body: { hostname: customHost },
    });
    assert(
      blockedReg.status === 403,
      `Expected default fail-closed 403 on register, got ${blockedReg.status}`,
    );
    results.checks["permanent_subdomain_ui_and_10e_gate"] = "PASS";

    // 2. Authorized disposable fixture: register PENDING with domain-separated SHA-256 digest -> Caddy denies.
    const digest = challengeDigest(kitTenant, customDomainId, customHost, 1, rawToken);
    disposable(
      `INSERT INTO public.tenant_domains(id,tenant_id,normalized_host,domain_type,challenge_hash,challenge_generation,status,verified_at,tls_status,primary_flag,routing_enabled,version,verification_attempts,created_at,updated_at) VALUES
       (${sqlLiteral(customDomainId)}::uuid,${sqlLiteral(kitTenant)}::uuid,${sqlLiteral(customHost)},'CUSTOM',${sqlLiteral(digest)},1,'PENDING',NULL,'PENDING',false,false,1,0,now(),now()),
       (${sqlLiteral(goneDomainId)}::uuid,${sqlLiteral(kitTenant)}::uuid,${sqlLiteral(disconnectedHost)},'CUSTOM',NULL,1,'DISCONNECTED',now(),'REVOKED',false,false,3,1,now(),now());`,
    );
    const pendingAsk = await fetch(
      `${apiOrigin}/internal/domains/tls-eligible?domain=${customHost}`,
      {
        headers: { "X-Internal-Control-Token": internalToken },
      },
    );
    assert(pendingAsk.status === 404, `Expected 404 pending ask, got ${pendingAsk.status}`);
    results.checks["pending_domain_blocked_by_tls_oracle"] = "PASS";

    // 3. Ownership verified (DNS-only: tls_status=PENDING, routing_enabled=false) -> storefronts reject, Caddy ask approves without activating routing!
    disposable(
      `UPDATE public.tenant_domains SET status='VERIFIED', verified_at=now(), challenge_hash=NULL, version=2, verification_attempts=1 WHERE id=${sqlLiteral(customDomainId)}::uuid;`,
    );
    for (const port of [storefrontPort, storefrontPortB]) {
      const dnsOnlyRes = await localStorefrontGet(port, `${customHost}:${port}`, "/");
      assert(
        dnsOnlyRes.status !== 200 || !dnsOnlyRes.text.includes(kitBrand),
        `DNS-only host unexpectedly routed on :${port}`,
      );
    }
    const caPem = await waitForLocalCa(caddyName, customHost, caOutPath);
    const okCustomTls = await tlsProbe(customHost, caPem);
    assert(
      okCustomTls.ok && okCustomTls.authorized && okCustomTls.subjectAltName.includes(customHost),
      `Caddy local CA TLS handshake failed: ${JSON.stringify(okCustomTls)}`,
    );
    const postAskState = disposable(
      `SELECT tls_status || '|' || routing_enabled::text FROM public.tenant_domains WHERE id=${sqlLiteral(customDomainId)}::uuid;`,
    );
    assert(postAskState === "PENDING|false", `Caddy ask mutated DB state: ${postAskState}`);
    results.checks["dns_only_ineligible_and_caddy_local_tls_ok"] = "PASS";

    // 4. Trusted version-/host-bound TLS transition (PROVISIONING -> ACTIVE) + promote primary.
    const provRes = await fetch(`${apiOrigin}/internal/domains/tls-status`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Internal-Control-Token": internalToken,
      },
      body: JSON.stringify({
        domainId: customDomainId,
        normalizedHost: customHost,
        expectedVersion: 2,
        tlsStatus: "PROVISIONING",
        reason: "closure-local-ca",
      }),
    });
    const provJson = await provRes.json();
    assert(provRes.status === 200 && provJson.routingEnabled === false, "PROVISIONING invalid");

    const actRes = await fetch(`${apiOrigin}/internal/domains/tls-status`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Internal-Control-Token": internalToken,
      },
      body: JSON.stringify({
        domainId: customDomainId,
        normalizedHost: customHost,
        expectedVersion: provJson.version,
        tlsStatus: "ACTIVE",
        reason: "closure-local-ca-ready",
      }),
    });
    const actJson = await actRes.json();
    assert(actRes.status === 200 && actJson.routingEnabled === true, "ACTIVE transition invalid");
    const preDisconnectVersion = actJson.version;

    disposable(
      `UPDATE public.tenant_domains SET primary_flag=false WHERE tenant_id=${sqlLiteral(kitTenant)}::uuid AND domain_type='SUBDOMAIN';
       UPDATE public.tenant_domains SET primary_flag=true WHERE id=${sqlLiteral(customDomainId)}::uuid;`,
    );

    // 5. Dual-node storefront isolation, host-only cookies, spoof rejection.
    for (const port of [storefrontPort, storefrontPortB]) {
      const customRes = await localStorefrontGet(port, `${customHost}:${port}`, "/");
      assert(
        customRes.status === 200 &&
          customRes.text.includes(kitBrand) &&
          customRes.text.includes(customHost),
        `Active custom host failed on :${port}`,
      );
      for (const sc of customRes.headers["set-cookie"] ?? []) {
        assert(!/;\s*domain=/i.test(sc), `Cross-domain cookie leaked: ${sc}`);
      }
      const loomRes = await localStorefrontGet(port, `loomcraft.commerceos.local:${port}`, "/");
      assert(
        loomRes.status === 200 &&
          loomRes.text.includes(loomBrand) &&
          !loomRes.text.includes(kitBrand),
        `Loomcraft isolation broken on :${port}`,
      );
      const spoofRes = await localStorefrontGet(port, `${customHost}:${port}`, "/", {
        "X-Tenant-Id": kitTenant,
      });
      assert(
        spoofRes.status !== 200 || !spoofRes.text.includes(kitBrand),
        `X-Tenant-Id spoof succeeded on :${port}`,
      );
    }
    results.checks["dual_node_routing_isolation_and_spoof_defense"] = "PASS";

    // 6. Real UI disconnect under BLOCKED_BY_PENDING_PHASE_10E -> immediate revocation + delayed TLS activation 409 + Caddy denies disconnected host.
    await page.getByRole("button", { name: /^Refresh$/i }).click();
    await page.getByText(customHost).first().waitFor({ timeout: 15000 });
    const card = page.locator("li", { hasText: customHost });
    await card.getByRole("button", { name: /^Disconnect$/i }).click();
    await page.getByLabel(/Reason \(optional\)/i).fill("Closure integrated disconnect");
    await page.getByRole("button", { name: /^Disconnect domain$/i }).click();
    await page
      .getByText(/Primary storefront host restored to kitroom\.commerceos\.local/i)
      .waitFor({ timeout: 15000 });

    for (const port of [storefrontPort, storefrontPortB]) {
      const revoked = await localStorefrontGet(port, `${customHost}:${port}`, "/");
      assert(
        revoked.status !== 200 || !revoked.text.includes(kitBrand),
        `Disconnected host still served Kitroom on :${port}`,
      );
    }
    const delayedAct = await fetch(`${apiOrigin}/internal/domains/tls-status`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Internal-Control-Token": internalToken,
      },
      body: JSON.stringify({
        domainId: customDomainId,
        normalizedHost: customHost,
        expectedVersion: preDisconnectVersion,
        tlsStatus: "ACTIVE",
      }),
    });
    assert(delayedAct.status === 409, `Expected 409 delayed ACTIVE, got ${delayedAct.status}`);
    const denyGoneTls = await tlsProbe(disconnectedHost, caPem);
    assert(!denyGoneTls.ok, `Caddy unexpectedly served TLS for disconnected host`);
    results.checks["ui_disconnect_immediate_revocation_and_delayed_reject"] = "PASS";

    // 7. Durable worker outbox processes DOMAIN_ROUTING_INVALIDATED.
    results.outboxPublished = await waitForDomainOutboxPublished(kitTenant, customDomainId);
    assert(results.outboxPublished >= 1, "Outbox event not published");
    results.checks["worker_outbox_invalidation_published"] = "PASS";

    // 8. Redis outage continuity: authoritative PG keeps permanent subdomains live & disconnected host denied.
    if (redisContainerName) {
      docker(["stop", redisContainerName]);
      try {
        const apiSubOutage = await storefrontRequest({
          apiOrigin,
          base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
          tenantHost: "kitroom.commerceos.local",
          origin: `http://kitroom.commerceos.local:${storefrontPort}`,
          method: "GET",
          requestPath: "/api/v1/storefront/config",
        });
        const apiGoneOutage = await storefrontRequest({
          apiOrigin,
          base64Secret: config.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
          tenantHost: customHost,
          origin: `http://${customHost}:${storefrontPortB}`,
          method: "GET",
          requestPath: "/api/v1/storefront/config",
        });
        assert(
          apiSubOutage.status === 200 && apiSubOutage.json?.theme?.settings?.brandName === kitBrand,
          `API permanent subdomain failed during Redis outage: ${apiSubOutage.status}`,
        );
        assert(
          apiGoneOutage.status === 403 || apiGoneOutage.status === 404,
          `API disconnected host leaked during Redis outage: ${apiGoneOutage.status}`,
        );
        const subDuringOutage = await localStorefrontGet(
          storefrontPort,
          `kitroom.commerceos.local:${storefrontPort}`,
          "/",
        );
        const goneDuringOutage = await localStorefrontGet(
          storefrontPortB,
          `${customHost}:${storefrontPortB}`,
          "/",
        );
        assert(
          subDuringOutage.status === 200 && subDuringOutage.text.includes(kitBrand),
          `Permanent subdomain SSR failed during Redis outage: status=${subDuringOutage.status} snippet=${subDuringOutage.text.slice(0, 180)}`,
        );
        assert(
          goneDuringOutage.status !== 200 || !goneDuringOutage.text.includes(kitBrand),
          "Disconnected host leaked during Redis outage",
        );
        results.checks["redis_outage_authoritative_pg_continuity"] = "PASS";
      } finally {
        docker(["start", redisContainerName]);
      }
    }

    // 9. Persistent Compose DB remained untouched at V064.
    const afterFlyway = persistentFlywayState();
    const afterPersistent = snapshot();
    assert(afterFlyway === "064|64|0", `Persistent DB mutated: ${afterFlyway}`);
    assert(
      JSON.stringify(beforePersistent) === JSON.stringify(afterPersistent),
      "Persistent DB snapshot changed during 10C.6 integrated journey",
    );
    results.persistentFlywayAfter = afterFlyway;
    results.marker = "LIVE_10C6_CUSTOM_DOMAIN_TLS_CLOSURE_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10c6-results.json"),
      JSON.stringify(results, null, 2) + "\n",
    );
    console.log("LIVE_10C6_CUSTOM_DOMAIN_TLS_CLOSURE_OK");
  } finally {
    await browser?.close().catch(() => {});
    sfProcA?.kill();
    sfProcB?.kill();
    try {
      execFileSync("docker", ["stop", caddyName], { stdio: "ignore" });
    } catch {
      /* already stopped */
    }
    try {
      fs.rmSync(tempDir, { recursive: true, force: true });
    } catch {
      /* ignore */
    }
    stack?.server?.close();
    stack?.worker?.kill();
    stack?.backend?.kill();
    if (stack?.containers) disposeContainers(stack.containers);
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
