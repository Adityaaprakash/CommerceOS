import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import path from "node:path";
import process from "node:process";

const repoRoot = process.cwd();
const backendDir = path.join(repoRoot, "apps", "backend");
const openApiJsonPath = path.join(repoRoot, "packages", "api-client", "openapi", "openapi.json");
const generatedDir = path.join(repoRoot, "packages", "api-client", "src", "generated");
const generatedTypesPath = path.join(generatedDir, "types.gen.ts");
const generatedIndexPath = path.join(generatedDir, "index.ts");
const checkOnly = process.argv.includes("--check");

function sha256OrMissing(filePath) {
  if (!existsSync(filePath)) {
    return null;
  }
  return createHash("sha256").update(readFileSync(filePath)).digest("hex");
}

function snapshot() {
  return {
    openApi: sha256OrMissing(openApiJsonPath),
    types: sha256OrMissing(generatedTypesPath),
    index: sha256OrMissing(generatedIndexPath),
  };
}

function runCommand(command, args, cwd) {
  execFileSync(command, args, {
    cwd,
    stdio: "inherit",
    shell: process.platform === "win32",
  });
}

const before = snapshot();

const mvnw = process.platform === "win32" ? ".\\mvnw.cmd" : "./mvnw";
runCommand(
  mvnw,
  ["-B", "-ntp", "test", "-Dtest=OpenApiContractSyncTest", "-Dcommerceos.openapi.write=true"],
  backendDir,
);

const pnpmCmd = process.platform === "win32" ? "pnpm.cmd" : "pnpm";
runCommand(pnpmCmd, ["--filter", "@commerceos/api-client", "openapi:generate:types"], repoRoot);
runCommand(
  pnpmCmd,
  [
    "exec",
    "prettier",
    "--write",
    "packages/api-client/openapi/openapi.json",
    "packages/api-client/src/generated",
  ],
  repoRoot,
);

if (checkOnly) {
  const after = snapshot();
  if (
    before.openApi !== after.openApi ||
    before.types !== after.types ||
    before.index !== after.index
  ) {
    console.error(
      "OpenAPI contract or generated TypeScript types drifted! Run `pnpm openapi:generate` and stage the updated files.",
    );
    process.exit(1);
  }
  console.log("OpenAPI contract and generated TypeScript types match backend specification.");
}
