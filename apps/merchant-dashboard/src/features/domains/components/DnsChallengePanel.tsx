import { useState } from "react";
import { Check, Copy, X } from "lucide-react";
import type { RegisteredCustomDomainResponse } from "@commerceos/api-client";
import { Alert, Badge, Button } from "@commerceos/ui";
import { formatIstTimestamp } from "../../staff/validation/staff-validation";
import { copyTextSafely } from "../validation/domain-validation";

export interface DnsChallengePanelProps {
  readonly challenge: RegisteredCustomDomainResponse;
  readonly onDismiss: () => void;
}

export function DnsChallengePanel({ challenge, onDismiss }: DnsChallengePanelProps) {
  const [copiedField, setCopiedField] = useState<string | null>(null);
  const [copyStatus, setCopyStatus] = useState<string>("");

  const recordName = challenge.dnsTxtRecordName ?? "";
  const token = challenge.challengeToken ?? "";
  const host = challenge.domain?.normalizedHost ?? "";

  async function handleCopy(label: string, value: string, fieldId: string) {
    const ok = await copyTextSafely(value);
    if (ok) {
      setCopiedField(fieldId);
      setCopyStatus(`Copied ${label} to clipboard.`);
      setTimeout(() => {
        setCopiedField((cur) => (cur === fieldId ? null : cur));
      }, 2500);
    } else {
      setCopyStatus(
        `Could not copy ${label} automatically. Select the value and copy it manually.`,
      );
    }
  }

  return (
    <section
      aria-label="One-time DNS TXT verification instructions"
      className="space-y-4 rounded-[8px] border border-border bg-surface-subtle p-4"
    >
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="min-w-0 space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <h3 className="text-sm font-semibold text-ink">DNS TXT verification record</h3>
            <Badge tone="warning">Shown once</Badge>
            <Badge tone="neutral">Generation #{challenge.challengeGeneration ?? 1}</Badge>
          </div>
          <p className="break-all text-xs text-ink-muted">
            Host: <span className="font-mono text-ink">{host}</span>
            {challenge.challengeExpiresAt
              ? ` · Expires ${formatIstTimestamp(challenge.challengeExpiresAt)}`
              : ""}
          </p>
        </div>
        <Button variant="ghost" size="sm" onClick={onDismiss} aria-label="Dismiss DNS token panel">
          <X className="h-4 w-4" aria-hidden="true" />
          Dismiss
        </Button>
      </div>

      <Alert tone="warning" title="One-time token — not saved in browser storage">
        This verification token is kept only in page memory and will disappear after leaving this
        page, refreshing, or switching workspaces. If you lose it, use <strong>Rotate token</strong>{" "}
        on the domain card to issue a new challenge.
      </Alert>

      <div className="space-y-3">
        <CopyRow
          fieldId="type"
          label="DNS Record Type"
          value="TXT"
          copied={copiedField === "type"}
          onCopy={() => void handleCopy("record type", "TXT", "type")}
        />
        <CopyRow
          fieldId="name"
          label="DNS Record Name (Host)"
          value={recordName}
          copied={copiedField === "name"}
          onCopy={() => void handleCopy("DNS record name", recordName, "name")}
        />
        <CopyRow
          fieldId="value"
          label="DNS Record Value (TXT)"
          value={token}
          copied={copiedField === "value"}
          onCopy={() => void handleCopy("verification token", token, "value")}
        />
      </div>

      <p className="text-xs text-ink-muted">
        After adding this TXT record at your DNS provider, return below and select{" "}
        <strong>Verify DNS TXT</strong>. DNS ownership proof alone does not enable public traffic
        until edge TLS is provisioned and marked <code>ACTIVE</code>.
      </p>

      <div role="status" aria-live="polite" className="text-xs text-ink-muted">
        {copyStatus}
      </div>
    </section>
  );
}

interface CopyRowProps {
  readonly fieldId: string;
  readonly label: string;
  readonly value: string;
  readonly copied: boolean;
  readonly onCopy: () => void;
}

function CopyRow({ fieldId, label, value, copied, onCopy }: CopyRowProps) {
  return (
    <div className="flex flex-col gap-2 rounded-[6px] border border-border bg-surface p-3 sm:flex-row sm:items-center sm:justify-between">
      <div className="min-w-0">
        <p className="text-[11px] font-medium uppercase tracking-wide text-ink-muted">{label}</p>
        <code
          data-testid={`dns-copy-value-${fieldId}`}
          className="mt-0.5 block break-all font-mono text-xs text-ink"
        >
          {value}
        </code>
      </div>
      <Button
        type="button"
        variant="outline"
        size="sm"
        className="shrink-0 self-start sm:self-center"
        onClick={onCopy}
        aria-label={`Copy ${label}`}
      >
        {copied ? (
          <>
            <Check className="h-3.5 w-3.5 text-success" aria-hidden="true" />
            Copied
          </>
        ) : (
          <>
            <Copy className="h-3.5 w-3.5" aria-hidden="true" />
            Copy
          </>
        )}
      </Button>
    </div>
  );
}
