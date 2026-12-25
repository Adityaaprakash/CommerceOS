import { execFileSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";
import {
  apiPort,
  assert,
  disposable,
  docker,
  envFile,
  evidenceDir,
  pg,
  pgPort,
  redis,
  redisPort,
  root,
  serve,
  snapshot,
  spaPort,
  waitFor,
  widths,
} from "./verify-9c2.mjs";

const require = createRequire(path.join(root, "package.json"));
const { chromium } = require("@playwright/test");
const AxeBuilder = require("@axe-core/playwright").default;

async function register(apiOrigin, origin, email, password) {
  const response = await fetch(`${apiOrigin}/api/v1/auth/csrf`, { headers: { Origin: origin } });
  const csrf = await response.json();
  const cookies = response.headers
    .getSetCookie()
    .map((entry) => entry.split(";")[0])
    .join("; ");
  const result = await fetch(`${apiOrigin}/api/v1/auth/register`, {
    method: "POST",
    headers: {
      Origin: origin,
      Cookie: cookies,
      "Content-Type": "application/json",
      "X-CSRF-Token": csrf.csrfToken,
    },
    body: JSON.stringify({ email, password, displayName: "Monitoring verifier" }),
  });
  assert(result.status === 202, `Registration failed: ${result.status}`);
}

async function login(browser, origin, email, password) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await context.newPage();
  await page.goto(`${origin}/auth/login`);
  await page.getByLabel("Work email").fill(email);
  await page.getByLabel("Password", { exact: true }).fill(password);
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.getByRole("heading", { name: /merchant workspace/i }).waitFor();
  return { context, page };
}

async function main() {
  const config = envFile();
  const origin = `http://localhost:${spaPort}`;
  const apiOrigin = `http://127.0.0.1:${apiPort}`;
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const suffix = crypto.randomBytes(6).toString("hex");
  const manager = `mgr-9c4-${suffix}@commerceos.example`;
  const loomManager = `loom-9c4-${suffix}@commerceos.example`;
  const fulfilment = `fulfil-9c4-${suffix}@commerceos.example`;
  const before = snapshot();
  const containers = [];
  let backend, server, browser;
  fs.mkdirSync(evidenceDir, { recursive: true });

  try {
    docker(
      [
        "run",
        "-d",
        "--name",
        pg,
        "--rm",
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
    }, "disposable PostgreSQL");
    const roles = docker([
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
          !line.includes("CREATE ROLE commerceos_admin") &&
          !line.includes("ALTER ROLE commerceos_admin"),
      )
      .join("\n");
    disposable(roles, "postgres");
    disposable(
      docker(
        [
          "compose",
          "exec",
          "-T",
          "postgres",
          "pg_dump",
          "-U",
          "commerceos_admin",
          "-d",
          "commerceos",
        ],
        { maxBuffer: 64 * 1024 * 1024 },
      ),
    );
    docker(
      [
        "run",
        "-d",
        "--name",
        redis,
        "--rm",
        "-p",
        `127.0.0.1:${redisPort}:6379`,
        "redis:7.4.12-alpine",
      ],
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
      COMMERCEOS_AUTH_TRUSTED_ORIGINS_MERCHANT: origin,
    };
    backend = spawn(
      "java",
      [
        "-jar",
        path.join(root, "apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar"),
        "--spring.profiles.active=local",
        `--server.port=${apiPort}`,
      ],
      { cwd: root, env, stdio: "ignore" },
    );
    await waitFor(
      async () => (await fetch(`${apiOrigin}/actuator/health`)).status < 500,
      "backend",
    );
    server = await serve();

    const row = disposable(
      "SELECT t.id || '|' || i.id || '|' || i.variant_id || '|' || i.location_id || '|' || v.sku FROM tenants t JOIN inventory_items i ON i.tenant_id=t.id JOIN product_variants v ON v.id=i.variant_id AND v.tenant_id=t.id JOIN products p ON p.id=v.product_id AND p.tenant_id=t.id WHERE t.slug='kitroom' AND v.active AND p.status='PUBLISHED' AND i.on_hand-i.reserved-i.allocated>=6 ORDER BY i.id LIMIT 1;",
    ).split("|");
    const [tenant, inventoryId, variant, location, targetSku] = row;
    const foreignId = disposable(
      "SELECT i.id FROM inventory_items i JOIN tenants t ON t.id=i.tenant_id WHERE t.slug='loomcraft' LIMIT 1;",
    );
    const loomTenant = disposable(`SELECT tenant_id FROM inventory_items WHERE id='${foreignId}';`);
    assert(
      tenant && inventoryId && variant && location && foreignId && loomTenant,
      "Missing fixture inventory",
    );

    for (const email of [manager, loomManager, fulfilment]) {
      await register(apiOrigin, origin, email, password);
    }
    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email IN ('${manager}','${loomManager}','${fulfilment}'); INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at) SELECT gen_random_uuid(),CASE WHEN normalized_email='${loomManager}' THEN '${loomTenant}'::uuid ELSE '${tenant}'::uuid END,id,CASE WHEN normalized_email IN ('${manager}','${loomManager}') THEN 'MANAGER' ELSE 'FULFILMENT' END,'{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email IN ('${manager}','${loomManager}','${fulfilment}');`,
    );

    const fixture = execFileSync(
      "cmd.exe",
      [
        "/d",
        "/s",
        "/c",
        "apps\\backend\\mvnw.cmd -f apps\\backend\\pom.xml -B -ntp -Dtest=Live9c3ReservationFixture test",
      ],
      {
        cwd: root,
        encoding: "utf8",
        env: {
          ...env,
          COMMERCEOS_9C3_DISPOSABLE_FIXTURE: "true",
          COMMERCEOS_9C3_TENANT: tenant,
          COMMERCEOS_9C3_VARIANT: variant,
          COMMERCEOS_9C3_LOCATION: location,
        },
        maxBuffer: 10 * 1024 * 1024,
      },
    );
    assert(
      fixture.includes("BUILD SUCCESS") && fixture.includes("Tests run: 1"),
      "Reservation fixture failed",
    );

    const itemState = () =>
      JSON.parse(
        disposable(
          `SELECT json_build_object('onHand',i.on_hand,'reserved',i.reserved,'allocated',i.allocated,'quarantine',i.quarantine,'available',i.on_hand-i.reserved-i.allocated,'threshold',i.threshold,'lowStockAlertActive',i.low_stock_alert_active,'version',i.version,'movements',(SELECT count(*) FROM stock_movements m WHERE m.inventory_id=i.id),'lowStockOutbox',(SELECT count(*) FROM outbox_events o WHERE o.aggregate_id=i.id::text AND o.type='inventory.low_stock.v1'),'thresholdAudits',(SELECT count(*) FROM audit_logs a WHERE a.resource='inventory:'||i.id AND a.action='INVENTORY_THRESHOLD_UPDATED'))::text FROM inventory_items i WHERE i.id='${inventoryId}';`,
        ),
      );

    browser = await chromium.launch({ headless: true });
    const m = await login(browser, origin, manager, password);
    const errors = [];
    const consoleErrors = [];
    let expectedHttpFailure = false;
    const attach = (page) => {
      page.on("pageerror", (error) => errors.push(error.message));
      page.on("console", (msg) => {
        if (
          msg.type() === "error" &&
          !(expectedHttpFailure && /403|404|412|422|ERR_FAILED/.test(msg.text()))
        ) {
          consoleErrors.push(msg.text());
        }
      });
    };
    attach(m.page);

    // 1. Low-stock monitoring view & zero-stock distinction (C70, C74)
    await m.page
      .getByRole("navigation", { name: "Merchant workspace navigation" })
      .getByRole("link", { name: "Inventory", exact: true })
      .click();
    await m.page.getByRole("heading", { level: 1, name: "Inventory" }).waitFor();
    await m.page.getByLabel("Stock status").selectOption("true");
    await m.page
      .getByText(/Out of stock \(0 sellable/i)
      .first()
      .waitFor();
    await m.page.screenshot({
      path: path.join(evidenceDir, "9c4-low-stock-monitoring.png"),
      fullPage: false,
    });
    const listAxe = await new AxeBuilder({ page: m.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      !listAxe.violations.some((v) => ["critical", "serious"].includes(v.impact)),
      `Low-stock list axe failed: ${JSON.stringify(listAxe.violations)}`,
    );

    // Clear filter and open our reserved SKU detail
    await m.page.getByRole("button", { name: "Clear filters" }).click();
    await m.page.locator(`a[href="/inventory/${inventoryId}"]`).waitFor();
    await m.page.locator(`a[href="/inventory/${inventoryId}"]`).click();
    await m.page.getByRole("heading", { name: "Current balance" }).waitFor();
    await m.page.getByRole("heading", { name: "Commitments & quarantine visibility" }).waitFor();

    // Create real quarantine transfer (-1 on_hand, +1 quarantine) via authorized API in browser session
    const quarRes = await m.page.evaluate(
      async ({ tenant, inventoryId, operationKey }) => {
        const s = await (await fetch("/api/v1/auth/session", { credentials: "include" })).json();
        const res = await fetch("/api/v1/merchant/inventory/adjustments", {
          method: "POST",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-Tenant-Id": tenant,
            "X-CSRF-Token": s.csrfToken,
          },
          body: JSON.stringify({
            inventoryId,
            reasonCode: "QUARANTINE_MOVE",
            quantityDelta: -1,
            reason: "Damaged box seal inspection",
            operationKey,
          }),
        });
        return res.status;
      },
      { tenant, inventoryId, operationKey: `quar-9c4-${suffix}` },
    );
    assert(quarRes === 200, `Quarantine setup failed: ${quarRes}`);
    await m.page.getByRole("button", { name: "Refresh", exact: true }).click();
    await m.page.getByText("Quarantined: 1").waitFor();
    await m.page.getByText("Damaged box seal inspection").first().waitFor();
    const afterQuar = itemState();
    assert(
      afterQuar.reserved >= 2 &&
        afterQuar.quarantine >= 1 &&
        afterQuar.available === afterQuar.onHand - afterQuar.reserved - afterQuar.allocated,
      "Balance invariant broken after reservation + quarantine",
    );
    await m.page.screenshot({
      path: path.join(evidenceDir, "9c4-quarantine-history.png"),
      fullPage: true,
    });

    // 2. Threshold update at exact boundary (available === threshold), If-Match, outbox & zero fake movement (C68-C72)
    await m.page.getByRole("button", { name: "Edit threshold" }).click();
    const thDialog = m.page.getByRole("dialog", { name: "Edit low-stock threshold" });
    await thDialog.waitFor();
    const thInput = thDialog.getByLabel(/Low-stock threshold/);
    await thInput.fill(String(afterQuar.available));
    await thDialog.getByRole("button", { name: "Save threshold" }).click();
    await m.page.getByText("Threshold updated", { exact: true }).waitFor();

    const afterTh = itemState();
    assert(
      afterTh.threshold === afterQuar.available &&
        afterTh.version === afterQuar.version + 1 &&
        afterTh.lowStockAlertActive === true &&
        afterTh.movements === afterQuar.movements &&
        afterTh.lowStockOutbox === afterQuar.lowStockOutbox + 1 &&
        afterTh.thresholdAudits === afterQuar.thresholdAudits + 1,
      `Threshold invariants mismatch: before=${JSON.stringify(afterQuar)}, after=${JSON.stringify(afterTh)}`,
    );
    await m.page.getByText(/Active low-stock episode/i).waitFor();
    const detailAxe = await new AxeBuilder({ page: m.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      !detailAxe.violations.some((v) => ["critical", "serious"].includes(v.impact)),
      `Detail axe failed: ${JSON.stringify(detailAxe.violations)}`,
    );
    await m.page.screenshot({
      path: path.join(evidenceDir, "9c4-stock-commitments.png"),
      fullPage: false,
    });

    // Verify stale If-Match 412 and cross-tenant 404 on PATCH /threshold
    expectedHttpFailure = true;
    const securityStatuses = await m.page.evaluate(
      async ({ tenant, inventoryId, foreignId }) => {
        const s = await (await fetch("/api/v1/auth/session", { credentials: "include" })).json();
        const headers = (ver) => ({
          "Content-Type": "application/json",
          "X-Tenant-Id": tenant,
          "X-CSRF-Token": s.csrfToken,
          "If-Match": ver,
        });
        const stale = await fetch(`/api/v1/merchant/inventory/${inventoryId}/threshold`, {
          method: "PATCH",
          credentials: "include",
          headers: headers('"1"'),
          body: JSON.stringify({ threshold: 1 }),
        });
        const cross = await fetch(`/api/v1/merchant/inventory/${foreignId}/threshold`, {
          method: "PATCH",
          credentials: "include",
          headers: headers('"1"'),
          body: JSON.stringify({ threshold: 1 }),
        });
        return { stale: stale.status, cross: cross.status };
      },
      { tenant, inventoryId, foreignId },
    );
    expectedHttpFailure = false;
    assert(
      securityStatuses.stale === 412 && securityStatuses.cross === 404,
      `Expected 412/404, got ${JSON.stringify(securityStatuses)}`,
    );

    // 3. Restocking removes item from ?lowStock=true & preserves filter context (C74-C75)
    await m.page.goto(`${origin}/inventory?lowStock=true`);
    await m.page.locator(`a[href="/inventory/${inventoryId}"]`).waitFor();
    await m.page.getByRole("button", { name: `Adjust stock for ${targetSku}` }).click();
    const adjDialog = m.page.getByRole("dialog", { name: "Adjust stock" });
    await adjDialog.getByLabel(/Adjustment reason/).waitFor();
    await m.page.waitForFunction(() => !document.querySelector('[role="dialog"] button[disabled]'));
    await adjDialog.getByLabel(/Adjustment reason/).selectOption("RESTOCK");
    await adjDialog.getByLabel(/Quantity change/).fill("2");
    await adjDialog.getByLabel(/Reason details/).fill("Replenished above threshold");
    await adjDialog.getByRole("button", { name: "Save adjustment" }).click();
    await m.page.getByText("Stock adjusted", { exact: true }).waitFor();
    await m.page.waitForFunction(
      (id) => !document.querySelector(`a[href="/inventory/${id}"]`),
      inventoryId,
    );

    // 4. Responsive checks across 8 widths & mobile screenshot (C85)
    for (const width of widths) {
      await m.page.setViewportSize({ width, height: 800 });
      assert(
        await m.page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1),
        `Overflow at ${width}px`,
      );
    }
    await m.page.goto(`${origin}/inventory/${inventoryId}`);
    await m.page.getByRole("heading", { name: "Current balance" }).waitFor();
    await m.page.setViewportSize({ width: 360, height: 800 });
    await m.page.screenshot({
      path: path.join(evidenceDir, "9c4-monitoring-mobile.png"),
      fullPage: true,
    });
    await m.context.close();

    // Loomcraft tenant isolation check (C84)
    const lm = await login(browser, origin, loomManager, password);
    attach(lm.page);
    await lm.page
      .getByRole("navigation", { name: "Merchant workspace navigation" })
      .getByRole("link", { name: "Inventory", exact: true })
      .click();
    await lm.page.locator(`a[href="/inventory/${foreignId}"]`).waitFor();
    assert(
      (await lm.page.locator(`a[href="/inventory/${inventoryId}"]`).count()) === 0,
      "Kitroom item leaked into Loomcraft inventory list",
    );
    await lm.context.close();

    // 5. FULFILMENT unauthorized threshold check (C73)
    const f = await login(browser, origin, fulfilment, password);
    attach(f.page);
    await f.page.goto(`${origin}/inventory/${inventoryId}`);
    await f.page.getByRole("heading", { name: "Current balance" }).waitFor();
    assert(
      (await f.page.getByRole("button", { name: "Edit threshold" }).count()) === 0,
      "FULFILMENT saw Edit threshold button",
    );
    expectedHttpFailure = true;
    const fulfilPatchStatus = await f.page.evaluate(
      async ({ tenant, inventoryId, version }) => {
        const s = await (await fetch("/api/v1/auth/session", { credentials: "include" })).json();
        const res = await fetch(`/api/v1/merchant/inventory/${inventoryId}/threshold`, {
          method: "PATCH",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-Tenant-Id": tenant,
            "X-CSRF-Token": s.csrfToken,
            "If-Match": `"${version}"`,
          },
          body: JSON.stringify({ threshold: 1 }),
        });
        return res.status;
      },
      { tenant, inventoryId, version: afterTh.version },
    );
    expectedHttpFailure = false;
    assert(
      fulfilPatchStatus === 403,
      `FULFILMENT PATCH threshold expected 403, got ${fulfilPatchStatus}`,
    );
    await f.context.close();

    assert(errors.length === 0, `Page errors: ${errors.join(" | ")}`);
    assert(consoleErrors.length === 0, `Console errors: ${consoleErrors.join(" | ")}`);
    const after = snapshot();
    assert(before === after, "Persistent database mutated");

    fs.writeFileSync(
      path.join(evidenceDir, "9c4-monitoring-verification.json"),
      JSON.stringify(
        {
          marker: "LIVE_9C4_INVENTORY_MONITORING_OK",
          targetSku,
          afterQuarantineAndReservation: afterQuar,
          afterThresholdUpdate: afterTh,
          staleIfMatchStatus: securityStatuses.stale,
          crossTenantThresholdStatus: securityStatuses.cross,
          fulfilmentThresholdStatus: fulfilPatchStatus,
          restockLeftLowStockFilter: true,
          widths,
          axeListCriticalSerious: 0,
          axeListTotal: listAxe.violations.length,
          axeDetailCriticalSerious: 0,
          axeDetailTotal: detailAxe.violations.length,
          consoleErrors,
          pageErrors: errors,
          persistentBefore: JSON.parse(before),
          persistentAfter: JSON.parse(after),
        },
        null,
        2,
      ) + "\n",
    );
    console.log("LIVE_9C4_INVENTORY_MONITORING_OK");
  } finally {
    if (browser) await browser.close();
    if (server) await new Promise((resolve) => server.close(resolve));
    if (backend) backend.kill();
    for (const container of containers.reverse()) {
      try {
        docker(["rm", "-f", container], { stdio: "ignore" });
      } catch {
        /* ignore */
      }
    }
  }
}

main().catch((err) => {
  console.error(err);
  process.exitCode = 1;
});
