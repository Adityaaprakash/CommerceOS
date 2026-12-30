import { CheckCircle2, Info, XCircle } from "lucide-react";
import { Badge } from "@commerceos/ui";
import type { LocalContrastEvaluation } from "../validation/theme-validation";

export function ContrastFeedbackPanel({
  evaluation,
}: {
  readonly evaluation: LocalContrastEvaluation;
}) {
  return (
    <div className="space-y-2.5" role={evaluation.valid ? "status" : "alert"} aria-live="polite">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-xs font-semibold text-ink">WCAG 2.2 AA contrast checks (ADR-016)</p>
        <Badge tone={evaluation.valid ? "success" : "danger"}>
          {evaluation.valid ? "Required checks pass" : "Contrast fix required"}
        </Badge>
      </div>
      <ul className="divide-y divide-border rounded-[6px] border border-border bg-surface">
        {evaluation.checks.map((check) => {
          const isAdvisoryFail = !check.required && !check.passed;
          return (
            <li key={check.id} className="flex items-start gap-2.5 px-3 py-2.5 text-xs">
              <div className="mt-0.5 shrink-0">
                {check.passed ? (
                  <CheckCircle2 className="h-4 w-4 text-success" aria-hidden="true" />
                ) : isAdvisoryFail ? (
                  <Info className="h-4 w-4 text-info" aria-hidden="true" />
                ) : (
                  <XCircle className="h-4 w-4 text-danger" aria-hidden="true" />
                )}
              </div>
              <div className="min-w-0 flex-1 space-y-0.5">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="font-medium text-ink">{check.label}</span>
                  <span className="cos-tabular font-mono text-[11px] text-ink-muted">
                    {check.measuredRatio !== null ? `${check.measuredRatio.toFixed(2)}:1` : "—"} /{" "}
                    {check.requiredRatio.toFixed(1)}:1 min
                  </span>
                  <Badge tone={check.passed ? "success" : isAdvisoryFail ? "info" : "danger"}>
                    {check.passed ? "Pass" : isAdvisoryFail ? "Protected fallback" : "Fail"}
                  </Badge>
                </div>
                <p className="text-[11px] text-ink-muted">{check.guidance}</p>
                <div className="flex flex-wrap items-center gap-2 pt-0.5 font-mono text-[11px] text-ink-muted">
                  <span className="inline-flex items-center gap-1">
                    <span
                      className="inline-block h-3 w-3 rounded-[2px] border border-border-strong"
                      style={{
                        backgroundColor: /^#[0-9A-Fa-f]{6}$/.test(check.foregroundHex)
                          ? check.foregroundHex
                          : "transparent",
                      }}
                      aria-hidden="true"
                    />
                    FG {check.foregroundHex}
                  </span>
                  <span className="inline-flex items-center gap-1">
                    <span
                      className="inline-block h-3 w-3 rounded-[2px] border border-border-strong"
                      style={{
                        backgroundColor: /^#[0-9A-Fa-f]{6}$/.test(check.backgroundHex)
                          ? check.backgroundHex
                          : "transparent",
                      }}
                      aria-hidden="true"
                    />
                    BG {check.backgroundHex}
                  </span>
                </div>
              </div>
            </li>
          );
        })}
      </ul>
      <p className="text-[11px] text-ink-muted">
        Server validation remains authoritative on save. Protected inline accent text resolves to{" "}
        <span className="font-mono text-ink">{evaluation.resolvedAccentInkHex}</span>.
      </p>
    </div>
  );
}
