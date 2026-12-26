import { Button, Field, Input, Select } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  ANALYTICS_MAX_QUERY_DAYS,
  ANALYTICS_PRESET_OPTIONS,
  ANALYTICS_TIMEZONE_OPTIONS,
  type AnalyticsDatePreset,
} from "../analytics-format";
import type { AnalyticsTimezoneValue } from "../api/analytics-api";

export function AnalyticsFilters({
  preset,
  draftStartDate,
  draftEndDate,
  timezone,
  validationError,
  loading,
  onPresetSelect,
  onDraftStartChange,
  onDraftEndChange,
  onTimezoneChange,
  onApplyCustomRange,
}: {
  readonly preset: AnalyticsDatePreset;
  readonly draftStartDate: string;
  readonly draftEndDate: string;
  readonly timezone: AnalyticsTimezoneValue;
  readonly validationError: string | null;
  readonly loading: boolean;
  readonly onPresetSelect: (preset: Exclude<AnalyticsDatePreset, "CUSTOM">) => void;
  readonly onDraftStartChange: (value: string) => void;
  readonly onDraftEndChange: (value: string) => void;
  readonly onTimezoneChange: (timezone: AnalyticsTimezoneValue) => void;
  readonly onApplyCustomRange: () => void;
}) {
  return (
    <SurfaceCard
      title="Reporting window"
      description={`Inclusive calendar dates in the selected timezone (max ${ANALYTICS_MAX_QUERY_DAYS} days).`}
    >
      <div className="space-y-4">
        <div
          className="flex flex-wrap items-center gap-2"
          role="group"
          aria-label="Date range presets"
        >
          {ANALYTICS_PRESET_OPTIONS.map((option) => (
            <Button
              key={option.value}
              type="button"
              size="sm"
              variant={preset === option.value ? "primary" : "outline"}
              aria-pressed={preset === option.value}
              disabled={loading}
              onClick={() => onPresetSelect(option.value)}
            >
              {option.label}
            </Button>
          ))}
        </div>

        <form
          className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4 lg:items-end"
          onSubmit={(e) => {
            e.preventDefault();
            onApplyCustomRange();
          }}
        >
          <Field label="Start date">
            <Input
              type="date"
              value={draftStartDate}
              onChange={(e) => onDraftStartChange(e.target.value)}
              disabled={loading}
            />
          </Field>
          <Field label="End date">
            <Input
              type="date"
              value={draftEndDate}
              onChange={(e) => onDraftEndChange(e.target.value)}
              disabled={loading}
            />
          </Field>
          <Field label="Reporting timezone">
            <Select
              aria-label="Reporting timezone"
              value={timezone}
              disabled={loading}
              onChange={(e) => onTimezoneChange(e.target.value as AnalyticsTimezoneValue)}
            >
              {ANALYTICS_TIMEZONE_OPTIONS.map((tz) => (
                <option key={tz.value} value={tz.value}>
                  {tz.label}
                </option>
              ))}
            </Select>
          </Field>
          <div className="flex items-end">
            <Button type="submit" variant="outline" className="w-full sm:w-auto" disabled={loading}>
              Apply range
            </Button>
          </div>
        </form>

        {validationError ? (
          <p className="text-xs font-medium text-danger" role="alert">
            {validationError}
          </p>
        ) : null}
      </div>
    </SurfaceCard>
  );
}
