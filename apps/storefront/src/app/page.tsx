import { ShieldCheck } from "lucide-react";
import {
  createApiClientConfig,
  createPublicStorefrontRequestInit,
  type StorefrontConfigResponse,
} from "@commerceos/api-client";
import { AppShell, Badge, Button } from "@commerceos/ui";
import { formatInrFromMinor, minorMoneySchema } from "@commerceos/validation";
import { getPublicStorefrontEnv } from "../lib/config/env.public";

export const dynamic = "force-dynamic";

export default function StorefrontFoundationPage() {
  const publicEnv = getPublicStorefrontEnv();
  const apiConfig = createApiClientConfig({ baseUrl: publicEnv.apiBasePath });
  const publicRequestPolicy = createPublicStorefrontRequestInit();
  const baselineMoney = minorMoneySchema.parse({ amountMinor: 0, currency: "INR" });
  const sampleFormatted = formatInrFromMinor(baselineMoney.amountMinor);
  const contractSampleKey: keyof StorefrontConfigResponse = "merchant";

  return (
    <AppShell
      brandName="Storefront"
      environmentLabel="Phase 8A.1 Foundation"
      headerAction={
        <Badge tone="neutral">
          <ShieldCheck className="h-3.5 w-3.5" aria-hidden="true" />
          Foundation
        </Badge>
      }
    >
      <section className="max-w-2xl space-y-6 rounded-[8px] border border-border bg-surface p-6 md:p-8">
        <div className="space-y-2">
          <p className="text-xs font-medium uppercase tracking-wider text-ink-subtle">
            CommerceOS Storefront Shell
          </p>
          <h1 className="text-3xl font-semibold tracking-tight text-ink">
            Multi-tenant storefront ready for foundation wiring
          </h1>
          <p className="text-base leading-relaxed text-ink-muted">
            Shared UI tokens, accessible primitives, same-origin API boundary ({apiConfig.baseUrl},
            cache: {publicRequestPolicy.cache}, contract: {contractSampleKey}), and minor-unit INR
            formatting ({sampleFormatted}) are wired without domain hardcoding.
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-3">
          <Button variant="primary">Primary Action</Button>
          <Button variant="outline">Secondary Action</Button>
        </div>
      </section>
    </AppShell>
  );
}
