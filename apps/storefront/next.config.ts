import path from "node:path";
import type { NextConfig } from "next";

const nextConfig: NextConfig = {
  output: "standalone",
  outputFileTracingRoot: path.join(import.meta.dirname, "../.."),
  poweredByHeader: false,
  htmlLimitedBots: /.*/,
  transpilePackages: ["@commerceos/ui", "@commerceos/api-client", "@commerceos/validation"],
};

export default nextConfig;
