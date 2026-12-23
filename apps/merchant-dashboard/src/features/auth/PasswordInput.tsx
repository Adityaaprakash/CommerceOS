import * as React from "react";
import { Eye, EyeOff } from "lucide-react";
import { cn } from "@commerceos/ui";

export interface PasswordInputProps extends Omit<
  React.InputHTMLAttributes<HTMLInputElement>,
  "type"
> {
  readonly invalid?: boolean;
}

/**
 * Accessible password field adhering to WCAG 3.3.8: never blocks pasting or password managers,
 * forwards refs cleanly for React Hook Form, and exposes an unambiguous visibility toggle
 * separate from the input's label.
 */
export const PasswordInput = React.forwardRef<HTMLInputElement, PasswordInputProps>(
  function PasswordInput({ invalid, className, "aria-invalid": ariaInvalid, ...props }, ref) {
    const [visible, setVisible] = React.useState(false);
    const isInvalid = Boolean(invalid ?? ariaInvalid);

    return (
      <div className="relative">
        <input
          ref={ref}
          data-slot="password-input"
          type={visible ? "text" : "password"}
          aria-invalid={isInvalid ? "true" : undefined}
          className={cn(
            "min-h-11 w-full rounded-[4px] border bg-surface px-3 py-2 pr-11 text-base text-ink placeholder:text-ink-subtle transition-colors duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-not-allowed disabled:bg-disabled-bg disabled:text-disabled-ink read-only:bg-surface-subtle md:text-sm",
            isInvalid ? "border-danger" : "border-border-strong hover:border-border-hover",
            className,
          )}
          {...props}
        />
        <button
          type="button"
          onClick={() => setVisible((prev) => !prev)}
          aria-label={visible ? "Hide password" : "Show password"}
          aria-pressed={visible}
          className="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 items-center justify-center rounded-[4px] text-ink-muted transition-colors hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus"
        >
          {visible ? (
            <EyeOff className="h-4 w-4" aria-hidden="true" />
          ) : (
            <Eye className="h-4 w-4" aria-hidden="true" />
          )}
        </button>
      </div>
    );
  },
);
