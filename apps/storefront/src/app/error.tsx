"use client";

import { useEffect } from "react";
import { Button } from "@commerceos/ui";

export interface StorefrontErrorBoundaryProps {
  readonly error: Error & { digest?: string };
  readonly reset: () => void;
}

export default function StorefrontError({ error, reset }: StorefrontErrorBoundaryProps) {
  useEffect(() => {
    void error;
  }, [error]);

  return (
    <main className="mx-auto flex min-h-[60vh] w-full max-w-xl flex-col justify-center px-4 py-12">
      <section
        role="alert"
        className="space-y-4 rounded-[8px] border border-border bg-surface p-6 md:p-8"
      >
        <p className="text-xs font-medium uppercase tracking-wider text-ink-muted">
          Storefront Notice
        </p>
        <h1 className="text-2xl font-semibold tracking-tight text-ink">
          Something went wrong while loading this view
        </h1>
        <p className="text-sm leading-relaxed text-ink-muted">
          Please try again. If this issue persists, refresh the page or return to the storefront
          home.
        </p>
        {error.digest ? <p className="text-xs text-ink-subtle">Reference: {error.digest}</p> : null}
        <div className="pt-2">
          <Button variant="primary" onClick={reset}>
            Try again
          </Button>
        </div>
      </section>
    </main>
  );
}
