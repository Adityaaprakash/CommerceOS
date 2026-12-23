import { ShieldOff, Unplug } from "lucide-react";
import { Link } from "react-router";
import { Button, EmptyState, ErrorState, LoadingIndicator } from "@commerceos/ui";

export function AppLoadingState({
  label = "Loading merchant workspace…",
}: {
  readonly label?: string;
}) {
  return (
    <div
      data-slot="app-loading-state"
      className="flex min-h-[240px] w-full items-center justify-center p-8"
    >
      <LoadingIndicator label={label} />
    </div>
  );
}

export function RouteNotFoundState({
  homeHref = "/",
  homeLabel = "Return to overview",
}: {
  readonly homeHref?: string;
  readonly homeLabel?: string;
}) {
  return (
    <EmptyState
      title="Page not found"
      description="The page you requested does not exist in the merchant workspace."
      action={
        <Button asChild variant="primary" size="md">
          <Link to={homeHref}>{homeLabel}</Link>
        </Button>
      }
    />
  );
}

export function AccessDeniedState({
  title = "Access denied",
  description = "You do not have permission to access this resource.",
  homeHref = "/",
}: {
  readonly title?: string;
  readonly description?: string;
  readonly homeHref?: string;
}) {
  return (
    <EmptyState
      icon={<ShieldOff className="h-6 w-6 text-warning" aria-hidden="true" />}
      title={title}
      description={description}
      action={
        <Button asChild variant="outline" size="md">
          <Link to={homeHref}>Return to overview</Link>
        </Button>
      }
    />
  );
}

export function NetworkErrorState({
  onRetry,
  description = "Unable to reach the CommerceOS API. Check your network connection and try again.",
}: {
  readonly onRetry?: () => void;
  readonly description?: string;
}) {
  return (
    <ErrorState
      title="Connection problem"
      description={description}
      action={
        onRetry ? (
          <Button variant="primary" size="md" onClick={onRetry}>
            Try again
          </Button>
        ) : undefined
      }
    />
  );
}

export function ApiUnavailableState({
  onRetry,
  description = "The merchant API is temporarily unavailable. Please try again in a moment.",
}: {
  readonly onRetry?: () => void;
  readonly description?: string;
}) {
  return (
    <EmptyState
      icon={<Unplug className="h-6 w-6 text-ink-muted" aria-hidden="true" />}
      title="Service temporarily unavailable"
      description={description}
      action={
        onRetry ? (
          <Button variant="primary" size="md" onClick={onRetry}>
            Retry connection
          </Button>
        ) : undefined
      }
    />
  );
}
