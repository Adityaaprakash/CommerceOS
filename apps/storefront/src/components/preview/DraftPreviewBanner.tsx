import { Badge, Button, Container } from "@commerceos/ui";

export interface DraftPreviewBannerProps {
  readonly brandName: string;
  readonly themeKind: "DRAFT" | "PUBLISHED";
  readonly themeRevision: number;
  readonly pageKind?: "DRAFT" | "PUBLISHED" | null;
  readonly pageSlug?: string | null;
  readonly expiresAt: string;
  readonly storefrontPublished: boolean;
}

function formatExpiryUtc(iso: string): string {
  const parsed = Date.parse(iso);
  if (!Number.isFinite(parsed)) {
    return iso;
  }
  return new Date(parsed).toLocaleTimeString("en-IN", {
    hour: "2-digit",
    minute: "2-digit",
    timeZone: "Asia/Kolkata",
  });
}

export function DraftPreviewBanner({
  brandName,
  themeKind,
  themeRevision,
  pageKind,
  pageSlug,
  expiresAt,
  storefrontPublished,
}: DraftPreviewBannerProps) {
  return (
    <section
      role="region"
      aria-label="Signed draft preview mode"
      className="border-b border-border-strong bg-surface px-4 py-3 text-xs text-ink"
      data-testid="draft-preview-banner"
    >
      <Container>
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex flex-wrap items-center gap-2">
            <Badge tone="info">Saved draft preview</Badge>
            <span className="font-semibold text-ink">{brandName}</span>
            <span className="text-ink-muted">
              Theme: {themeKind} rev {themeRevision}
            </span>
            {pageSlug ? (
              <span className="text-ink-muted">
                · Page /{pageSlug}: {pageKind ?? "PUBLISHED"}
              </span>
            ) : null}
            {!storefrontPublished ? <Badge tone="warning">Storefront unpublished</Badge> : null}
            <span className="text-ink-muted">
              · Expires {formatExpiryUtc(expiresAt)} IST · Read-only (no cart, checkout, or auth
              mutations)
            </span>
          </div>
          <form method="POST" action="/preview/exit">
            <Button type="submit" variant="outline" size="sm">
              Exit preview
            </Button>
          </form>
        </div>
      </Container>
    </section>
  );
}
