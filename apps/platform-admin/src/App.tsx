import { Shield } from "lucide-react";
import { Route, Routes } from "react-router";
import { createApiClientConfig } from "@commerceos/api-client";
import { AppShell, Badge, Button } from "@commerceos/ui";
import { formatInrFromMinor } from "@commerceos/validation";

function PlatformShellView() {
  const apiConfig = createApiClientConfig({ baseUrl: "/api/v1" });

  return (
    <AppShell
      brandName="CommerceOS Platform Admin"
      environmentLabel="Operator Isolation Shell"
      headerAction={
        <Badge tone="info">
          <Shield className="h-3.5 w-3.5" aria-hidden="true" />
          Platform Scope
        </Badge>
      }
    >
      <section className="max-w-2xl space-y-5 rounded-[8px] border border-border-strong bg-surface p-6">
        <div className="space-y-2">
          <h1 className="text-2xl font-semibold tracking-tight text-ink">
            Platform administration foundation ready
          </h1>
          <p className="text-sm leading-relaxed text-ink-muted">
            Separate Vite application shell for SaaS operations ({apiConfig.baseUrl}, currency
            baseline {formatInrFromMinor(0)}), isolated from storefront and merchant origins.
          </p>
        </div>

        <div className="flex flex-wrap gap-3">
          <Button variant="outline" size="sm">
            Operator Check
          </Button>
        </div>
      </section>
    </AppShell>
  );
}

export function App() {
  return (
    <Routes>
      <Route path="*" element={<PlatformShellView />} />
    </Routes>
  );
}
