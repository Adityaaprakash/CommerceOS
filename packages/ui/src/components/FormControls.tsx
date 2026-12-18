"use client";

import * as React from "react";
import { AlertCircle } from "lucide-react";
import { cn } from "../lib/cn";

export interface FieldContextValue {
  readonly inputId: string;
  readonly descriptionId?: string;
  readonly errorId?: string;
  readonly invalid: boolean;
  readonly required: boolean;
  readonly disabled: boolean;
}

const FieldContext = React.createContext<FieldContextValue | null>(null);

export interface FieldProps {
  readonly id?: string;
  readonly label: React.ReactNode;
  readonly description?: React.ReactNode;
  readonly error?: React.ReactNode;
  readonly required?: boolean;
  readonly disabled?: boolean;
  readonly className?: string;
  readonly children: React.ReactNode;
}

export function Field({
  id,
  label,
  description,
  error,
  required = false,
  disabled = false,
  className,
  children,
}: FieldProps): React.JSX.Element {
  const generatedId = React.useId();
  const inputId = id ?? `cos-field-${generatedId}`;
  const descriptionId = description ? `${inputId}-desc` : undefined;
  const errorId = error ? `${inputId}-error` : undefined;
  const invalid = Boolean(error);

  const contextValue: FieldContextValue = {
    inputId,
    descriptionId,
    errorId,
    invalid,
    required,
    disabled,
  };

  return (
    <FieldContext.Provider value={contextValue}>
      <div data-slot="field" className={cn("flex min-w-0 flex-col gap-1.5", className)}>
        <FieldLabel htmlFor={inputId} required={required} disabled={disabled}>
          {label}
        </FieldLabel>
        {children}
        {description ? <FieldDescription id={descriptionId}>{description}</FieldDescription> : null}
        {error ? <FieldError id={errorId}>{error}</FieldError> : null}
      </div>
    </FieldContext.Provider>
  );
}

export interface FieldLabelProps extends React.LabelHTMLAttributes<HTMLLabelElement> {
  readonly required?: boolean;
  readonly disabled?: boolean;
}

export function FieldLabel({
  required = false,
  disabled = false,
  className,
  children,
  ...props
}: FieldLabelProps): React.JSX.Element {
  return (
    <label
      data-slot="field-label"
      className={cn(
        "text-sm font-medium leading-snug text-ink",
        disabled && "text-disabled-ink",
        className,
      )}
      {...props}
    >
      {children}
      {required ? (
        <span className="ml-1 text-danger" aria-hidden="true">
          *
        </span>
      ) : null}
      {required ? <span className="sr-only"> (required)</span> : null}
    </label>
  );
}

export function FieldDescription({
  className,
  ...props
}: React.HTMLAttributes<HTMLParagraphElement>): React.JSX.Element {
  return (
    <p
      data-slot="field-description"
      className={cn("text-xs leading-normal text-ink-muted", className)}
      {...props}
    />
  );
}

export function FieldError({
  className,
  children,
  ...props
}: React.HTMLAttributes<HTMLParagraphElement>): React.JSX.Element {
  return (
    <p
      data-slot="field-error"
      role="alert"
      className={cn("inline-flex items-start gap-1.5 text-xs font-medium text-danger", className)}
      {...props}
    >
      <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
      <span>{children}</span>
    </p>
  );
}

function resolveAriaDescribedBy(
  explicit: string | undefined,
  ctx: FieldContextValue | null,
): string | undefined {
  const tokens = [explicit, ctx?.descriptionId, ctx?.errorId].filter((v): v is string =>
    Boolean(v && v.trim()),
  );
  return tokens.length > 0 ? tokens.join(" ") : undefined;
}

const baseControlClasses =
  "w-full min-h-11 rounded-[4px] border bg-surface px-3 py-2 text-base md:text-sm text-ink placeholder:text-ink-subtle transition-colors duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-not-allowed disabled:bg-disabled-bg disabled:text-disabled-ink read-only:bg-surface-subtle";

export interface InputProps extends React.InputHTMLAttributes<HTMLInputElement> {
  readonly invalid?: boolean;
}

export function Input({
  id,
  invalid,
  required,
  disabled,
  className,
  "aria-describedby": ariaDescribedBy,
  "aria-invalid": ariaInvalid,
  ...props
}: InputProps): React.JSX.Element {
  const ctx = React.useContext(FieldContext);
  const isInvalid = Boolean(invalid ?? ariaInvalid ?? ctx?.invalid);
  const isDisabled = Boolean(disabled ?? ctx?.disabled);
  const isRequired = Boolean(required ?? ctx?.required);

  return (
    <input
      data-slot="input"
      id={id ?? ctx?.inputId}
      required={isRequired}
      disabled={isDisabled}
      aria-invalid={isInvalid ? "true" : undefined}
      aria-describedby={resolveAriaDescribedBy(ariaDescribedBy, ctx)}
      className={cn(
        baseControlClasses,
        isInvalid ? "border-danger" : "border-border-strong hover:border-border-hover",
        className,
      )}
      {...props}
    />
  );
}

export interface TextareaProps extends React.TextareaHTMLAttributes<HTMLTextAreaElement> {
  readonly invalid?: boolean;
}

export function Textarea({
  id,
  invalid,
  required,
  disabled,
  rows = 4,
  className,
  "aria-describedby": ariaDescribedBy,
  "aria-invalid": ariaInvalid,
  ...props
}: TextareaProps): React.JSX.Element {
  const ctx = React.useContext(FieldContext);
  const isInvalid = Boolean(invalid ?? ariaInvalid ?? ctx?.invalid);
  const isDisabled = Boolean(disabled ?? ctx?.disabled);
  const isRequired = Boolean(required ?? ctx?.required);

  return (
    <textarea
      data-slot="textarea"
      id={id ?? ctx?.inputId}
      rows={rows}
      required={isRequired}
      disabled={isDisabled}
      aria-invalid={isInvalid ? "true" : undefined}
      aria-describedby={resolveAriaDescribedBy(ariaDescribedBy, ctx)}
      className={cn(
        baseControlClasses,
        "min-h-[96px] resize-y",
        isInvalid ? "border-danger" : "border-border-strong hover:border-border-hover",
        className,
      )}
      {...props}
    />
  );
}

export interface SelectProps extends React.SelectHTMLAttributes<HTMLSelectElement> {
  readonly invalid?: boolean;
}

export function Select({
  id,
  invalid,
  required,
  disabled,
  className,
  children,
  "aria-describedby": ariaDescribedBy,
  "aria-invalid": ariaInvalid,
  ...props
}: SelectProps): React.JSX.Element {
  const ctx = React.useContext(FieldContext);
  const isInvalid = Boolean(invalid ?? ariaInvalid ?? ctx?.invalid);
  const isDisabled = Boolean(disabled ?? ctx?.disabled);
  const isRequired = Boolean(required ?? ctx?.required);

  return (
    <select
      data-slot="select"
      id={id ?? ctx?.inputId}
      required={isRequired}
      disabled={isDisabled}
      aria-invalid={isInvalid ? "true" : undefined}
      aria-describedby={resolveAriaDescribedBy(ariaDescribedBy, ctx)}
      className={cn(
        baseControlClasses,
        "cursor-pointer",
        isInvalid ? "border-danger" : "border-border-strong hover:border-border-hover",
        className,
      )}
      {...props}
    >
      {children}
    </select>
  );
}

export interface ChoiceControlProps extends Omit<
  React.InputHTMLAttributes<HTMLInputElement>,
  "type"
> {
  readonly label: React.ReactNode;
  readonly description?: React.ReactNode;
  readonly error?: React.ReactNode;
}

function ChoiceControl({
  controlType,
  id,
  label,
  description,
  error,
  disabled,
  className,
  ...props
}: ChoiceControlProps & { readonly controlType: "checkbox" | "radio" }): React.JSX.Element {
  const generatedId = React.useId();
  const controlId = id ?? `cos-${controlType}-${generatedId}`;
  const descId = description ? `${controlId}-desc` : undefined;
  const errId = error ? `${controlId}-error` : undefined;
  const describedBy = [descId, errId].filter(Boolean).join(" ") || undefined;

  return (
    <div data-slot={controlType} className={cn("flex min-w-0 flex-col gap-1", className)}>
      <label
        htmlFor={controlId}
        className={cn(
          "inline-flex min-h-11 cursor-pointer items-start gap-3 py-2 text-sm text-ink",
          disabled && "cursor-not-allowed text-disabled-ink",
        )}
      >
        <input
          id={controlId}
          type={controlType}
          disabled={disabled}
          aria-invalid={error ? "true" : undefined}
          aria-describedby={describedBy}
          className={cn(
            "mt-0.5 h-5 w-5 shrink-0 cursor-pointer border border-border-strong accent-[var(--cos-accent)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-not-allowed",
            controlType === "checkbox" ? "rounded-[4px]" : "rounded-full",
            error && "border-danger",
          )}
          {...props}
        />
        <span className="flex min-w-0 flex-col gap-0.5">
          <span className="font-medium leading-snug">{label}</span>
          {description ? (
            <span id={descId} className="text-xs font-normal text-ink-muted">
              {description}
            </span>
          ) : null}
        </span>
      </label>
      {error ? (
        <FieldError id={errId} className="pl-8">
          {error}
        </FieldError>
      ) : null}
    </div>
  );
}

export function Checkbox(props: ChoiceControlProps): React.JSX.Element {
  return <ChoiceControl controlType="checkbox" {...props} />;
}

export function Radio(props: ChoiceControlProps): React.JSX.Element {
  return <ChoiceControl controlType="radio" {...props} />;
}

export interface RadioGroupProps {
  readonly legend: React.ReactNode;
  readonly description?: React.ReactNode;
  readonly error?: React.ReactNode;
  readonly required?: boolean;
  readonly className?: string;
  readonly children: React.ReactNode;
}

export function RadioGroup({
  legend,
  description,
  error,
  required = false,
  className,
  children,
}: RadioGroupProps): React.JSX.Element {
  const groupId = React.useId();
  const errorId = error ? `${groupId}-error` : undefined;
  const descriptionId = description ? `${groupId}-desc` : undefined;

  return (
    <fieldset
      data-slot="radio-group"
      aria-invalid={error ? "true" : undefined}
      aria-describedby={[descriptionId, errorId].filter(Boolean).join(" ") || undefined}
      className={cn("min-w-0 border-0 p-0", className)}
    >
      <legend className="text-sm font-medium text-ink">
        {legend}
        {required ? (
          <span className="ml-1 text-danger" aria-hidden="true">
            *
          </span>
        ) : null}
      </legend>
      {description ? (
        <FieldDescription id={descriptionId} className="mt-1">
          {description}
        </FieldDescription>
      ) : null}
      <div className="mt-1 flex flex-col gap-1">{children}</div>
      {error ? (
        <FieldError id={errorId} className="mt-1">
          {error}
        </FieldError>
      ) : null}
    </fieldset>
  );
}
