import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen } from "@testing-library/react";
import { zodResolver } from "@hookform/resolvers/zod";
import { useForm } from "react-hook-form";
import { MemoryRouter } from "react-router";
import { Line, LineChart } from "recharts";
import { describe, expect, it } from "vitest";
import { z } from "zod";
import { create } from "zustand";
import { App } from "../App";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const demoSchema = z.object({ label: z.string().min(1) });
const useLocalUiStore = create<{ open: boolean }>(() => ({ open: false }));

function ApprovedLibraryCompatibilityProbe() {
  const queryClient = new QueryClient();
  const open = useLocalUiStore((s) => s.open);
  useForm({ resolver: zodResolver(demoSchema), defaultValues: { label: "ok" } });

  return (
    <QueryClientProvider client={queryClient}>
      <div data-open={String(open)}>
        <LineChart
          width={240}
          height={80}
          data={[
            { x: 1, y: 10 },
            { x: 2, y: 20 },
          ]}
        >
          <Line type="monotone" dataKey="y" stroke="#171717" dot={false} />
        </LineChart>
      </div>
    </QueryClientProvider>
  );
}

describe("Merchant dashboard foundation shell", () => {
  it("renders workspace overview cleanly", async () => {
    render(
      <MemoryRouter>
        <App apiClient={createMockMerchantApiClient()} />
      </MemoryRouter>,
    );

    expect(
      await screen.findByRole("heading", { level: 1, name: /merchant workspace/i }),
    ).toBeInTheDocument();
  });

  it("mounts React 19 + Recharts + TanStack Query + RHF/Zod + Zustand without errors", () => {
    const { container } = render(<ApprovedLibraryCompatibilityProbe />);
    expect(container.querySelector(".recharts-wrapper")).toBeInTheDocument();
  });
});
