import { execFileSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");
const require = createRequire(path.join(root, "package.json"));
const { chromium } = require("@playwright/test");
const AxeBuilder = require("@axe-core/playwright").default;
const dist = path.join(root, "apps/merchant-dashboard/dist");
const evidenceDir = path.join(root, "docs/evidence/phase-9c");
const suffix = crypto.randomBytes(6).toString("hex");
const pg = `cos-9c2-pg-${suffix}`;
const redis = `cos-9c2-redis-${suffix}`;
const pgPort = 55469;
const redisPort = 56389;
const apiPort = 18091;
const spaPort = 5173;
const widths = [320, 360, 390, 768, 1024, 1280, 1440, 1920];

function assert(value, message) {
  if (!value) throw new Error(message);
}
function docker(args, options = {}) {
  return execFileSync("docker", args, { cwd: root, encoding: "utf8", ...options });
}
function envFile() {
  return Object.fromEntries(
    fs
      .readFileSync(path.join(root, ".env"), "utf8")
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line && !line.startsWith("#") && line.includes("="))
      .map((line) => {
        const at = line.indexOf("=");
        return [
          line.slice(0, at).trim(),
          line
            .slice(at + 1)
            .trim()
            .replace(/^(["'])(.*)\1$/, "$2"),
        ];
      }),
  );
}
function persistent(sql) {
  return docker([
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
    sql,
  ]).trim();
}
function disposable(sql, database = "commerceos") {
  return docker(
    [
      "exec",
      "-i",
      pg,
      "psql",
      "-v",
      "ON_ERROR_STOP=1",
      "-U",
      "commerceos_admin",
      "-d",
      database,
      "-t",
      "-A",
    ],
    { input: sql },
  ).trim();
}
function snapshot() {
  return persistent(
    "SELECT json_build_object('tenants',(SELECT count(*) FROM tenants),'products',(SELECT count(*) FROM products WHERE status='PUBLISHED'),'orders',(SELECT count(*) FROM orders),'carts',(SELECT count(*) FROM carts),'shoppers',(SELECT count(*) FROM shopper_identities),'users',(SELECT count(*) FROM merchant_users),'memberships',(SELECT count(*) FROM memberships),'stockRows',(SELECT count(*) FROM inventory_items),'onHand',(SELECT coalesce(sum(on_hand),0) FROM inventory_items),'reserved',(SELECT coalesce(sum(reserved),0) FROM inventory_items),'allocated',(SELECT coalesce(sum(allocated),0) FROM inventory_items),'quarantine',(SELECT coalesce(sum(quarantine),0) FROM inventory_items),'stockVersions',(SELECT coalesce(sum(version),0) FROM inventory_items),'reservationGroups',(SELECT count(*) FROM stock_reservation_groups),'reservationRecords',(SELECT count(*) FROM stock_reservations),'allocatedRecords',(SELECT count(*) FROM stock_reservations WHERE status='ALLOCATED'),'movements',(SELECT count(*) FROM stock_movements),'adjustments',(SELECT count(*) FROM inventory_adjustments),'audit',(SELECT count(*) FROM audit_logs),'migrations',(SELECT count(*) FROM flyway_schema_history WHERE success),'failed',(SELECT count(*) FROM flyway_schema_history WHERE NOT success),'version',(SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1),'rls',(SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relrowsecurity AND c.relforcerowsecurity))::text;",
  );
}
async function waitFor(fn, label) {
  const until = Date.now() + 90000;
  while (Date.now() < until) {
    try {
      if (await fn()) return;
    } catch {
      /* retry */
    }
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  throw new Error(`Timed out waiting for ${label}`);
}
function serve() {
  const server = http.createServer((req, res) => {
    const url = req.url || "/";
    if (url.startsWith("/api/")) {
      const upstream = http.request(
        {
          host: "127.0.0.1",
          port: apiPort,
          method: req.method,
          path: url,
          headers: { ...req.headers, host: `localhost:${spaPort}` },
        },
        (response) => {
          res.writeHead(response.statusCode || 502, response.headers);
          response.pipe(res);
        },
      );
      upstream.on("error", () => {
        if (!res.headersSent) res.writeHead(502);
        res.end();
      });
      req.pipe(upstream);
      return;
    }
    const pathname = new URL(url, "http://localhost").pathname;
    const candidate = path.resolve(dist, `.${pathname}`);
    const file =
      candidate.startsWith(`${dist}${path.sep}`) &&
      fs.existsSync(candidate) &&
      fs.statSync(candidate).isFile()
        ? candidate
        : path.join(dist, "index.html");
    const type =
      {
        ".html": "text/html",
        ".js": "application/javascript",
        ".css": "text/css",
        ".svg": "image/svg+xml",
      }[path.extname(file)] || "application/octet-stream";
    res.writeHead(200, { "Content-Type": type, "X-Content-Type-Options": "nosniff" });
    fs.createReadStream(file).pipe(res);
  });
  return new Promise((resolve) => server.listen(spaPort, "127.0.0.1", () => resolve(server)));
}
async function main() {
  const config = envFile();
  const origin = `http://localhost:${spaPort}`;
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
    const dump = docker(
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
    );
    disposable(dump);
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
    backend = spawn(
      "java",
      [
        "-jar",
        path.join(root, "apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar"),
        "--spring.profiles.active=local",
        `--server.port=${apiPort}`,
      ],
      {
        cwd: root,
        env: {
          ...process.env,
          ...config,
          COMMERCEOS_DB_URL: `jdbc:postgresql://127.0.0.1:${pgPort}/commerceos`,
          COMMERCEOS_REDIS_HOST: "127.0.0.1",
          COMMERCEOS_REDIS_PORT: String(redisPort),
          COMMERCEOS_REDIS_PASSWORD: "",
          COMMERCEOS_TENANCY_SEED_DEMO_TENANTS: "false",
          COMMERCEOS_AUTH_TRUSTED_ORIGINS_MERCHANT: origin,
        },
        stdio: "ignore",
      },
    );
    await waitFor(
      async () => (await fetch(`http://127.0.0.1:${apiPort}/actuator/health`)).status < 500,
      "backend",
    );
    server = await serve();
    const tenants = Object.fromEntries(
      disposable("SELECT slug || '|' || id FROM tenants WHERE slug IN ('kitroom','loomcraft');")
        .split(/\r?\n/)
        .map((line) => line.split("|")),
    );
    const itemIds = Object.fromEntries(
      disposable(
        "SELECT DISTINCT ON (t.slug) t.slug || '|' || i.id FROM tenants t JOIN inventory_items i ON i.tenant_id=t.id JOIN stock_movements m ON m.inventory_id=i.id AND m.tenant_id=t.id WHERE t.slug IN ('kitroom','loomcraft') AND i.on_hand-i.reserved-i.allocated > 0 ORDER BY t.slug, i.id;",
      )
        .split(/\r?\n/)
        .map((line) => line.split("|")),
    );
    assert(
      tenants.kitroom && tenants.loomcraft && itemIds.kitroom && itemIds.loomcraft,
      "Seed inventory and history required for both tenants",
    );
    const email = `inventory-${suffix}@commerceos.example`;
    const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
    const csrfRes = await fetch(`http://127.0.0.1:${apiPort}/api/v1/auth/csrf`, {
      headers: { Origin: origin },
    });
    const csrf = await csrfRes.json();
    const cookies = csrfRes.headers
      .getSetCookie()
      .map((cookie) => cookie.split(";")[0])
      .join("; ");
    const registration = await fetch(`http://127.0.0.1:${apiPort}/api/v1/auth/register`, {
      method: "POST",
      headers: {
        Origin: origin,
        "Content-Type": "application/json",
        "X-CSRF-Token": csrf.csrfToken,
        Cookie: cookies,
      },
      body: JSON.stringify({ email, password, displayName: "Inventory verification" }),
    });
    assert(registration.status === 202, `Registration failed: ${registration.status}`);
    disposable(
      `UPDATE merchant_users SET verified_at=now() WHERE normalized_email='${email}'; INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at) SELECT gen_random_uuid(),t.id,u.id,'FULFILMENT','{}'::text[],'ACTIVE',1,now(),now() FROM tenants t CROSS JOIN merchant_users u WHERE t.slug IN ('kitroom','loomcraft') AND u.normalized_email='${email}';`,
    );
    browser = await chromium.launch({ headless: true });
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();
    const pageErrors = [];
    const consoleErrors = [];
    let probingIsolation = false;
    page.on("pageerror", (error) => pageErrors.push(error.message));
    page.on("console", (message) => {
      if (message.type() === "error" && !(probingIsolation && message.text().includes("404")))
        consoleErrors.push(message.text());
    });
    await page.goto(`${origin}/auth/login`);
    await page.getByLabel("Work email").fill(email);
    await page.getByLabel("Password", { exact: true }).fill(password);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.getByRole("heading", { name: /select a workspace/i }).waitFor();
    await page.getByRole("button", { name: /Kitroom/i }).click();
    await page
      .getByRole("navigation", { name: "Merchant workspace navigation" })
      .getByRole("link", { name: "Inventory", exact: true })
      .click();
    await page.locator(`a[href="/inventory/${itemIds.kitroom}"]`).click();
    await page.getByRole("heading", { name: "Movement history" }).waitFor();
    await page
      .getByRole("table", { name: "Immutable stock movement history" })
      .locator("tbody tr")
      .first()
      .waitFor();
    const quarantine = await page.evaluate(
      async ({ tenant, inventoryId, operationKey }) => {
        const session = await (
          await fetch("/api/v1/auth/session", { credentials: "include" })
        ).json();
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
            reasonCode: "QUARANTINE_MOVE",
            quantityDelta: -1,
            reason: "Disposable verification inspection",
            operationKey,
          }),
        });
        return { status: response.status, body: await response.json() };
      },
      {
        tenant: tenants.kitroom,
        inventoryId: itemIds.kitroom,
        operationKey: `verify-9c2-${suffix}`,
      },
    );
    assert(
      quarantine.status === 200 &&
        quarantine.body.deltaOnHand === -1 &&
        quarantine.body.deltaQuarantine === 1,
      `Quarantine fixture failed: ${quarantine.status}`,
    );
    await page.getByRole("button", { name: "Refresh", exact: true }).click();
    const quarantineRow = page
      .getByRole("row")
      .filter({ hasText: "Disposable verification inspection" });
    await quarantineRow.waitFor();
    assert(
      (await quarantineRow.getByText("Quarantine transfer").count()) === 1,
      "Quarantine movement is not visible",
    );
    assert(
      (await quarantineRow.getByText("-1", { exact: true }).count()) === 1 &&
        (await quarantineRow.getByText("+1", { exact: true }).count()) === 1,
      "Quarantine movement bucket signs are incorrect",
    );
    const authoritative = await page.evaluate(
      async ({ tenant, inventoryId }) => {
        const headers = { "X-Tenant-Id": tenant };
        const itemResponse = await fetch(`/api/v1/merchant/inventory/${inventoryId}`, {
          headers,
          credentials: "include",
        });
        const firstResponse = await fetch(
          `/api/v1/merchant/inventory/${inventoryId}/movements?limit=1`,
          { headers, credentials: "include" },
        );
        const first = await firstResponse.json();
        const secondResponse = await fetch(
          `/api/v1/merchant/inventory/${inventoryId}/movements?limit=1&cursor=${encodeURIComponent(first.nextCursor)}`,
          { headers, credentials: "include" },
        );
        return {
          itemStatus: itemResponse.status,
          item: await itemResponse.json(),
          firstStatus: firstResponse.status,
          first,
          secondStatus: secondResponse.status,
          second: await secondResponse.json(),
        };
      },
      { tenant: tenants.kitroom, inventoryId: itemIds.kitroom },
    );
    assert(
      authoritative.itemStatus === 200 &&
        authoritative.firstStatus === 200 &&
        authoritative.secondStatus === 200 &&
        authoritative.first.hasMore &&
        authoritative.first.items.length === 1 &&
        authoritative.second.items.length === 1 &&
        authoritative.first.items[0].id !== authoritative.second.items[0].id,
      "Real history cursor pagination is incorrect",
    );
    for (const [label, field] of [
      ["On hand", "onHand"],
      ["Reserved", "reserved"],
      ["Allocated", "allocated"],
      ["Quarantine", "quarantine"],
      ["Available", "available"],
    ]) {
      const tile = page.getByText(label, { exact: true }).locator("..");
      assert(
        (await tile.locator("p").nth(1).innerText()) === String(authoritative.item[field]),
        `Displayed ${label} differs from the backend balance`,
      );
    }
    probingIsolation = true;
    const apiResults = await page.evaluate(
      async ({ kitroom, other }) => {
        const headers = { "X-Tenant-Id": kitroom };
        const get = async (path) => {
          const response = await fetch(`/api/v1/merchant/inventory/${path}`, {
            headers,
            credentials: "include",
          });
          return { status: response.status, body: await response.json().catch(() => ({})) };
        };
        return { detail: await get(other), history: await get(`${other}/movements`) };
      },
      { kitroom: tenants.kitroom, other: itemIds.loomcraft },
    );
    probingIsolation = false;
    assert(
      apiResults.detail.status === 404 && apiResults.history.status === 404,
      "Cross-tenant detail/history must be rejected",
    );
    const axe = await new AxeBuilder({ page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      !axe.violations.some((v) => ["critical", "serious"].includes(v.impact)),
      `Accessibility violations: ${JSON.stringify(axe.violations)}`,
    );
    await page.screenshot({ path: path.join(evidenceDir, "9c2-inventory-detail.png") });
    for (const width of widths) {
      await page.setViewportSize({ width, height: 800 });
      assert(
        await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1),
        `Overflow at ${width}px`,
      );
    }
    await page.setViewportSize({ width: 360, height: 800 });
    await page.screenshot({ path: path.join(evidenceDir, "9c2-inventory-detail-mobile.png") });
    const scrollRegion = page.getByRole("region", {
      name: "Immutable stock movement history scroll area",
    });
    await scrollRegion.focus();
    assert(
      await scrollRegion.evaluate((element) => document.activeElement === element),
      "History scroll region is not keyboard focusable",
    );
    const focusPosition = await scrollRegion.evaluate((element) => ({
      top: element.getBoundingClientRect().top,
      headerBottom: document.querySelector("header")?.getBoundingClientRect().bottom ?? 0,
    }));
    assert(
      focusPosition.top >= focusPosition.headerBottom,
      "Focused history is obscured by the header",
    );
    await page.keyboard.press("ArrowRight");
    await page.waitForFunction(
      () =>
        document.querySelector('[aria-label="Immutable stock movement history scroll area"]')
          ?.scrollLeft > 0,
      null,
      { timeout: 2000 },
    );
    assert(
      await scrollRegion.evaluate((element) => element.scrollLeft > 0),
      "History cannot be scrolled with the keyboard",
    );
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.getByRole("button", { name: /Switch workspace \(current: Kitroom\)/i }).click();
    await page.getByRole("menuitemradio", { name: /Loomcraft Goods/i }).click();
    await page
      .getByRole("button", { name: /Switch workspace \(current: Loomcraft Goods\)/i })
      .waitFor();
    assert(
      new URL(page.url()).pathname === "/inventory",
      "Workspace switch must leave previous tenant detail",
    );
    await page.locator(`a[href="/inventory/${itemIds.loomcraft}"]`).click();
    await page.getByRole("heading", { name: "Movement history" }).waitFor();
    await page
      .getByRole("table", { name: "Immutable stock movement history" })
      .locator("tbody tr")
      .first()
      .waitFor();
    const loomAxe = await new AxeBuilder({ page })
      .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
      .analyze();
    assert(
      !loomAxe.violations.some((v) => ["critical", "serious"].includes(v.impact)),
      `Loomcraft accessibility violations: ${JSON.stringify(loomAxe.violations)}`,
    );
    await page.screenshot({ path: path.join(evidenceDir, "9c2-inventory-loomcraft.png") });
    disposable(
      `UPDATE memberships SET status='REVOKED',revoked_at=now(),updated_at=now() WHERE tenant_id='${tenants.loomcraft}' AND merchant_user_id=(SELECT id FROM merchant_users WHERE normalized_email='${email}');`,
    );
    await page.goto(`${origin}/inventory/${itemIds.kitroom}`);
    await page.getByRole("heading", { name: "Movement history" }).waitFor();
    assert(
      new URL(page.url()).pathname === `/inventory/${itemIds.kitroom}`,
      "Direct inventory link did not remain on the requested detail",
    );
    assert(pageErrors.length === 0, `Page errors: ${pageErrors.join(" | ")}`);
    assert(consoleErrors.length === 0, `Console errors: ${consoleErrors.join(" | ")}`);
    const after = snapshot();
    assert(before === after, "Persistent database invariants changed");
    fs.writeFileSync(
      path.join(evidenceDir, "9c2-inventory-history-verification.json"),
      JSON.stringify(
        {
          marker: "LIVE_9C2_INVENTORY_HISTORY_OK",
          quarantineFixture: {
            status: quarantine.status,
            deltaOnHand: quarantine.body.deltaOnHand,
            deltaQuarantine: quarantine.body.deltaQuarantine,
          },
          crossTenantDetail: apiResults.detail.status,
          crossTenantHistory: apiResults.history.status,
          authoritativeBalanceMatches: true,
          realMovementPagination: true,
          widths,
          axeCriticalSerious: 0,
          axeTotal: axe.violations.length,
          loomAxeTotal: loomAxe.violations.length,
          keyboardHistoryScroll: true,
          directDetailAfterReload: true,
          consoleErrors,
          pageErrors,
          persistentBefore: JSON.parse(before),
          persistentAfter: JSON.parse(after),
        },
        null,
        2,
      ) + "\n",
    );
    console.log("LIVE_9C2_INVENTORY_HISTORY_OK");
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
export {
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
};

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    console.error(error);
    process.exitCode = 1;
  });
}
