import Link from "next/link";
import { ArrowRight } from "lucide-react";
import { Container } from "@commerceos/ui";
import type { AnnouncementSectionModel } from "../../lib/storefront/content-types";

export interface AnnouncementStripProps {
  readonly section: AnnouncementSectionModel;
}

export function AnnouncementStrip({ section }: AnnouncementStripProps) {
  return (
    <div
      data-slot="announcement-strip"
      className="border-b border-border bg-surface-subtle text-ink"
    >
      <Container>
        <div className="flex min-h-10 items-center justify-center py-2 text-center text-xs font-medium tracking-wide">
          {section.href ? (
            <Link
              href={section.href}
              prefetch={false}
              className="inline-flex max-w-full items-center gap-1.5 break-words rounded-[4px] px-2 py-0.5 text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            >
              <span className="break-words">{section.text}</span>
              <ArrowRight className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
            </Link>
          ) : (
            <span className="break-words">{section.text}</span>
          )}
        </div>
      </Container>
    </div>
  );
}
