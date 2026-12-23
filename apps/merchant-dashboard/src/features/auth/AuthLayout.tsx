import { type ReactNode } from "react";
import { Store } from "lucide-react";

export interface AuthLayoutProps {
  readonly title: string;
  readonly description?: string;
  readonly children: ReactNode;
  readonly footer?: ReactNode;
}

export function AuthLayout({ title, description, children, footer }: AuthLayoutProps) {
  return (
    <div className="flex min-h-screen w-full flex-col items-center justify-center bg-canvas px-4 py-10 text-ink sm:px-6">
      <div className="w-full max-w-md space-y-6">
        <div className="flex flex-col items-center gap-3 text-center">
          <span className="inline-flex h-10 w-10 items-center justify-center rounded-[8px] bg-accent text-on-accent">
            <Store className="h-5 w-5" aria-hidden="true" />
          </span>
          <div className="space-y-1">
            <p className="text-xs font-semibold uppercase tracking-[0.08em] text-ink-muted">
              CommerceOS Merchant
            </p>
            <h1 className="text-2xl font-semibold tracking-tight text-ink">{title}</h1>
            {description ? (
              <p className="text-sm leading-relaxed text-ink-muted">{description}</p>
            ) : null}
          </div>
        </div>

        <main
          id="main-content"
          className="rounded-[12px] border border-border bg-surface p-6 shadow-sm sm:p-7"
        >
          {children}
        </main>

        {footer ? <div className="text-center text-xs text-ink-muted">{footer}</div> : null}
      </div>
    </div>
  );
}
