import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import tls from "node:tls";
import { assert, disposable, root, snapshot } from "./verify-9c2.mjs";
import { disposeContainers } from "./verify-9c5.mjs";
import { bootDisposableOrdersStack } from "./orders-e2e-helpers.mjs";

const evidenceDir = path.join(root, "docs/evidence/phase-10c");
const caddyHttpsPort = 28443;

function sqlLiteral(value) {
  return `'${String(value).replace(/'/g, "''")}'`;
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

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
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
      /* Trigger lazy Caddy internal PKI initialization */
      await tlsProbe(sniHost, null);
    }
    await sleep(400);
  }
  throw new Error("Timed out waiting for ephemeral Caddy local root CA cert");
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
          issuer: cert?.issuer?.CN ?? "",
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

async function main() {
  fs.mkdirSync(evidenceDir, { recursive: true });
  const beforePersistent = snapshot();
  const beforeFlyway = persistentFlywayState();
  assert(
    beforeFlyway === "064|64|0",
    `Expected persistent DB at V064 (064|64|0), got ${beforeFlyway}`,
  );

  const internalToken = crypto.randomBytes(32).toString("base64url");
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), "cos-10c4-caddy-"));
  const caddyfilePath = path.join(tempDir, "Caddyfile.10c4");
  const caOutPath = path.join(tempDir, "caddy-local-root.crt");
  const caddyName = `cos-10c4-caddy-${crypto.randomBytes(3).toString("hex")}`;

  const stack = await bootDisposableOrdersStack({
    withWorker: false,
    extraEnv: {
      COMMERCEOS_FLYWAY_ENABLED: "true",
      COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN: internalToken,
    },
  });

  const results = {
    startedAt: new Date().toISOString(),
    marker: "PENDING",
    checks: {},
    persistentFlywayBefore: beforeFlyway,
    caddyImage: "caddy:2.11.9-alpine",
    productionAcmeUsed: false,
    hostTrustStoreModified: false,
  };

  try {
    const { apiOrigin } = stack;
    const apiPort = new URL(apiOrigin).port;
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
\t\treverse_proxy host.docker.internal:${apiPort} {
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

    const suffix = crypto.randomBytes(3).toString("hex");
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");
    const verifiedHost = `shop.tls-ok-${suffix}.example`;
    const pendingHost = `shop.tls-pend-${suffix}.example`;
    const disconnectedHost = `shop.tls-disc-${suffix}.example`;
    const verifiedId = crypto.randomUUID();
    const pendingId = crypto.randomUUID();
    const discId = crypto.randomUUID();

    disposable(
      `INSERT INTO public.tenant_domains(id,tenant_id,normalized_host,domain_type,challenge_hash,challenge_generation,status,verified_at,tls_status,primary_flag,routing_enabled,version,verification_attempts,created_at,updated_at) VALUES
       (${sqlLiteral(verifiedId)}::uuid,${sqlLiteral(kitTenant)}::uuid,${sqlLiteral(verifiedHost)},'CUSTOM',NULL,1,'VERIFIED',now(),'PENDING',false,false,2,1,now(),now()),
       (${sqlLiteral(pendingId)}::uuid,${sqlLiteral(kitTenant)}::uuid,${sqlLiteral(pendingHost)},'CUSTOM','${"a".repeat(64)}',1,'PENDING',NULL,'PENDING',false,false,1,0,now(),now()),
       (${sqlLiteral(discId)}::uuid,${sqlLiteral(kitTenant)}::uuid,${sqlLiteral(disconnectedHost)},'CUSTOM',NULL,1,'DISCONNECTED',now(),'REVOKED',false,false,3,1,now(),now());`,
    );

    // 1. Auth & cookie boundary checks on all internal endpoints.
    const unauthEligible = await fetch(
      `${apiOrigin}/internal/domains/tls-eligible?domain=${verifiedHost}`,
    );
    const unauthStatus = await fetch(`${apiOrigin}/internal/domains/tls-status`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        domainId: verifiedId,
        normalizedHost: verifiedHost,
        expectedVersion: 2,
        tlsStatus: "ACTIVE",
      }),
    });
    const unauthTarget = await fetch(
      `${apiOrigin}/internal/domains/routing-target?domain=${verifiedHost}`,
    );
    assert(
      unauthEligible.status === 401 && unauthStatus.status === 401 && unauthTarget.status === 401,
      `Expected 401 unauth internal endpoints, got ${unauthEligible.status}/${unauthStatus.status}/${unauthTarget.status}`,
    );
    const cookieRejected = await fetch(
      `${apiOrigin}/internal/domains/tls-eligible?domain=${verifiedHost}`,
      {
        headers: {
          "X-Internal-Control-Token": internalToken,
          Cookie: "__Host-cos_merchant=forged",
        },
      },
    );
    assert(
      cookieRejected.status === 403,
      `Expected 403 cookie rejection, got ${cookieRejected.status}`,
    );
    results.checks["internal_auth_and_cookie_rejection"] = "PASS";

    // 2. Protected & unverified hosts denied by backend oracle.
    const localhostRes = await fetch(
      `${apiOrigin}/internal/domains/tls-eligible?domain=localhost`,
      {
        headers: { "X-Internal-Control-Token": internalToken },
      },
    );
    const protectedRes = await fetch(
      `${apiOrigin}/internal/domains/tls-eligible?domain=api.internal`,
      {
        headers: { "X-Internal-Control-Token": internalToken },
      },
    );
    const pendingRes = await fetch(
      `${apiOrigin}/internal/domains/tls-eligible?domain=${pendingHost}`,
      {
        headers: { "X-Internal-Control-Token": internalToken },
      },
    );
    const discRes = await fetch(
      `${apiOrigin}/internal/domains/tls-eligible?domain=${disconnectedHost}`,
      {
        headers: { "X-Internal-Control-Token": internalToken },
      },
    );
    assert(
      localhostRes.status === 400 &&
        protectedRes.status === 403 &&
        pendingRes.status === 404 &&
        discRes.status === 404,
      `Unexpected oracle statuses: localhost=${localhostRes.status} protected=${protectedRes.status} pending=${pendingRes.status} disc=${discRes.status}`,
    );
    const targetRes = await fetch(
      `${apiOrigin}/internal/domains/routing-target?domain=${verifiedHost}`,
      {
        headers: { "X-Internal-Control-Token": internalToken },
      },
    );
    const targetJson = await targetRes.json();
    assert(
      targetRes.status === 200 && targetJson.status === "NOT_CONFIGURED",
      `Expected NOT_CONFIGURED routing target, got ${targetRes.status} ${JSON.stringify(targetJson)}`,
    );
    results.checks["oracle_denies_protected_pending_disconnected"] = "PASS";

    // 3. First trigger verified host handshake so Caddy generates its ephemeral local CA, then extract ONLY to temp dir.
    const caPem = await waitForLocalCa(caddyName, verifiedHost, caOutPath);

    // 4. Scoped CA-verified TLS handshake succeeds for verified custom host & permanent subdomain; ask alone leaves PENDING|false.
    const okCustom = await tlsProbe(verifiedHost, caPem);
    assert(
      okCustom.ok && okCustom.authorized,
      `Caddy TLS failed for verified custom host: ${JSON.stringify(okCustom)}`,
    );
    assert(
      okCustom.subjectAltName.includes(verifiedHost),
      `Cert SAN missing ${verifiedHost}: ${okCustom.subjectAltName}`,
    );
    const afterAskState = disposable(
      `SELECT tls_status || '|' || routing_enabled::text FROM public.tenant_domains WHERE id = ${sqlLiteral(verifiedId)}::uuid;`,
    );
    assert(
      afterAskState === "PENDING|false",
      `Caddy ask mutated DB state unexpectedly: ${afterAskState}`,
    );

    const okSubdomain = await tlsProbe("kitroom.commerceos.local", caPem);
    assert(
      okSubdomain.ok && okSubdomain.authorized,
      `Caddy TLS failed for permanent subdomain: ${JSON.stringify(okSubdomain)}`,
    );
    results.checks["caddy_on_demand_tls_local_ca_verified_hosts_pass"] = "PASS";
    results.checks["ask_alone_never_activates_routing"] = "PASS";

    // 5. Real Caddy on-demand TLS denies pending, disconnected, and suspended-tenant hosts.
    const denyPending = await tlsProbe(pendingHost, caPem);
    const denyDisc = await tlsProbe(disconnectedHost, caPem);
    disposable(
      `UPDATE public.tenants SET status = 'SUSPENDED' WHERE id = ${sqlLiteral(loomTenant)}::uuid;`,
    );
    const denySuspended = await tlsProbe("loomcraft.commerceos.local", caPem);
    assert(
      !denyPending.ok && !denyDisc.ok && !denySuspended.ok,
      `Expected TLS handshake denial: pending=${JSON.stringify(denyPending)} disc=${JSON.stringify(denyDisc)} suspended=${JSON.stringify(denySuspended)}`,
    );
    results.checks["caddy_on_demand_tls_denies_pending_disconnected_suspended"] = "PASS";

    // 6. Version-/host-bound internal TLS status update & delayed-activation rejection after disconnect.
    const provUpdate = await fetch(`${apiOrigin}/internal/domains/tls-status`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Internal-Control-Token": internalToken,
      },
      body: JSON.stringify({
        domainId: verifiedId,
        normalizedHost: verifiedHost,
        expectedVersion: 2,
        tlsStatus: "PROVISIONING",
        reason: "local-caddy-issued",
      }),
    });
    const provJson = await provUpdate.json();
    assert(
      provUpdate.status === 200 && provJson.routingEnabled === false,
      `PROVISIONING failed: ${provUpdate.status} ${JSON.stringify(provJson)}`,
    );

    const activeUpdate = await fetch(`${apiOrigin}/internal/domains/tls-status`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Internal-Control-Token": internalToken,
      },
      body: JSON.stringify({
        domainId: verifiedId,
        normalizedHost: verifiedHost,
        expectedVersion: provJson.version,
        tlsStatus: "ACTIVE",
        reason: "local-caddy-verified",
      }),
    });
    const activeJson = await activeUpdate.json();
    assert(
      activeUpdate.status === 200 &&
        activeJson.routingEnabled === true &&
        activeJson.tlsStatus === "ACTIVE",
      `ACTIVE failed: ${activeUpdate.status} ${JSON.stringify(activeJson)}`,
    );

    const staleReplay = await fetch(`${apiOrigin}/internal/domains/tls-status`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Internal-Control-Token": internalToken,
      },
      body: JSON.stringify({
        domainId: verifiedId,
        normalizedHost: verifiedHost,
        expectedVersion: provJson.version,
        tlsStatus: "FAILED",
      }),
    });
    assert(staleReplay.status === 409, `Expected 409 stale replay, got ${staleReplay.status}`);

    const discDelayed = await fetch(`${apiOrigin}/internal/domains/tls-status`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Internal-Control-Token": internalToken,
      },
      body: JSON.stringify({
        domainId: discId,
        normalizedHost: disconnectedHost,
        expectedVersion: 3,
        tlsStatus: "ACTIVE",
      }),
    });
    assert(
      discDelayed.status === 409,
      `Expected 409 delayed ACTIVE on disconnected domain, got ${discDelayed.status}`,
    );
    results.checks["version_host_bound_tls_lifecycle_and_delayed_reject"] = "PASS";

    // 7. Persistent DB untouched.
    const afterFlyway = persistentFlywayState();
    const afterPersistent = snapshot();
    assert(afterFlyway === "064|64|0", `Persistent DB mutated: ${afterFlyway}`);
    assert(
      JSON.stringify(beforePersistent) === JSON.stringify(afterPersistent),
      "Persistent DB snapshot changed during 10C.4 live check",
    );
    results.persistentFlywayAfter = afterFlyway;
    results.marker = "LIVE_10C4_ON_DEMAND_TLS_ELIGIBILITY_OK";
    results.completedAt = new Date().toISOString();
    fs.writeFileSync(
      path.join(evidenceDir, "verify-10c4-results.json"),
      JSON.stringify(results, null, 2) + "\n",
    );
    console.log("LIVE_10C4_ON_DEMAND_TLS_ELIGIBILITY_OK");
  } finally {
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
