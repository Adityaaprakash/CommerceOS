import { ShieldCheck } from "lucide-react";
import { Container, Section } from "@commerceos/ui";
import type { TrustPolicyStripSectionModel } from "../../lib/storefront/content-types";

export interface EditorialSectionProps {
  readonly section: TrustPolicyStripSectionModel;
}

export function EditorialSection({ section }: EditorialSectionProps) {
  if (section.items.length === 0) {
    return null;
  }

  return (
    <Section spacing="sm" data-slot="editorial-trust-strip" className="border-t border-border">
      <Container>
        <ul className="grid grid-cols-1 gap-4 rounded-[8px] border border-border bg-surface p-5 sm:grid-cols-2 lg:grid-cols-3">
          {section.items.map((item) => (
            <li key={item} className="flex min-w-0 items-center gap-3 text-sm text-ink-muted">
              <ShieldCheck className="h-4 w-4 shrink-0 text-accent-ink" aria-hidden="true" />
              <span className="break-words font-medium text-ink">{item}</span>
            </li>
          ))}
        </ul>
      </Container>
    </Section>
  );
}
