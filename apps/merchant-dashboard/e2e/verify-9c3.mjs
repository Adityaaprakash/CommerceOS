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
    body: JSON.stringify({ email, password, displayName: "Inventory verifier" }),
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

async function showInventory(page, origin, inventoryId) {
  await page.goto(`${origin}/inventory/${inventoryId}`);
  await page.getByRole("heading", { name: "Current balance" }).waitFor();
}

async function openAdjustment(page) {
  await page.getByRole("button", { name: "Adjust stock", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "Adjust stock" });
  await dialog.getByLabel(/Adjustment reason/).waitFor();
  await dialog.getByRole("button", { name: "Save adjustment" }).waitFor({ state: "visible" });
  await page.waitForFunction(() => !document.querySelector('[role="dialog"] button[disabled]'));
  return dialog;
}

async function fill(dialog, reason, quantity, note) {
  await dialog.getByLabel(/Adjustment reason/).selectOption(reason);
  await dialog.getByLabel(/Quantity change/).fill(String(quantity));
  await dialog.getByLabel(/Reason details/).fill(note);
}

async function main() {
  const config = envFile();
  const origin = `http://localhost:${spaPort}`;
  const apiOrigin = `http://127.0.0.1:${apiPort}`;
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const suffix = crypto.randomBytes(6).toString("hex");
  const manager = `manager-${suffix}@commerceos.example`;
  const loomManager = `loom-manager-${suffix}@commerceos.example`;
  const fulfilment = `fulfil-${suffix}@commerceos.example`;
  const catalog = `catalog-${suffix}@commerceos.example`;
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
      "SELECT t.id || '|' || i.id || '|' || i.variant_id || '|' || i.location_id FROM tenants t JOIN inventory_items i ON i.tenant_id=t.id JOIN product_variants v ON v.id=i.variant_id AND v.tenant_id=t.id JOIN products p ON p.id=v.product_id AND p.tenant_id=t.id WHERE t.slug='kitroom' AND v.active AND p.status='PUBLISHED' AND i.on_hand-i.reserved-i.allocated>=4 ORDER BY i.id LIMIT 1;",
    ).split("|");
    const [tenant, inventoryId, variant, location] = row;
    const foreignId = disposable(
      "SELECT i.id FROM inventory_items i JOIN tenants t ON t.id=i.tenant_id WHERE t.slug='loomcraft' LIMIT 1;",
    );
    const loomTenant = disposable(`SELECT tenant_id FROM inventory_items WHERE id='${foreignId}';`);
    assert(
      tenant && inventoryId && variant && location && foreignId && loomTenant,
      "Missing fixture inventory",
    );
    for (const email of [manager, loomManager, fulfilment, catalog])
      await register(apiOrigin, origin, email, password);
    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email IN ('${manager}','${loomManager}','${fulfilment}','${catalog}'); INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at) SELECT gen_random_uuid(),CASE WHEN normalized_email='${loomManager}' THEN '${loomTenant}'::uuid ELSE '${tenant}'::uuid END,id,CASE WHEN normalized_email IN ('${manager}','${loomManager}') THEN 'MANAGER' WHEN normalized_email='${fulfilment}' THEN 'FULFILMENT' ELSE 'CATALOG' END,'{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email IN ('${manager}','${loomManager}','${fulfilment}','${catalog}');`,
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
      "Reservation fixture did not pass",
    );
    const state = () =>
      JSON.parse(
        disposable(
          `SELECT json_build_object('onHand',i.on_hand,'reserved',i.reserved,'allocated',i.allocated,'quarantine',i.quarantine,'movements',(SELECT count(*) FROM stock_movements m WHERE m.inventory_id=i.id),'adjustments',(SELECT count(*) FROM inventory_adjustments a WHERE a.inventory_id=i.id),'audit',(SELECT count(*) FROM audit_logs a WHERE a.resource='inventory:'||i.id AND a.action='INVENTORY_ADJUSTED' AND a.result='SUCCESS'),'orders',(SELECT count(*) FROM orders),'payments',(SELECT count(*) FROM payment_transactions),'shipments',(SELECT count(*) FROM shipments))::text FROM inventory_items i WHERE i.id='${inventoryId}';`,
        ),
      );
    const committed = state();
    assert(committed.reserved >= 2, "Real reservation was not persisted");
    browser = await chromium.launch({ headless: true });
    const a = await login(browser, origin, manager, password);
    const b = await login(browser, origin, manager, password);
    const errors = [];
    const consoleErrors = [];
    let expectedFailure = false;
    const track = (page) => {
      page.on("pageerror", (error) => errors.push(error.message));
      page.on("console", (message) => {
        if (
          message.type() === "error" &&
          !(expectedFailure && /409|403|404|ERR_FAILED/.test(message.text()))
        )
          consoleErrors.push(message.text());
      });
    };
    for (const page of [a.page, b.page]) track(page);
    await showInventory(a.page, origin, inventoryId);
    await showInventory(b.page, origin, inventoryId);
    for (const page of [a.page, b.page]) {
      const tile = page.getByText("On hand", { exact: true }).locator("..");
      assert(
        (await tile.locator("p").nth(1).innerText()) === String(committed.onHand),
        "Sessions did not load the same initial balance",
      );
    }
    const conflict = await openAdjustment(a.page);
    const invalidDelta = -(committed.onHand - committed.reserved - committed.allocated + 1);
    await fill(conflict, "COUNT_CORRECTION", invalidDelta, "Check committed stock");
    await a.page.screenshot({ path: path.join(evidenceDir, "9c3-adjustment-dialog.png") });
    const axe = await new AxeBuilder({ page: a.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      !axe.violations.some((v) => ["critical", "serious"].includes(v.impact)),
      `Adjustment accessibility violations: ${JSON.stringify(axe.violations)}`,
    );
    const responsePromise = a.page.waitForResponse(
      (response) =>
        response.url().endsWith("/merchant/inventory/adjustments") &&
        response.request().method() === "POST",
    );
    expectedFailure = true;
    await conflict.getByRole("button", { name: "Save adjustment" }).click();
    const response = await responsePromise;
    const body = await response.json();
    assert(
      response.status() === 409 && body.code === "STOCK_UNAVAILABLE",
      `Expected commitment 409, got ${response.status()} ${body.code}`,
    );
    await conflict.getByText("Stock could not be adjusted").waitFor();
    expectedFailure = false;
    assert(
      (await conflict.getByLabel(/Quantity change/).inputValue()) === String(invalidDelta),
      "Conflict discarded input",
    );
    assert(
      JSON.stringify(state()) === JSON.stringify(committed),
      "Rejected adjustment changed persisted state",
    );
    await a.page.screenshot({ path: path.join(evidenceDir, "9c3-commitment-conflict.png") });
    await conflict.getByRole("button", { name: "Refresh stock" }).click();
    await conflict.getByRole("button", { name: "Cancel" }).click();
    const first = await openAdjustment(a.page);
    const second = await openAdjustment(b.page);
    await fill(first, "RESTOCK", 3, "Concurrent session increase");
    await fill(second, "COUNT_CORRECTION", -1, "Concurrent session reduction");
    const [firstResponse, secondResponse] = await Promise.all([
      a.page.waitForResponse(
        (r) =>
          r.url().endsWith("/merchant/inventory/adjustments") && r.request().method() === "POST",
      ),
      b.page.waitForResponse(
        (r) =>
          r.url().endsWith("/merchant/inventory/adjustments") && r.request().method() === "POST",
      ),
      first.getByRole("button", { name: "Save adjustment" }).click(),
      second.getByRole("button", { name: "Save adjustment" }).click(),
    ]);
    assert(
      firstResponse.status() === 200 && secondResponse.status() === 200,
      `Concurrent deltas failed: ${firstResponse.status()}/${secondResponse.status()}`,
    );
    await a.page.getByText("Stock adjusted").waitFor();
    await b.page.getByText("Stock adjusted").waitFor();
    const after = state();
    assert(
      after.onHand === committed.onHand + 2 &&
        after.reserved === committed.reserved &&
        after.allocated === committed.allocated,
      "Concurrent deltas failed to reconcile",
    );
    assert(
      after.movements === committed.movements + 2 &&
        after.adjustments === committed.adjustments + 2 &&
        after.audit === committed.audit + 2,
      "Expected one ledger and audit entry per successful adjustment",
    );
    await a.page.screenshot({ path: path.join(evidenceDir, "9c3-adjustment-success.png") });
    const lost = await openAdjustment(a.page);
    await fill(lost, "RESTOCK", 1, "Lost response verification");
    let lostRequests = 0;
    await a.page.route("**/api/v1/merchant/inventory/adjustments", async (route) => {
      lostRequests += 1;
      const upstream = await route.fetch();
      assert(
        upstream.status() === 200,
        `Lost-response operation failed upstream: ${upstream.status()}`,
      );
      await route.abort("failed");
    });
    expectedFailure = true;
    await lost.getByRole("button", { name: "Save adjustment" }).click();
    await lost.getByText("Adjustment outcome is uncertain").waitFor();
    await a.page.screenshot({ path: path.join(evidenceDir, "9c3-lost-response-warning.png") });
    expectedFailure = false;
    await a.page.unroute("**/api/v1/merchant/inventory/adjustments");
    assert(
      await lost.getByRole("button", { name: "Save adjustment" }).isDisabled(),
      "Uncertain adjustment can be resubmitted",
    );
    const afterLost = state();
    assert(
      lostRequests === 1 &&
        afterLost.onHand === after.onHand + 1 &&
        afterLost.movements === after.movements + 1 &&
        afterLost.adjustments === after.adjustments + 1,
      "Lost-response operation did not execute exactly once",
    );
    await lost.getByRole("button", { name: "Close and review history" }).click();
    await a.page.getByText("Lost response verification").waitFor();
    const third = await openAdjustment(a.page);
    for (let count = 0; count < 8; count += 1) {
      await a.page.keyboard.press("Tab");
      assert(
        await third.evaluate((element) => element.contains(document.activeElement)),
        "Dialog focus escaped",
      );
    }
    await a.page.keyboard.press("Escape");
    assert(
      await a.page
        .getByRole("button", { name: "Adjust stock", exact: true })
        .evaluate((element) => document.activeElement === element),
      "Dialog focus was not restored",
    );
    const responsiveDialog = await openAdjustment(a.page);
    for (const width of widths) {
      await a.page.setViewportSize({ width, height: 800 });
      assert(
        await a.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1),
        `Overflow at ${width}px`,
      );
    }
    await a.page.setViewportSize({ width: 360, height: 800 });
    await a.page.screenshot({ path: path.join(evidenceDir, "9c3-adjustment-mobile.png") });
    await responsiveDialog.getByRole("button", { name: "Cancel" }).click();
    const f = await login(browser, origin, fulfilment, password);
    track(f.page);
    await showInventory(f.page, origin, inventoryId);
    const fd = await openAdjustment(f.page);
    assert(
      (await fd.getByRole("option", { name: "Damage write-off" }).count()) === 1 &&
        (await fd.getByRole("option", { name: "Restock" }).count()) === 0,
      "Fulfilment permissions are incorrect",
    );
    await fd.getByRole("button", { name: "Cancel" }).click();
    expectedFailure = true;
    const denied = await f.page.evaluate(
      async ({ tenant, inventoryId }) => {
        const session = await (await fetch("/api/v1/auth/session")).json();
        const response = await fetch("/api/v1/merchant/inventory/adjustments", {
          method: "POST",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-Tenant-Id": tenant,
            "X-CSRF-Token": session.csrfToken,
          },
          body: JSON.stringify({
            inventoryId,
            reasonCode: "RESTOCK",
            quantityDelta: 1,
            reason: "Forbidden test",
            operationKey: crypto.randomUUID(),
          }),
        });
        return response.status;
      },
      { tenant, inventoryId },
    );
    assert(denied === 403, `Fulfilment restock must be forbidden, got ${denied}`);
    const crossTenant = await a.page.evaluate(
      async ({ tenant, foreignId }) => {
        const session = await (await fetch("/api/v1/auth/session")).json();
        const response = await fetch("/api/v1/merchant/inventory/adjustments", {
          method: "POST",
          credentials: "include",
          headers: {
            "Content-Type": "application/json",
            "X-Tenant-Id": tenant,
            "X-CSRF-Token": session.csrfToken,
          },
          body: JSON.stringify({
            inventoryId: foreignId,
            reasonCode: "RESTOCK",
            quantityDelta: 1,
            reason: "Cross tenant test",
            operationKey: crypto.randomUUID(),
          }),
        });
        return response.status;
      },
      { tenant, foreignId },
    );
    assert(crossTenant === 404, `Cross-tenant adjustment must return 404, got ${crossTenant}`);
    expectedFailure = false;
    const c = await login(browser, origin, catalog, password);
    track(c.page);
    await c.page.goto(`${origin}/inventory/${inventoryId}`);
    await c.page.getByText("Permission required").waitFor();
    const loomBefore = Number(
      disposable(`SELECT on_hand FROM inventory_items WHERE id='${foreignId}';`),
    );
    const loom = await login(browser, origin, loomManager, password);
    track(loom.page);
    await showInventory(loom.page, origin, foreignId);
    const loomDialog = await openAdjustment(loom.page);
    await fill(loomDialog, "RESTOCK", 1, "Loomcraft verification restock");
    const loomAxe = await new AxeBuilder({ page: loom.page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      !loomAxe.violations.some((v) => ["critical", "serious"].includes(v.impact)),
      `Loomcraft adjustment accessibility violations: ${JSON.stringify(loomAxe.violations)}`,
    );
    await loom.page.screenshot({ path: path.join(evidenceDir, "9c3-adjustment-loomcraft.png") });
    await loomDialog.getByRole("button", { name: "Save adjustment" }).click();
    await loom.page.getByText("Stock adjusted").waitFor();
    assert(
      Number(disposable(`SELECT on_hand FROM inventory_items WHERE id='${foreignId}';`)) ===
        loomBefore + 1,
      "Loomcraft adjustment did not persist",
    );
    assert(
      JSON.stringify(state()) === JSON.stringify(afterLost),
      "Loomcraft adjustment changed Kitroom inventory",
    );
    assert(errors.length === 0, `Page errors: ${errors.join(" | ")}`);
    assert(consoleErrors.length === 0, `Unexpected console errors: ${consoleErrors.join(" | ")}`);
    const persistAfter = snapshot();
    assert(before === persistAfter, "Persistent database changed");
    fs.writeFileSync(
      path.join(evidenceDir, "9c3-adjustment-verification.json"),
      JSON.stringify(
        {
          marker: "LIVE_9C3_INVENTORY_ADJUSTMENTS_OK",
          conflictStatus: response.status(),
          conflictCode: body.code,
          committedBefore: committed,
          afterConcurrentDeltas: after,
          initialSessionBalancesMatched: true,
          afterLostResponse: afterLost,
          lostRequests,
          dialogFocusTrapAndRestore: true,
          fulfilmentRestock: denied,
          crossTenant,
          loomcraftAdjustment: "PASS",
          loomAxeTotal: loomAxe.violations.length,
          widths,
          axeCriticalSerious: 0,
          axeTotal: axe.violations.length,
          pageErrors: errors,
          consoleErrors,
          persistentBefore: JSON.parse(before),
          persistentAfter: JSON.parse(persistAfter),
        },
        null,
        2,
      ) + "\n",
    );
    console.log("LIVE_9C3_INVENTORY_ADJUSTMENTS_OK");
  } finally {
    if (browser) await browser.close();
    if (server) await new Promise((resolve) => server.close(resolve));
    if (backend) backend.kill();
    for (const container of containers.reverse()) {
      try {
        docker(["rm", "-f", container], { stdio: "ignore" });
      } catch {
        /* already removed */
      }
    }
  }
}
main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
