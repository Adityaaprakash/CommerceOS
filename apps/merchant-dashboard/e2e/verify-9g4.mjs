import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { assert, disposable, root, snapshot, widths } from "./verify-9c2.mjs";
import { disposeContainers, loginMerchantBrowser, registerMerchantUser } from "./verify-9c5.mjs";
import { apiFetchInPage, bootDisposableOrdersStack } from "./orders-e2e-helpers.mjs";

const require = createRequire(path.join(root, "package.json"));
const AxeBuilder = require("@axe-core/playwright").default;
const { chromium } = require("@playwright/test");
const evidenceDir = path.join(root, "docs/evidence/phase-9g");
const ALL_AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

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

function expireMfa(email) {
  disposable(
    `UPDATE merchant_sessions SET mfa_verified_at = now() - interval '20 minutes'
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email='${email}');
     UPDATE merchant_mfa_factors SET last_verified_step = GREATEST(0, last_verified_step - 5)
     WHERE merchant_user_id = (SELECT id FROM merchant_users WHERE normalized_email='${email}');`,
  );
}

function persistentSql(sql) {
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
      sql,
    ],
    { cwd: root, encoding: "utf8" },
  ).trim();
}

function persistentSnapshot() {
  return JSON.stringify({
    base: JSON.parse(snapshot()),
    extra: JSON.parse(
      persistentSql(
        "SELECT json_build_object('memberships',(SELECT count(*) FROM memberships),'invitations',(SELECT count(*) FROM staff_invitations),'auditLogs',(SELECT count(*) FROM audit_logs))::text;",
      ),
    ),
  });
}

async function axeCheck(page, label) {
  await page.evaluate(() => window.scrollTo(0, 0));
  const res = await new AxeBuilder({ page }).withTags(ALL_AXE_TAGS).analyze();
  assert(
    res.violations.length === 0,
    `Axe (${label}): ${JSON.stringify(res.violations.map((v) => ({ id: v.id, impact: v.impact, count: v.nodes.length })))}`,
  );
  return { label, violations: 0 };
}

async function checkWidths(page, label, mobileShot = null) {
  const overflow = [];
  for (const w of widths) {
    await page.setViewportSize({ width: w, height: 900 });
    await page.waitForTimeout(120);
    if (await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth + 1)) {
      overflow.push(`${label}@${w}`);
    }
    if (w === 390 && mobileShot) {
      await page.evaluate(() => window.scrollTo(0, 0));
      await page.screenshot({ path: mobileShot, fullPage: true });
    }
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  assert(overflow.length === 0, `Horizontal overflow: ${overflow.join(", ")}`);
}

async function enrollAndOpen(browser, origin, email, password, workspaceLabel = /Kitroom/i) {
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    reducedMotion: "reduce",
  });
  const page = await context.newPage();
  const consoleErrors = [];
  const pageErrors = [];
  let allowHttp = false;
  page.on("console", (m) => {
    if (m.type() === "error" && !allowHttp) consoleErrors.push(m.text());
  });
  page.on("pageerror", (e) => pageErrors.push(e.message));
  await page.goto(`${origin}/auth/login`);
  await page.getByLabel("Work email").fill(email);
  await page.getByLabel("Password", { exact: true }).fill(password);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  await page
    .getByRole("button", { name: /start authenticator setup/i })
    .waitFor({ timeout: 15000 });
  await page.getByRole("button", { name: /start authenticator setup/i }).click();
  await page.getByRole("heading", { level: 1, name: /scan authenticator qr code/i }).waitFor();
  const secret = (await page.locator("code").textContent())?.trim() ?? "";
  await page.getByRole("button", { name: /i added it to my authenticator/i }).click();
  await page.getByLabel(/6-digit verification code/i).fill(generateTotp(secret));
  await page.getByRole("button", { name: /confirm & enable mfa/i }).click();
  await page.getByRole("heading", { level: 1, name: /save your recovery codes/i }).waitFor();
  await page.getByLabel(/i have saved these recovery codes/i).check();
  await page.getByRole("button", { name: /finish & open workspace/i }).click();
  const pickerBtn = page.getByRole("button", { name: workspaceLabel });
  const heading = page.getByRole("heading", { name: /merchant workspace/i });
  await Promise.race([
    pickerBtn.waitFor({ timeout: 15000 }).catch(() => {}),
    heading.waitFor({ timeout: 15000 }).catch(() => {}),
  ]);
  if (await pickerBtn.isVisible().catch(() => false)) await pickerBtn.click();
  await heading.waitFor({ timeout: 15000 });
  return { context, page, secret, consoleErrors, pageErrors, setAllowHttp: (v) => (allowHttp = v) };
}

async function main() {
  const suffix = crypto.randomBytes(4).toString("hex");
  const password = `Ephemeral#${crypto.randomBytes(12).toString("hex")}`;
  const ownerEmail = `own-9g4-${suffix}@commerceos.example`;
  const inviteeEmail = `inv-9g4-${suffix}@commerceos.example`;
  const tempInviteEmail = `tmp-9g4-${suffix}@commerceos.example`;
  const catEmail = `cat-9g4-${suffix}@commerceos.example`;
  const loomOwnerEmail = `loom-9g4-${suffix}@commerceos.example`;
  const controlledInviteToken = crypto.randomBytes(24).toString("base64url");
  const controlledTokenHash = crypto
    .createHash("sha256")
    .update(controlledInviteToken)
    .digest("hex");

  const before = persistentSnapshot();
  fs.mkdirSync(evidenceDir, { recursive: true });
  let stack;
  let browser;

  try {
    stack = await bootDisposableOrdersStack();
    const { origin, apiOrigin } = stack;
    const kitTenant = disposable("SELECT id FROM tenants WHERE slug='kitroom' LIMIT 1;");
    const loomTenant = disposable("SELECT id FROM tenants WHERE slug='loomcraft' LIMIT 1;");

    const emails = [ownerEmail, inviteeEmail, catEmail, loomOwnerEmail];
    for (const email of emails) {
      await registerMerchantUser(apiOrigin, origin, email, password, `User ${email.split("@")[0]}`);
    }
    disposable(
      `UPDATE merchant_users SET verified_at = now() WHERE normalized_email IN (${emails.map((e) => `'${e}'`).join(",")});
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${ownerEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${kitTenant}'::uuid,id,'CATALOG','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${catEmail}';
       INSERT INTO memberships(id,tenant_id,merchant_user_id,system_role,extra_permissions,status,version,created_at,updated_at)
       SELECT gen_random_uuid(),'${loomTenant}'::uuid,id,'OWNER','{}'::text[],'ACTIVE',1,now(),now() FROM merchant_users WHERE normalized_email='${loomOwnerEmail}';`,
    );

    browser = await chromium.launch({ headless: true });
    const own = await enrollAndOpen(browser, origin, ownerEmail, password, /Kitroom/i);

    // Journey J: Staff list, invite w/ step-up MFA, revoke pending invite, real invite acceptance.
    await own.page.getByRole("link", { name: "Staff" }).first().click();
    await own.page
      .getByRole("heading", { level: 1, name: /Staff & permissions/i })
      .waitFor({ timeout: 15000 });
    await own.page.locator("table").getByText(`User own-9g4-${suffix}`).waitFor({ timeout: 10000 });
    const axeResults = [];
    axeResults.push(await axeCheck(own.page, "staff-list-owner"));

    // Invite temporary user & cancel MFA -> zero invitation created.
    expireMfa(ownerEmail);
    await own.page.getByRole("button", { name: /Invite staff/i }).click();
    const invDlg = own.page.getByRole("dialog");
    await invDlg.waitFor({ timeout: 5000 });
    axeResults.push(await axeCheck(own.page, "staff-invite-dialog"));
    await invDlg.getByLabel(/Work email/i).fill(tempInviteEmail);
    await invDlg.getByLabel(/^Role/i).selectOption("CATALOG");
    own.setAllowHttp(true);
    await invDlg.getByRole("button", { name: "Send invitation" }).click();
    const mfaHeading1 = own.page.getByText(/Confirm your identity/i);
    await mfaHeading1.waitFor({ timeout: 8000 });
    const mfaDlg1 = mfaHeading1.locator("xpath=ancestor::*[@role='dialog'][1]");
    await mfaDlg1.getByRole("button", { name: "Cancel", exact: true }).click();
    await invDlg.getByText(/Step-up verification cancelled/i).waitFor({ timeout: 8000 });
    own.setAllowHttp(false);
    const cancelledInviteCount = Number(
      disposable(
        `SELECT count(*) FROM staff_invitations WHERE tenant_id='${kitTenant}'::uuid AND normalized_email='${tempInviteEmail}';`,
      ),
    );
    assert(cancelledInviteCount === 0, "Cancelled MFA must create zero invitations!");

    // Now create invitation for real inviteeEmail with MFA replay.
    await invDlg.getByLabel(/Work email/i).fill(inviteeEmail);
    await invDlg.getByLabel(/^Role/i).selectOption("MANAGER");
    own.setAllowHttp(true);
    await invDlg.getByRole("button", { name: "Send invitation" }).click();
    const mfaHeading2 = own.page.getByText(/Confirm your identity/i);
    await mfaHeading2.waitFor({ timeout: 8000 });
    const mfaDlg2 = mfaHeading2.locator("xpath=ancestor::*[@role='dialog'][1]");
    await mfaDlg2.getByLabel(/6-digit|verification code/i).fill(generateTotp(own.secret));
    await mfaDlg2.getByRole("button", { name: /Verify/i }).click();
    own.setAllowHttp(false);
    await own.page.getByText("Staff invitation created").waitFor({ timeout: 10000 });

    const createdInvId = disposable(
      `SELECT id FROM staff_invitations WHERE tenant_id='${kitTenant}'::uuid AND normalized_email='${inviteeEmail}' AND status='PENDING' LIMIT 1;`,
    );
    assert(createdInvId.length > 0, "Pending invitation missing from disposable DB");

    // Local noop EmailProviderPort redacts raw tokens; seed SHA-256 hash on the real PENDING row strictly for E2E acceptance UI test.
    disposable(
      `UPDATE staff_invitations SET token_hash='${controlledTokenHash}' WHERE id='${createdInvId}'::uuid;`,
    );

    const invCtx = await browser.newContext({
      viewport: { width: 1440, height: 900 },
      reducedMotion: "reduce",
    });
    const invPage = await invCtx.newPage();
    await invPage.goto(`${origin}/auth/login`);
    await invPage.getByLabel("Work email").fill(inviteeEmail);
    await invPage.getByLabel("Password", { exact: true }).fill(password);
    await invPage.getByRole("button", { name: "Sign in", exact: true }).click();
    await invPage.waitForURL((u) => !u.pathname.includes("/auth/login"), { timeout: 15000 });
    await invPage.goto(`${origin}/staff/invitations/accept?token=${controlledInviteToken}`);
    await invPage
      .getByRole("heading", { name: /Accept staff invitation/i })
      .waitFor({ timeout: 10000 });
    assert(!invPage.url().includes("token="), "Invitation token was not stripped from URL!");
    await invPage.getByRole("button", { name: "Accept invitation" }).click();
    await invPage.getByText("Invitation accepted").waitFor({ timeout: 10000 });
    await invPage.getByRole("button", { name: "Open workspace" }).click();
    await invPage.getByRole("heading", { name: /merchant workspace/i }).waitFor({ timeout: 15000 });

    // Confirm invited MANAGER sees SCOPED audit, not STAFF events.
    await invPage.getByRole("link", { name: "Audit" }).first().click();
    await invPage.getByText("Scoped operational audit").waitFor({ timeout: 10000 });
    axeResults.push(await axeCheck(invPage, "audit-scoped-manager"));
    const mgrAuditText = await invPage.textContent("body");
    assert(!mgrAuditText.includes("STAFF_INVITATION_CREATED"), "SCOPED audit leaked STAFF event!");

    // Journey K: Owner reloads /staff, edits role, verifies last-owner revoke block, screenshots.
    await own.page.getByRole("button", { name: "Refresh" }).first().click();
    await own.page.locator("table").getByText(`User inv-9g4-${suffix}`).waitFor({ timeout: 10000 });

    // Edit invited member role -> CATALOG.
    const memberRow = own.page.locator("tr", { hasText: `User inv-9g4-${suffix}` });
    await memberRow.getByRole("button", { name: /Edit role/i }).click();
    const editDlg = own.page.getByRole("dialog");
    await editDlg.waitFor({ timeout: 5000 });
    axeResults.push(await axeCheck(own.page, "staff-edit-role-dialog"));
    await editDlg.getByLabel(/^Role/i).selectOption("CATALOG");
    await editDlg.getByRole("button", { name: "Save changes" }).click();
    await own.page.getByText("Staff role updated").waitFor({ timeout: 10000 });

    // Confirm last-owner revoke denied (409 LAST_OWNER_CONFLICT).
    const ownerRow = own.page.locator("tr", { hasText: `User own-9g4-${suffix}` });
    own.setAllowHttp(true);
    await ownerRow.getByRole("button", { name: "Revoke" }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Revoke membership" }).click();
    await own.page.getByText("Cannot revoke last active OWNER").waitFor({ timeout: 10000 });
    own.setAllowHttp(false);

    // Screenshot /staff scrolled cleanly to top.
    await own.page.evaluate(() => window.scrollTo(0, 0));
    await own.page.screenshot({
      path: path.join(evidenceDir, "9g4-staff-desktop.png"),
      fullPage: true,
    });
    await checkWidths(own.page, "staff-owner", path.join(evidenceDir, "9g4-staff-mobile.png"));

    // Revoke invited member -> subsequent API access denied (403).
    const targetRow = own.page.locator("tr", { hasText: `User inv-9g4-${suffix}` });
    await targetRow.getByRole("button", { name: "Revoke" }).click();
    await own.page.getByRole("dialog").getByRole("button", { name: "Revoke membership" }).click();
    await own.page.getByText("Staff membership revoked").waitFor({ timeout: 10000 });

    const revokedApi = await apiFetchInPage(invPage, "/merchant/products", kitTenant);
    assert(revokedApi.status === 403, `Revoked staff must get 403, got ${revokedApi.status}`);
    await invCtx.close();

    // Journey L: OWNER FULL audit viewer shows staff lifecycle events & zero raw tokens.
    await own.page.getByRole("link", { name: "Audit" }).first().click();
    await own.page.getByText("Full tenant audit").waitFor({ timeout: 10000 });
    await own.page.getByText("STAFF_INVITATION_CREATED").first().waitFor({ timeout: 10000 });
    await own.page.getByText("STAFF_INVITATION_ACCEPTED").first().waitFor({ timeout: 10000 });
    await own.page.getByText("STAFF_ROLE_UPDATED").first().waitFor({ timeout: 10000 });
    await own.page.getByText("STAFF_MEMBERSHIP_REVOKED").first().waitFor({ timeout: 10000 });
    const fullAuditText = await own.page.textContent("body");
    assert(
      !fullAuditText.includes(controlledInviteToken),
      "Raw invitation token leaked in audit UI!",
    );
    assert(!fullAuditText.includes(inviteeEmail), "Full invitee email leaked in audit UI!");
    assert(!fullAuditText.includes("platform_audit_logs"), "Internal table leaked in audit UI!");

    await own.page.evaluate(() => window.scrollTo(0, 0));
    await own.page.screenshot({
      path: path.join(evidenceDir, "9g4-audit-desktop.png"),
      fullPage: true,
    });
    axeResults.push(await axeCheck(own.page, "audit-full-owner"));
    await checkWidths(own.page, "audit-owner", path.join(evidenceDir, "9g4-audit-mobile.png"));

    const storageLen = await own.page.evaluate(
      () => window.localStorage.length + window.sessionStorage.length,
    );
    assert(storageLen === 0, "Browser storage not empty!");
    assert(own.consoleErrors.length === 0, `Owner console errors: ${own.consoleErrors.join("; ")}`);
    assert(own.pageErrors.length === 0, `Owner page errors: ${own.pageErrors.join("; ")}`);

    // Verify unauthorized roles & cross-tenant isolation.
    const catSess = await loginMerchantBrowser(browser, origin, catEmail, password, /Kitroom/i);
    const catStaff = await apiFetchInPage(catSess.page, "/merchant/staff", kitTenant);
    const catAudit = await apiFetchInPage(catSess.page, "/merchant/audit-logs", kitTenant);
    assert(
      catStaff.status === 403 && catAudit.status === 403,
      `CATALOG must be 403: ${catStaff.status}/${catAudit.status}`,
    );
    await catSess.context.close();

    const loom = await enrollAndOpen(browser, origin, loomOwnerEmail, password, /Loomcraft/i);
    const forgedStaff = await apiFetchInPage(loom.page, "/merchant/staff", kitTenant);
    const forgedAudit = await apiFetchInPage(loom.page, "/merchant/audit-logs", kitTenant);
    assert(
      forgedStaff.status === 403 && forgedAudit.status === 403,
      "Forged X-Tenant-Id must be 403",
    );
    const loomAudit = await apiFetchInPage(loom.page, "/merchant/audit-logs", loomTenant);
    assert(
      loomAudit.status === 200 && !loomAudit.text.includes(createdInvId),
      "Cross-tenant audit leak detected!",
    );
    await loom.context.close();
    await own.context.close();

    const after = persistentSnapshot();
    assert(before === after, "Persistent PostgreSQL state changed during 9G.4 verification!");

    const summary = {
      checkpoint: "9G.4",
      marker: "LIVE_9G4_STAFF_RBAC_AND_AUDIT_OK",
      acceptanceTokenHashSeeded: true,
      realNotificationGate: "REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING",
      cancelledMfaZeroInvitations: true,
      urlTokenStrippedOnAccept: true,
      roleEditPersisted: true,
      lastOwnerConflict409Verified: true,
      revokedStaffApiStatus: revokedApi.status,
      scopedAuditExcludesStaffEvents: true,
      fullAuditIncludesStaffLifecycle: true,
      rawTokenOrEmailLeakedInAudit: 0,
      catalogStaffStatus: catStaff.status,
      catalogAuditStatus: catAudit.status,
      crossTenantForgedStatus: 403,
      axeChecks: axeResults,
      responsiveWidthsChecked: widths.length,
      browserStorageLength: storageLen,
      persistentDbUnchanged: true,
      consoleErrors: 0,
      pageErrors: 0,
    };
    fs.writeFileSync(
      path.join(evidenceDir, "9g4-verification.json"),
      `${JSON.stringify(summary, null, 2)}\n`,
    );
    console.log("LIVE_9G4_STAFF_RBAC_AND_AUDIT_OK");
    console.log(JSON.stringify(summary, null, 2));
  } catch (err) {
    console.error("VERIFY_9G4_INNER_ERROR:", err);
    throw err;
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (stack?.server) await new Promise((r) => stack.server.close(r));
    if (stack?.mockRazorpay) await stack.mockRazorpay.close().catch(() => {});
    if (stack?.worker) stack.worker.kill();
    if (stack?.backend) stack.backend.kill();
    if (stack?.containers) {
      try {
        await disposeContainers(stack.containers);
      } catch {
        // Ignore best-effort teardown errors.
      }
    }
  }
}

main().catch((err) => {
  console.error("VERIFY_9G4_FAILED:", err);
  process.exit(1);
});
