import { execFileSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import { createRequire } from "node:module";
import path from "node:path";
import { assert, disposable, root, snapshot, spaPort } from "./verify-9c2.mjs";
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

function sqlLiteral(value) {
  return `'${String(value).replace(/'/g, "''")}'`;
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
    await new Promise((r) => setTimeout(r, 300));
  }
  throw new Error(`Timed out waiting for ${url}`);
}

async function waitForDomainOutboxPublished(tenantId, domainId, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const published = Number.parseInt(
      disposable(
        `SELECT COUNT(*)::int FROM public.outbox_events WHERE tenant_id = ${sqlLiteral(tenantId)}::uuid AND type = 'DOMAIN_ROUTING_INVALIDATED' AND aggregate_id = ${sqlLiteral(domainId)} AND state = 'PUBLISHED';`,
      ),
      10,
    );
    if (published >= 1) return published;
    await new Promise((r) => setTimeout(r, 400));
  }
  throw new Error(`Timed out waiting for PUBLISHED DOMAIN_ROUTING_INVALIDATED outbox event`);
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

  const stack = await bootDisposableOrdersStack({
    withWorker: true,
    extraEnv: {
      COMMERCEOS_FLYWAY_ENABLED: "true",
      COMMERCEOS_STOREFRONT_PREVIEW_SCHEME: "http",
      COMMERCEOS_STOREFRONT_PREVIEW_PORT: String(storefrontPort),
      COMMERCEOS_AUTH_MERCHANT_ORIGINS: `http://localhost:${spaPort}`,
      COMMERCEOS_WORKER_OUTBOX_POLL_DELAY_MS: "500",
    },
  });

  let sfProcA;
  let sfProcB;
  let browser;
  const results = {
    startedAt: new Date().toISOString(),
    marker: "PENDING",
    checks: {},
    outboxPublished: 0,
    persistentFlywayBefore: beforeFlyway,
  };

  try {
    const { origin, apiOrigin, config } = stack;
    sfProcA = startStorefrontServer(storefrontPort, apiOrigin, config);
    sfProcB = startStorefrontServer(storefrontPortB, apiOrigin, config);
    await Promise.all([
      waitForHttp(`http://127.0.0.1:${storefrontPort}/robots.txt`),
      waitForHttp(`http://127.0.0.1:${storefrontPortB}/robots.txt`),
    ]);

    const suffix = crypto.randomBytes(3).toString("hex");
    const password = `DomPass#${suffix}2026`;
    const ownerEmail = `dom-owner-${suffix}@commerceos.example`;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const customHost = `shop.kitroom-c3-${suffix}.example`;
    const customDomainId = crypto.randomUUID();
    await registerMerchantUser(apiOrigin, origin, ownerEmail, password, "Domain Owner");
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

    // 1. Seed DNS-verified custom domain with routing_enabled=false & tls_status=PENDING -> MUST NOT route!
    disposable(
      `INSERT INTO public.tenant_domains(id,tenant_id,normalized_host,domain_type,challenge_hash,challenge_generation,status,verified_at,tls_status,primary_flag,routing_enabled,version,verification_attempts,created_at,updated_at)
       VALUES (${sqlLiteral(customDomainId)}::uuid,${sqlLiteral(kitTenant)}::uuid,${sqlLiteral(customHost)},'CUSTOM',NULL,1,'VERIFIED',now(),'PENDING',false,false,2,1,now(),now());`,
    );
    for (const port of [storefrontPort, storefrontPortB]) {
      const denied = await localStorefrontGet(port, `${customHost}:${port}`, "/");
      assert(
        denied.status !== 200 || !denied.text.includes(kitBrand),
        `DNS-only custom domain unexpectedly routed Kitroom on :${port}`,
      );
    }
    results.checks["dns_only_custom_domain_blocked_both_nodes"] = "PASS";

    // 2. Activate TLS + routing_enabled=true & promote to primary -> BOTH nodes route Kitroom; Loomcraft isolated.
    disposable(
      `UPDATE public.tenant_domains SET primary_flag = false WHERE tenant_id = ${sqlLiteral(kitTenant)}::uuid AND domain_type = 'SUBDOMAIN';
       UPDATE public.tenant_domains SET tls_status = 'ACTIVE', routing_enabled = true, primary_flag = true, version = version + 1 WHERE id = ${sqlLiteral(customDomainId)}::uuid;`,
    );
    for (const port of [storefrontPort, storefrontPortB]) {
      const customRes = await localStorefrontGet(port, `${customHost}:${port}`, "/");
      assert(
        customRes.status === 200 && customRes.text.includes(kitBrand),
        `Active custom domain failed to serve Kitroom on :${port} (status=${customRes.status})`,
      );
      assert(
        customRes.text.includes(customHost),
        `Canonical/metadata on :${port} did not reflect ${customHost}`,
      );
      const setCookies = customRes.headers["set-cookie"] ?? [];
      for (const sc of setCookies) {
        assert(
          !/;\s*domain=/i.test(sc),
          `Cross-domain cookie attribute leaked on ${customHost}: ${sc}`,
        );
      }
      const loomRes = await localStorefrontGet(port, `loomcraft.commerceos.local:${port}`, "/");
      assert(
        loomRes.status === 200 &&
          loomRes.text.includes(loomBrand) &&
          !loomRes.text.includes(kitBrand),
        `Loomcraft isolation failed on :${port}`,
      );
      const spoofRes = await localStorefrontGet(port, `${customHost}:${port}`, "/", {
        "X-Tenant-Id": kitTenant,
      });
      assert(
        spoofRes.status !== 200 || !spoofRes.text.includes(kitBrand),
        `X-Tenant-Id spoof was not rejected on :${port}`,
      );
    }
    results.checks["active_custom_domain_routed_both_nodes_isolated"] = "PASS";
    results.checks["host_only_cookies_and_spoof_rejection"] = "PASS";

    // 3. Log in as OWNER, confirm list + fail-closed Phase 10E register, then execute real HTTP disconnect.
    browser = await chromium.launch({
      headless: true,
      args: ["--host-resolver-rules=MAP *.commerceos.local 127.0.0.1"],
    });
    const { page } = await enrollAndLogin(browser, origin, ownerEmail, password, /Kitroom/i);

    const listRes = await apiFetchInPage(page, "/merchant/domains", kitTenant, { method: "GET" });
    assert(
      listRes.status === 200,
      `GET /merchant/domains failed: ${listRes.status} ${listRes.text}`,
    );
    const listJson = JSON.parse(listRes.text);
    assert(
      listJson.customDomainEntitlementStatus === "BLOCKED_BY_PENDING_PHASE_10E",
      `Expected honest 10E gate status, got ${listJson.customDomainEntitlementStatus}`,
    );
    const subRow = listJson.domains.find((d) => d.domainType === "SUBDOMAIN");
    assert(
      subRow && subRow.permanent === true && subRow.removable === false,
      "Permanent subdomain metadata invalid",
    );
    const customRow = listJson.domains.find((d) => d.id === customDomainId);
    assert(customRow, "Seeded custom domain missing from GET /merchant/domains");

    const regBlocked = await apiFetchInPage(page, "/merchant/domains", kitTenant, {
      method: "POST",
      body: { hostname: `blocked-${suffix}.example` },
    });
    assert(
      regBlocked.status === 403,
      `Expected fail-closed 403 on register, got ${regBlocked.status}`,
    );
    results.checks["phase_10e_fail_closed_preserved"] = "PASS";

    const discRes = await apiFetchInPage(
      page,
      `/merchant/domains/${customDomainId}/disconnect`,
      kitTenant,
      {
        method: "POST",
        extraHeaders: { "If-Match": `"${customRow.version}"` },
        body: { reason: "Live multi-instance disconnect verification" },
      },
    );
    assert(discRes.status === 200, `Disconnect failed: ${discRes.status} ${discRes.text}`);
    const discJson = JSON.parse(discRes.text);
    assert(
      discJson.restoredPrimarySubdomain === "kitroom.commerceos.local",
      "Primary subdomain not restored",
    );
    assert(discJson.domain.status === "DISCONNECTED", "Domain status not DISCONNECTED");
    assert(discJson.domain.routingEnabled === false, "routingEnabled not false after disconnect");
    results.checks["atomic_disconnect_restores_primary_subdomain"] = "PASS";

    // 4. Immediately verify BOTH storefront instances reject disconnected host while subdomain & Loomcraft stay live.
    for (const port of [storefrontPort, storefrontPortB]) {
      const revoked = await localStorefrontGet(port, `${customHost}:${port}`, "/");
      assert(
        revoked.status !== 200 || !revoked.text.includes(kitBrand),
        `Disconnected host still routed Kitroom on :${port}`,
      );
      const subStillOk = await localStorefrontGet(port, `kitroom.commerceos.local:${port}`, "/");
      assert(
        subStillOk.status === 200 && subStillOk.text.includes(kitBrand),
        `Permanent subdomain broken on :${port}`,
      );
      const loomStillOk = await localStorefrontGet(port, `loomcraft.commerceos.local:${port}`, "/");
      assert(
        loomStillOk.status === 200 && loomStillOk.text.includes(loomBrand),
        `Loomcraft broken after Kitroom disconnect on :${port}`,
      );
    }
    results.checks["immediate_disconnect_revocation_both_nodes"] = "PASS";

    // 5. Verify durable outbox handler processed DOMAIN_ROUTING_INVALIDATED.
    results.outboxPublished = await waitForDomainOutboxPublished(kitTenant, customDomainId);
    assert(results.outboxPublished >= 1, "Expected DOMAIN_ROUTING_INVALIDATED outbox PUBLISHED");
    results.checks["durable_outbox_invalidation_published"] = "PASS";

    // 6. Verify persistent Compose DB remained untouched at V064.
    const afterFlyway = persistentFlywayState();
    const afterPersistent = snapshot();
    assert(afterFlyway === "064|64|0", `Persistent DB mutated: ${afterFlyway}`);
    assert(
      JSON.stringify(beforePersistent) === JSON.stringify(afterPersistent),
      "Persistent DB snapshot changed during disposable live verification",
    );
    results.persistentFlywayAfter = afterFlyway;
    results.marker = "LIVE_10C3_CUSTOM_DOMAIN_ROUTING_DISCONNECTION_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10c3-results.json"),
      JSON.stringify(results, null, 2) + "\n",
    );
    console.log("LIVE_10C3_CUSTOM_DOMAIN_ROUTING_DISCONNECTION_OK");
  } finally {
    await browser?.close().catch(() => {});
    sfProcA?.kill();
    sfProcB?.kill();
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
