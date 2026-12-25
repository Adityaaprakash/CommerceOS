import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const ROOT = path.resolve(__dirname, "../../..");
const require = createRequire(path.join(ROOT, "package.json"));
const { chromium } = require("@playwright/test");
const AxeBuilder = require("@axe-core/playwright").default;

const DIST_DIR = path.join(ROOT, "apps/merchant-dashboard/dist");
const EVIDENCE_DIR = path.join(ROOT, "docs/evidence/phase-9a");
const LISTEN_PORT = 4174;
const VIEWPORTS = [
  { width: 320, height: 640 },
  { width: 360, height: 800 },
  { width: 390, height: 844 },
  { width: 768, height: 1024 },
  { width: 1024, height: 768 },
  { width: 1280, height: 800 },
  { width: 1440, height: 900 },
  { width: 1920, height: 1080 },
];

fs.mkdirSync(EVIDENCE_DIR, { recursive: true });

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".ico": "image/x-icon",
};

function assert(cond, msg) {
  if (!cond) throw new Error(`ASSERTION_FAILED: ${msg}`);
}

function startStaticSpaServer(distDir, port) {
  const resolvedDist = path.resolve(distDir);
  const server = http.createServer((req, res) => {
    const reqUrl = req.url || "/";
    const reqPath = reqUrl.split("?")[0];
    const safeRel = path.normalize(reqPath).replace(/^(\.\.(\/|\\|$))+/, "");
    const candidate = path.join(resolvedDist, safeRel === "/" ? "index.html" : safeRel);
    const isFile =
      candidate.startsWith(resolvedDist) &&
      fs.existsSync(candidate) &&
      fs.statSync(candidate).isFile();

    if (isFile) {
      const ext = path.extname(candidate).toLowerCase();
      res.writeHead(200, {
        "Content-Type": MIME_TYPES[ext] || "application/octet-stream",
        "X-Content-Type-Options": "nosniff",
      });
      fs.createReadStream(candidate).pipe(res);
      return;
    }

    res.writeHead(200, {
      "Content-Type": "text/html; charset=utf-8",
      "X-Content-Type-Options": "nosniff",
      "Cache-Control": "no-store",
    });
    fs.createReadStream(path.join(resolvedDist, "index.html")).pipe(res);
  });

  return new Promise((resolve) => {
    server.listen(port, "127.0.0.1", () => resolve(server));
  });
}

async function runAxe(page, label) {
  const results = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
    .analyze();
  const critical = results.violations.filter((v) => v.impact === "critical");
  const serious = results.violations.filter((v) => v.impact === "serious");
  assert(
    critical.length === 0 && serious.length === 0,
    `Axe violations on ${label}: ${JSON.stringify(
      [...critical, ...serious].map((v) => ({ id: v.id, impact: v.impact, nodes: v.nodes.length })),
    )}`,
  );
  return {
    label,
    totalViolations: results.violations.length,
    critical: critical.length,
    serious: serious.length,
    moderateOrMinor: results.violations
      .filter((v) => v.impact === "moderate" || v.impact === "minor")
      .map((v) => ({ id: v.id, impact: v.impact })),
  };
}

async function main() {
  assert(fs.existsSync(path.join(DIST_DIR, "index.html")), "dist/index.html missing — run build");
  const server = await startStaticSpaServer(DIST_DIR, LISTEN_PORT);
  const origin = `http://127.0.0.1:${LISTEN_PORT}`;
  const browser = await chromium.launch({ headless: true });
  const consoleErrors = [];
  const viewportChecks = [];
  const axeChecks = [];

  try {
    const context = await browser.newContext({
      viewport: { width: 1440, height: 900 },
      reducedMotion: "reduce",
    });
    const page = await context.newPage();
    page.on("pageerror", (err) => consoleErrors.push(`pageerror: ${err.message}`));
    page.on("console", (msg) => {
      if (msg.type() === "error") consoleErrors.push(`console: ${msg.text()}`);
    });

    // Desktop overview
    await page.goto(`${origin}/`, { waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: /merchant workspace/i }).waitFor();
    assert((await page.getByText(/₹\s?\d/).count()) === 0, "Fabricated currency value detected");
    assert(
      (await page.getByRole("button", { name: /notification/i }).count()) === 0,
      "Unexpected notification bell detected",
    );

    // Confirm reduced motion collapses sidebar width transition (0s or tokens.css 0.01ms = 1e-05s)
    const sidebarTransition = await page.evaluate(() => {
      const aside = document.querySelector('aside[aria-label="Primary sidebar"]');
      return aside ? getComputedStyle(aside).transitionDuration : "";
    });
    const transitionSeconds =
      sidebarTransition === "" ? 0 : Number.parseFloat(sidebarTransition.replace("s", ""));
    assert(
      Number.isFinite(transitionSeconds) && transitionSeconds <= 0.001,
      `Expected reduced-motion transition <= 1ms, got ${sidebarTransition}`,
    );

    axeChecks.push(await runAxe(page, "desktop-overview-1440"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a2-shell-desktop.png"),
      fullPage: true,
    });

    // Profile menu open + Escape focus restore
    const profileTrigger = page.getByRole("button", { name: /merchant session/i });
    await profileTrigger.focus();
    await profileTrigger.click();
    await page.getByRole("menu", { name: /account menu/i }).waitFor();
    await page.keyboard.press("Escape");
    const profileFocused = await profileTrigger.evaluate((el) => document.activeElement === el);
    assert(profileFocused, "Profile menu Escape did not restore trigger focus");

    // Collapsed sidebar at 1280x800
    await page.setViewportSize({ width: 1280, height: 800 });
    await page.getByRole("button", { name: /collapse sidebar navigation/i }).click();
    await page.waitForTimeout(80);
    const collapsedAttr = await page
      .locator('[data-slot="merchant-sidebar"]')
      .getAttribute("data-collapsed");
    assert(collapsedAttr === "true", "Sidebar did not enter collapsed state");
    axeChecks.push(await runAxe(page, "desktop-collapsed-1280"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a2-navigation-collapsed.png"),
      fullPage: false,
    });
    await page.getByRole("button", { name: /expand sidebar navigation/i }).click();

    // Check nested route active highlight & placeholder page
    await page.goto(`${origin}/orders`, { waitUntil: "networkidle" });
    await page.getByRole("heading", { level: 1, name: "Orders" }).waitFor();
    const activeAria = await page
      .locator('nav[aria-label="Merchant workspace navigation"] a[href="/orders"]')
      .getAttribute("aria-current");
    assert(activeAria === "page", "Orders nav link missing aria-current=page");
    axeChecks.push(await runAxe(page, "desktop-orders-placeholder"));

    // All 8 responsive viewports horizontal overflow check
    await page.goto(`${origin}/`, { waitUntil: "networkidle" });
    for (const vp of VIEWPORTS) {
      await page.setViewportSize(vp);
      await page.waitForTimeout(50);
      const overflow = await page.evaluate(
        () => document.documentElement.scrollWidth > window.innerWidth + 1,
      );
      viewportChecks.push({ ...vp, horizontalOverflow: overflow });
      assert(!overflow, `Horizontal overflow at ${vp.width}x${vp.height}`);
    }

    // Mobile overview screenshot at 390x844
    await page.setViewportSize({ width: 390, height: 844 });
    await page.waitForTimeout(50);
    axeChecks.push(await runAxe(page, "mobile-overview-390"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a2-shell-mobile.png"),
      fullPage: true,
    });

    // Mobile drawer screenshot + Escape focus restore at 360x800
    await page.setViewportSize({ width: 360, height: 800 });
    await page.waitForTimeout(50);
    const mobileMenuBtn = page.getByRole("button", { name: /open navigation menu/i });
    await mobileMenuBtn.focus();
    await mobileMenuBtn.click();
    await page.getByRole("dialog", { name: /commerceos merchant/i }).waitFor();
    axeChecks.push(await runAxe(page, "mobile-drawer-360"));
    await page.screenshot({
      path: path.join(EVIDENCE_DIR, "9a2-navigation-drawer.png"),
      fullPage: false,
    });
    await page.keyboard.press("Escape");
    const menuBtnFocused = await mobileMenuBtn.evaluate((el) => document.activeElement === el);
    assert(menuBtnFocused, "Mobile drawer Escape did not restore trigger focus");

    // Storage & console hygiene
    const storageCheck = await page.evaluate(() => ({
      localStorageLen: window.localStorage.length,
      sessionStorageLen: window.sessionStorage.length,
    }));
    assert(
      storageCheck.localStorageLen === 0 && storageCheck.sessionStorageLen === 0,
      "Unexpected Web Storage entries found",
    );
    assert(consoleErrors.length === 0, `Console errors detected: ${consoleErrors.join(" | ")}`);

    const evidence = {
      checkpoint: "9A.2",
      marker: "LIVE_9A2_SHELL_OK",
      verifiedAt: new Date().toISOString(),
      viewports: viewportChecks,
      axe: axeChecks,
      escapeFocusRestore: {
        profileMenu: profileFocused,
        mobileDrawer: menuBtnFocused,
      },
      reducedMotionTransition: sidebarTransition,
      storageClean: true,
      consoleErrors: 0,
      screenshots: [
        "docs/evidence/phase-9a/9a2-shell-desktop.png",
        "docs/evidence/phase-9a/9a2-navigation-collapsed.png",
        "docs/evidence/phase-9a/9a2-shell-mobile.png",
        "docs/evidence/phase-9a/9a2-navigation-drawer.png",
      ],
    };
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "9a2-shell-verification.json"),
      `${JSON.stringify(evidence, null, 2)}\n`,
    );
    console.log("LIVE_9A2_SHELL_OK");
    console.log(JSON.stringify(evidence, null, 2));
  } finally {
    await browser.close().catch(() => {});
    server.close();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
