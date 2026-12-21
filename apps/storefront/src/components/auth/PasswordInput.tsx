"use client";

import * as React from "react";
import { Eye, EyeOff } from "lucide-react";
import { Field, Input } from "@commerceos/ui";

export interface PasswordInputProps {
  readonly id?: string;
  readonly name: string;
  readonly label: string;
  readonly value: string;
  readonly autoComplete: "current-password" | "new-password";
  readonly required?: boolean;
  readonly disabled?: boolean;
  readonly description?: string;
  readonly error?: string;
  readonly onChange: (value: string) => void;
  readonly onBlur?: () => void;
}

/**
 * WCAG 3.3.8 compatible password field: never blocks paste, clipboard, or password-manager
 * autofill, and provides an accessible visibility toggle with explicit pressed state.
 */
export function PasswordInput({
  id,
  name,
  label,
  value,
  autoComplete,
  required = true,
  disabled = false,
  description,
  error,
  onChange,
  onBlur,
}: PasswordInputProps): React.JSX.Element {
  const [visible, setVisible] = React.useState(false);

  return (
    <Field
      label={label}
      required={required}
      description={description}
      error={error}
      disabled={disabled}
    >
      <div className="relative flex w-full items-center">
        <Input
          id={id}
          name={name}
          type={visible ? "text" : "password"}
          autoComplete={autoComplete}
          autoCapitalize="none"
          autoCorrect="off"
          spellCheck={false}
          value={value}
          onChange={(event) => onChange(event.target.value)}
          onBlur={onBlur}
          className="pr-12"
        />
        <button
          type="button"
          onClick={() => setVisible((prev) => !prev)}
          aria-label={visible ? `Hide ${label.toLowerCase()}` : `Show ${label.toLowerCase()}`}
          aria-pressed={visible}
          disabled={disabled}
          className="absolute right-1 inline-flex h-10 w-10 items-center justify-center rounded-[6px] text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-not-allowed disabled:opacity-50"
        >
          {visible ? (
            <EyeOff className="h-4 w-4" aria-hidden="true" />
          ) : (
            <Eye className="h-4 w-4" aria-hidden="true" />
          )}
        </button>
      </div>
    </Field>
  );
}
