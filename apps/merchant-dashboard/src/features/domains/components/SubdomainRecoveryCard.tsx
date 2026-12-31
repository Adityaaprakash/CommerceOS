import { ShieldAlert } from "lucide-react";
import { Alert } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";

export interface SubdomainRecoveryCardProps {
  readonly permanentSubdomain: string | null;
}

/**
 * Honest ADR-012 permanent-subdomain ownership & recovery escalation boundary.
 * Explicitly does NOT accept identity-document uploads, fabricate KYC approvals, or emulate
 * deferred Phase 10F platform-admin recovery workflows.
 */
export function SubdomainRecoveryCard({ permanentSubdomain }: SubdomainRecoveryCardProps) {
  return (
    <SurfaceCard
      title="Permanent subdomain protection & ownership recovery (ADR-012)"
      description="Platform subdomains are permanently reserved to prevent brand impersonation and subdomain takeover."
    >
      <div className="space-y-3 text-sm text-ink-muted">
        <Alert tone="info" title="Self-service release or transfer is disabled">
          <div className="flex items-start gap-2">
            <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
            <p>
              {permanentSubdomain ? (
                <>
                  Your platform address{" "}
                  <code className="[overflow-wrap:anywhere] font-mono text-xs text-ink">
                    {permanentSubdomain}
                  </code>{" "}
                  is permanently bound to this workspace and cannot be deleted, renamed, or released
                  back to public signup.
                </>
              ) : (
                "Assigned platform subdomains are permanently bound to their workspace and cannot be deleted, renamed, or released back to public signup."
              )}
            </p>
          </div>
        </Alert>

        <div className="space-y-1.5 text-xs leading-relaxed">
          <p className="font-medium text-ink">If you need ownership recovery or transfer review:</p>
          <ol className="list-decimal space-y-1 pl-5">
            <li>
              Contact CommerceOS platform operations through your approved support channel and
              reference your workspace slug and permanent subdomain.
            </li>
            <li>
              Ownership recovery requires offline legal-entity and domain-control verification
              reviewed by platform operations with full audit logging.
            </li>
            <li>
              Do <strong>not</strong> upload identity documents, Aadhaar/PAN scans, or sensitive
              records into this dashboard. Formal platform-admin recovery tooling is deferred to
              Phase 10F.
            </li>
          </ol>
        </div>
      </div>
    </SurfaceCard>
  );
}
