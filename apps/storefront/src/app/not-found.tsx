import Link from "next/link";
import { AppShell, Button } from "@commerceos/ui";

export default function StorefrontNotFound() {
  return (
    <AppShell brandName="Storefront" environmentLabel="Foundation">
      <section className="mx-auto max-w-xl space-y-4 rounded-[8px] border border-border bg-surface p-6 md:p-8">
        <p className="text-xs font-medium uppercase tracking-wider text-ink-muted">404</p>
        <h1 className="text-2xl font-semibold tracking-tight text-ink">Page not found</h1>
        <p className="text-sm leading-relaxed text-ink-muted">
          The requested storefront page is unavailable or does not exist.
        </p>
        <div className="pt-2">
          <Button asChild variant="outline">
            <Link href="/">Return to storefront</Link>
          </Button>
        </div>
      </section>
    </AppShell>
  );
}
