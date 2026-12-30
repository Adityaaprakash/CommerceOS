import { History, RotateCcw } from "lucide-react";
import { Badge, Button, Skeleton } from "@commerceos/ui";
import { formatIstTimestamp } from "../../staff/validation/staff-validation";

export interface RevisionHistoryEntry {
  readonly id: string;
  readonly label: string;
  readonly status: "DRAFT" | "PUBLISHED" | "ARCHIVED";
  readonly subtitle: string;
  readonly timestamp?: string;
  readonly basedOnPresent: boolean;
}

export function RevisionHistoryPanel({
  entries,
  loading,
  errorMessage,
  disabled,
  onRestore,
}: {
  readonly entries: readonly RevisionHistoryEntry[];
  readonly loading: boolean;
  readonly errorMessage: string | null;
  readonly disabled: boolean;
  readonly onRestore: (entry: RevisionHistoryEntry) => void;
}) {
  if (loading) {
    return (
      <div className="space-y-2">
        <Skeleton className="h-8 w-full" />
        <Skeleton className="h-8 w-full" />
      </div>
    );
  }
  if (errorMessage) {
    return (
      <p className="text-xs text-ink-muted" role="status">
        Revision history unavailable: {errorMessage}
      </p>
    );
  }
  if (entries.length === 0) {
    return <p className="text-xs text-ink-muted">No recorded revisions yet.</p>;
  }

  return (
    <ul className="space-y-2" aria-label="Immutable revision history">
      {entries.map((entry) => (
        <li
          key={entry.id}
          className="flex flex-wrap items-center justify-between gap-2 rounded-[6px] border border-border bg-surface-subtle px-3 py-2.5 text-xs"
        >
          <div className="min-w-0 space-y-0.5">
            <div className="flex flex-wrap items-center gap-1.5">
              <History className="h-3.5 w-3.5 shrink-0 text-ink-muted" aria-hidden="true" />
              <span className="font-semibold text-ink">{entry.label}</span>
              <Badge
                tone={
                  entry.status === "PUBLISHED"
                    ? "success"
                    : entry.status === "DRAFT"
                      ? "info"
                      : "neutral"
                }
              >
                {entry.status}
              </Badge>
              {entry.basedOnPresent ? <Badge tone="neutral">Derived copy</Badge> : null}
            </div>
            <p className="text-[11px] text-ink-muted">
              {entry.subtitle}
              {entry.timestamp ? ` · ${formatIstTimestamp(entry.timestamp)}` : ""}
            </p>
          </div>
          {entry.status === "ARCHIVED" ? (
            <Button
              variant="outline"
              size="sm"
              disabled={disabled}
              onClick={() => onRestore(entry)}
              aria-label={`Restore ${entry.label}`}
            >
              <RotateCcw className="h-3.5 w-3.5" aria-hidden="true" />
              Restore
            </Button>
          ) : null}
        </li>
      ))}
    </ul>
  );
}
