import Link from "next/link";
import { Button, Container, EmptyState, Grid, Section, Skeleton, Stack } from "@commerceos/ui";
import { sanitizeStorefrontHref } from "../../lib/navigation/storefront-navigation";

export interface StorefrontEmptyStateProps {
  readonly title: string;
  readonly description: string;
  readonly actionLabel?: string;
  readonly actionHref?: string;
}

export function StorefrontEmptyCatalogState({
  title,
  description,
  actionLabel,
  actionHref,
}: StorefrontEmptyStateProps) {
  const safeHref = actionHref ? sanitizeStorefrontHref(actionHref) : null;

  return (
    <EmptyState
      title={title}
      description={description}
      action={
        actionLabel && safeHref ? (
          <Button asChild variant="outline">
            <Link href={safeHref} prefetch={false}>
              {actionLabel}
            </Link>
          </Button>
        ) : undefined
      }
    />
  );
}

export interface StorefrontCatalogSkeletonProps {
  readonly cards?: number;
  readonly showIntro?: boolean;
}

export function StorefrontCatalogSkeleton({
  cards = 4,
  showIntro = true,
}: StorefrontCatalogSkeletonProps) {
  const placeholders = Array.from({ length: Math.min(Math.max(cards, 1), 8) }, (_, idx) => idx);

  return (
    <Section spacing="md">
      <Container>
        <div role="status" aria-busy="true" aria-label="Loading storefront content">
          <Stack gap="lg">
            {showIntro ? (
              <Stack gap="sm" className="max-w-xl">
                <Skeleton className="h-4 w-28" />
                <Skeleton className="h-9 w-72" />
                <Skeleton className="h-4 w-full" />
              </Stack>
            ) : null}

            <Grid columns="commerce" gap="md">
              {placeholders.map((idx) => (
                <Stack key={idx} gap="sm">
                  <Skeleton className="aspect-[4/5] w-full rounded-[8px]" />
                  <Skeleton className="h-4 w-3/4" />
                  <Skeleton className="h-4 w-1/3" />
                </Stack>
              ))}
            </Grid>
          </Stack>
        </div>
      </Container>
    </Section>
  );
}
