import { Store } from "lucide-react";
import { Route, Routes } from "react-router";
import { createApiClientConfig } from "@commerceos/api-client";
import { AppShell, Badge, Button } from "@commerceos/ui";
import { formatInrFromMinor } from "@commerceos/validation";

function WorkspaceShellView() {
  const apiConfig = createApiClientConfig({ baseUrl: "/api/v1" });

  return (
    <AppShell
      brandName="CommerceOS Merchant"
      environmentLabel="Phase 1A Shell"
      headerAction={
        <Badge tone="neutral">
          <Store className="h-3.5 w-3.5" aria-hidden="true" />
          Merchant Workspace
        </Badge>
      }
    >
      <section className="max-w-2xl space-y-5 rounded-[8px] border border-border bg-surface p-6">
        <div className="space-y-2">
          <h1 className="text-2xl font-semibold tracking-tight text-ink">
            Merchant workspace foundation ready
          </h1>
          <p className="text-sm leading-relaxed text-ink-muted">
            Isolated Vite + React 19 + Tailwind CSS v4 shell. Shared UI, validation (
            {formatInrFromMinor(0)}), and API client ({apiConfig.baseUrl}) dependencies verified.
          </p>
        </div>

        <div className="flex flex-wrap gap-3">
          <Button variant="primary" size="sm">
            Workspace Action
          </Button>
          <Button variant="outline" size="sm">
            Inspect Setup
          </Button>
        </div>
      </section>
    </AppShell>
  );
}

export function App() {
  return (
    <Routes>
      <Route path="*" element={<WorkspaceShellView />} />
    </Routes>
  );
}
