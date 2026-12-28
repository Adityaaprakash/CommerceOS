import { execFileSync, spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(__dirname, "../../..");
const evidenceDir = path.join(root, "docs/evidence/phase-10p");
const backendJar = path.join(root, "apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar");
const initScript = path.join(root, "infrastructure/docker/postgres/01-init-roles.sh");

const PG_IMG = "postgres:16.15-alpine";
const JAVA_IMG = "eclipse-temurin:21.0.13.1_2-jdk-alpine-3.23";
const NET = "cos-10p4a1-net";
const PG_FRESH = "cos-10p4a1-pg-fresh";
const PG_CONC = "cos-10p4a1-pg-conc";
const PG_FAIL = "cos-10p4a1-pg-fail";
const ALL_CONTAINERS = [PG_FRESH, PG_CONC, PG_FAIL];

function assert(cond, msg) {
  if (!cond) throw new Error(`ASSERTION FAILED: ${msg}`);
}

function run(cmd, args, opts = {}) {
  return execFileSync(cmd, args, {
    cwd: root,
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
    ...opts,
  }).trim();
}

function tryRun(cmd, args, opts = {}) {
  try {
    return { ok: true, status: 0, out: run(cmd, args, opts), err: "" };
  } catch (e) {
    return {
      ok: false,
      status: e.status ?? 1,
      out: String(e.stdout ?? ""),
      err: String(e.stderr ?? ""),
    };
  }
}

function pgSql(container, user, db, sql) {
  return run("docker", [
    "exec",
    container,
    "psql",
    "-U",
    user,
    "-d",
    db,
    "-v",
    "ON_ERROR_STOP=1",
    "-Atc",
    sql,
  ]).replace(/\r/g, "");
}

function persistentSnapshot() {
  return run("docker", [
    "exec",
    "commerceos-postgres",
    "psql",
    "-U",
    "commerceos_admin",
    "-d",
    "commerceos",
    "-Atc",
    [
      "SELECT COALESCE(MAX(version),'none')||'|'||COUNT(*) FILTER (WHERE success)||'|'||COUNT(*) FILTER (WHERE NOT success) FROM flyway_schema_history;",
      "SELECT COUNT(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relforcerowsecurity;",
      "SELECT (SELECT COUNT(*) FROM tenants)||'|'||(SELECT COUNT(*) FROM products)||'|'||(SELECT COUNT(*) FROM orders)||'|'||(SELECT COUNT(*) FROM merchant_users)||'|'||(SELECT COUNT(*) FROM memberships);",
    ].join(" "),
  ])
    .replace(/\r/g, "")
    .split("\n")
    .filter(Boolean);
}

async function waitForPg(name, timeoutMs = 45_000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (
      tryRun("docker", ["exec", name, "pg_isready", "-U", "commerceos_admin", "-d", "commerceos"])
        .ok
    ) {
      return;
    }
    await new Promise((r) => setTimeout(r, 750));
  }
  throw new Error(`Timed out waiting for ${name}`);
}

function startPg(name, secrets) {
  run("docker", [
    "run",
    "-d",
    "--name",
    name,
    "--network",
    NET,
    "-e",
    "POSTGRES_DB=commerceos",
    "-e",
    "POSTGRES_USER=commerceos_admin",
    "-e",
    `POSTGRES_PASSWORD=${secrets.adminPw}`,
    "-e",
    `COMMERCEOS_MIGRATION_PASSWORD=${secrets.migrationPw}`,
    "-e",
    `COMMERCEOS_RUNTIME_PASSWORD=${secrets.runtimePw}`,
    "-v",
    `${initScript}:/docker-entrypoint-initdb.d/01-init-roles.sh:ro`,
    PG_IMG,
  ]);
}

function migrateArgs(envObj) {
  const args = ["run", "--rm", "--network", NET, "-v", `${backendJar}:/app/app.jar:ro`];
  for (const [k, v] of Object.entries(envObj)) {
    args.push("-e", `${k}=${v}`);
  }
  args.push(
    JAVA_IMG,
    "java",
    "-XX:MaxRAMPercentage=60.0",
    "-Dloader.main=com.commerceos.MigrationRunnerMain",
    "-cp",
    "/app/app.jar",
    "org.springframework.boot.loader.launch.PropertiesLauncher",
  );
  return args;
}

function runMigrationAsync(envObj) {
  return new Promise((resolve) => {
    const start = Date.now();
    const child = spawn("docker", migrateArgs(envObj), { cwd: root });
    let out = "";
    let err = "";
    child.stdout.on("data", (d) => (out += d.toString()));
    child.stderr.on("data", (d) => (err += d.toString()));
    child.on("close", (code) => {
      resolve({
        status: code ?? 1,
        out: out.trim(),
        err: err.trim(),
        wallClockMs: Date.now() - start,
      });
    });
  });
}

function runMigrationSync(envObj) {
  const start = Date.now();
  const r = tryRun("docker", migrateArgs(envObj));
  return { ...r, wallClockMs: Date.now() - start };
}

function parseOk(out) {
  const m = out.match(/MIGRATION_OK version=(\S+) applied=(\d+) flyway_elapsed_ms=(\d+)/);
  assert(m, `Missing MIGRATION_OK in output: ${out}`);
  return { version: m[1], applied: Number(m[2]), flywayElapsedMs: Number(m[3]) };
}

async function main() {
  assert(fs.existsSync(backendJar), `Missing backend JAR: ${backendJar}`);
  fs.mkdirSync(evidenceDir, { recursive: true });
  const beforeSnap = persistentSnapshot();
  const secrets = {
    adminPw: crypto.randomBytes(16).toString("hex"),
    migrationPw: crypto.randomBytes(16).toString("hex"),
    runtimePw: crypto.randomBytes(16).toString("hex"),
  };

  const report = {
    phase: "10P.4A.1",
    timestampUtc: new Date().toISOString(),
    scenarios: {},
    markers: [],
    composeEntrypoint: [
      "java",
      "-XX:MaxRAMPercentage=60.0",
      "-Dloader.main=com.commerceos.MigrationRunnerMain",
      "-cp",
      "/app/app.jar",
      "org.springframework.boot.loader.launch.PropertiesLauncher",
    ],
    composeMigrateEnvKeys: [
      "COMMERCEOS_DB_URL",
      "COMMERCEOS_FLYWAY_PASSWORD",
      "COMMERCEOS_FLYWAY_USER",
      "COMMERCEOS_MIGRATION_TIMEOUT_SECONDS",
    ],
  };

  try {
    tryRun("docker", ["rm", "-f", ...ALL_CONTAINERS]);
    tryRun("docker", ["network", "rm", NET]);
    run("docker", ["network", "create", NET]);

    startPg(PG_FRESH, secrets);
    startPg(PG_CONC, secrets);
    startPg(PG_FAIL, secrets);
    await Promise.all([waitForPg(PG_FRESH), waitForPg(PG_CONC), waitForPg(PG_FAIL)]);

    const freshEnv = {
      COMMERCEOS_DB_URL: `jdbc:postgresql://${PG_FRESH}:5432/commerceos`,
      COMMERCEOS_FLYWAY_USER: "migration_owner",
      COMMERCEOS_FLYWAY_PASSWORD: secrets.migrationPw,
      COMMERCEOS_MIGRATION_TIMEOUT_SECONDS: "120",
    };

    // 1. Fresh migration
    const fresh = runMigrationSync(freshEnv);
    assert(fresh.status === 0, `Fresh migration failed: ${fresh.status} ${fresh.out} ${fresh.err}`);
    const freshInfo = parseOk(fresh.out);
    assert(
      freshInfo.version === "061" && freshInfo.applied === 61,
      `Unexpected fresh: ${JSON.stringify(freshInfo)}`,
    );
    report.scenarios.fresh = {
      exitCode: fresh.status,
      ...freshInfo,
      wallClockMs: fresh.wallClockMs,
    };

    // 2. Existing V061 idempotent second run
    const second = runMigrationSync(freshEnv);
    assert(
      second.status === 0,
      `Second migration failed: ${second.status} ${second.out} ${second.err}`,
    );
    const secondInfo = parseOk(second.out);
    assert(
      secondInfo.version === "061" && secondInfo.applied === 0,
      `Unexpected second: ${JSON.stringify(secondInfo)}`,
    );
    report.scenarios.existingV061Idempotent = {
      exitCode: second.status,
      ...secondInfo,
      wallClockMs: second.wallClockMs,
    };

    // 3. Post-migration roles, FORCE RLS, and app_runtime DDL refusal
    const state = pgSql(
      PG_FRESH,
      "commerceos_admin",
      "commerceos",
      "SELECT (SELECT COUNT(*) FILTER (WHERE success) FROM flyway_schema_history)||'|'||(SELECT COUNT(*) FILTER (WHERE NOT success) FROM flyway_schema_history)||'|'||(SELECT COUNT(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relforcerowsecurity)||'|'||(SELECT rolsuper||'/'||rolbypassrls FROM pg_roles WHERE rolname='app_runtime')||'|'||(SELECT rolsuper||'/'||rolbypassrls FROM pg_roles WHERE rolname='migration_owner');",
    );
    assert(
      state === "61|0|80|false/false|false/false",
      `Unexpected post-migration state: ${state}`,
    );
    const ddlCheck = tryRun("docker", [
      "exec",
      "-e",
      `PGPASSWORD=${secrets.runtimePw}`,
      PG_FRESH,
      "psql",
      "-h",
      "127.0.0.1",
      "-U",
      "app_runtime",
      "-d",
      "commerceos",
      "-v",
      "ON_ERROR_STOP=1",
      "-c",
      "CREATE TABLE public.should_fail(id int);",
    ]);
    assert(!ddlCheck.ok, "app_runtime unexpectedly allowed DDL");
    report.scenarios.postMigrationState = {
      flywaySuccessFailedForceRlsRoles: state,
      runtimeDdlDenied: true,
    };

    // 4. Failure cases (zero password leakage)
    const wrongPwSecret = `bad_${crypto.randomBytes(8).toString("hex")}`;
    const wrongPw = runMigrationSync({ ...freshEnv, COMMERCEOS_FLYWAY_PASSWORD: wrongPwSecret });
    const rtRole = runMigrationSync({
      ...freshEnv,
      COMMERCEOS_FLYWAY_USER: "app_runtime",
      COMMERCEOS_FLYWAY_PASSWORD: secrets.runtimePw,
    });
    const superRole = runMigrationSync({
      ...freshEnv,
      COMMERCEOS_FLYWAY_USER: "commerceos_admin",
      COMMERCEOS_FLYWAY_PASSWORD: secrets.adminPw,
    });
    const missingCfg = runMigrationSync({ COMMERCEOS_DB_URL: freshEnv.COMMERCEOS_DB_URL });

    // Checksum drift validation on isolated PG_FAIL
    const failEnv = {
      COMMERCEOS_DB_URL: `jdbc:postgresql://${PG_FAIL}:5432/commerceos`,
      COMMERCEOS_FLYWAY_USER: "migration_owner",
      COMMERCEOS_FLYWAY_PASSWORD: secrets.migrationPw,
      COMMERCEOS_MIGRATION_TIMEOUT_SECONDS: "120",
    };
    assert(runMigrationSync(failEnv).status === 0, "PG_FAIL initial migration failed");
    pgSql(
      PG_FAIL,
      "commerceos_admin",
      "commerceos",
      "UPDATE flyway_schema_history SET checksum = 12345 WHERE version = '061';",
    );
    const tampered = runMigrationSync(failEnv);

    assert(wrongPw.status === 1, `wrongPw expected 1, got ${wrongPw.status}`);
    assert(rtRole.status === 2, `rtRole expected 2, got ${rtRole.status}`);
    assert(superRole.status === 2, `superRole expected 2, got ${superRole.status}`);
    assert(missingCfg.status === 2, `missingCfg expected 2, got ${missingCfg.status}`);
    assert(tampered.status === 1, `tampered expected 1, got ${tampered.status}`);
    const failureLogs = [wrongPw, rtRole, superRole, missingCfg, tampered]
      .map((x) => `${x.out}\n${x.err}`)
      .join("\n");
    const leaked = [secrets.migrationPw, secrets.runtimePw, secrets.adminPw, wrongPwSecret].some(
      (s) => failureLogs.includes(s),
    );
    assert(!leaked, "Password leaked in failure output!");
    report.scenarios.failures = {
      wrongPasswordExit: wrongPw.status,
      runtimeRoleExit: rtRole.status,
      superuserIdentityExit: superRole.status,
      missingConfigExit: missingCfg.status,
      checksumDriftValidationExit: tampered.status,
      passwordLeakedInOutput: leaked,
      elapsedMs: { wrongPw: wrongPw.wallClockMs, tampered: tampered.wallClockMs },
    };

    // 5. Bounded timeout drill (advisory lock held on PG_FRESH using Flyway's table lock via ACCESS EXCLUSIVE)
    const lockHolder = spawn("docker", [
      "exec",
      PG_FRESH,
      "psql",
      "-U",
      "commerceos_admin",
      "-d",
      "commerceos",
      "-c",
      "BEGIN; LOCK TABLE public.flyway_schema_history IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(18); COMMIT;",
    ]);
    await new Promise((r) => setTimeout(r, 1500));
    let timeoutRes;
    try {
      timeoutRes = runMigrationSync({
        ...freshEnv,
        COMMERCEOS_MIGRATION_TIMEOUT_SECONDS: "10",
        COMMERCEOS_MIGRATION_LOCK_RETRY_COUNT: "60",
      });
    } finally {
      lockHolder.kill("SIGTERM");
    }
    assert(
      timeoutRes.status === 124,
      `timeout expected 124, got ${timeoutRes.status} (${timeoutRes.err})`,
    );
    report.scenarios.boundedTimeout = {
      configuredSeconds: 10,
      exitCode: timeoutRes.status,
      wallClockMs: timeoutRes.wallClockMs,
    };

    // 6. Concurrent runners against fresh PG_CONC (Flyway advisory lock serializes safely)
    const concEnv = {
      COMMERCEOS_DB_URL: `jdbc:postgresql://${PG_CONC}:5432/commerceos`,
      COMMERCEOS_FLYWAY_USER: "migration_owner",
      COMMERCEOS_FLYWAY_PASSWORD: secrets.migrationPw,
      COMMERCEOS_MIGRATION_TIMEOUT_SECONDS: "120",
    };
    const concStart = Date.now();
    const [c1, c2] = await Promise.all([runMigrationAsync(concEnv), runMigrationAsync(concEnv)]);
    const concElapsed = Date.now() - concStart;
    assert(
      c1.status === 0 && c2.status === 0,
      `Concurrent migration failed: ${c1.status}/${c2.status}`,
    );
    const appliedSorted = [parseOk(c1.out).applied, parseOk(c2.out).applied].sort((a, b) => a - b);
    assert(
      appliedSorted[0] === 0 && appliedSorted[1] === 61,
      `Expected [0, 61] applied across concurrent runners, got ${JSON.stringify(appliedSorted)}`,
    );
    const concState = pgSql(
      PG_CONC,
      "commerceos_admin",
      "commerceos",
      "SELECT COUNT(*) FILTER (WHERE success)||'|'||COUNT(*) FILTER (WHERE NOT success)||'|'||MAX(version::int) FROM flyway_schema_history;",
    );
    assert(concState === "61|0|61", `Unexpected concurrent DB state: ${concState}`);
    report.scenarios.concurrentRunners = {
      exitCodes: [c1.status, c2.status],
      appliedPerRunnerSorted: appliedSorted,
      historyState: concState,
      wallClockMs: concElapsed,
    };

    const lingering = run("docker", ["ps", "--filter", "name=cos-10p4a1", "--format", "{{.Names}}"])
      .split(/\r?\n/)
      .filter((n) => n && !ALL_CONTAINERS.includes(n));
    assert(lingering.length === 0, `Lingering migration containers found: ${lingering.join(",")}`);
    report.scenarios.noResidentMigrationContainers = true;
    report.markers.push("LIVE_10P4A1_MIGRATION_RUNNER_OK");
  } finally {
    tryRun("docker", ["rm", "-f", ...ALL_CONTAINERS]);
    tryRun("docker", ["network", "rm", NET]);
  }

  const afterSnap = persistentSnapshot();
  assert(
    JSON.stringify(beforeSnap) === JSON.stringify(afterSnap),
    `Persistent DB changed!\nBEFORE=${JSON.stringify(beforeSnap)}\nAFTER=${JSON.stringify(afterSnap)}`,
  );
  report.persistentDatabaseUnchanged = true;
  report.persistentSnapshot = afterSnap;

  const outFile = path.join(evidenceDir, "10p4a1-migration-runner.json");
  fs.writeFileSync(outFile, JSON.stringify(report, null, 2) + "\n");
  console.log(report.markers.join("\n"));
  console.log(`EVIDENCE=${outFile}`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
