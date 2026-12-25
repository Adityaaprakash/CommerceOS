import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { RefreshCw } from "lucide-react";
import { Link } from "react-router";
import type { PrivacyRequestResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, ErrorState, Select } from "@commerceos/ui";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableEmptyRow,
  DataTableHeaderCell,
  DataTableLoadingRows,
  DataTableToolbar,
} from "../../../components/tables/DataTable";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import {
  listCustomers,
  listPrivacyRequests,
  type PrivacyRequestStatusValue,
} from "../api/customers-api";
import {
  CUSTOMER_PAGE_SIZE_OPTIONS,
  formatCustomerTimestamp,
  formatShortCustomerId,
  formatVerificationMethod,
  isCustomerAnonymized,
  PRIVACY_REQUEST_STATUS_OPTIONS,
  validateCustomerSearchQuery,
} from "../customer-format";
import {
  CustomerStatusBadge,
  PrivacyDecisionBadge,
  PrivacyRequestStatusBadge,
  PrivacyRequestTypeBadge,
} from "../components/CustomerStatusBadges";
import { PrivacyDecisionDialog } from "../components/PrivacyDecisionDialog";

function isInvalidCursorError(err: unknown): boolean {
  return (
    isMerchantApiError(err) &&
    (err.kind === "VALIDATION" ||
      err.code === "INVALID_CURSOR" ||
      err.violations.some((v) => v.pointer.toLowerCase().includes("cursor")))
  );
}

export function CustomersPage() {
  const { apiClient } = useMerchantRuntime();
  const queryClient = useQueryClient();
  const { activeTenantId, activeWorkspace, status: workspaceStatus } = useMerchantWorkspace();
  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canManagePrivacy = evaluator.hasAnyPermission(["PRIVACY_MANAGE"]);

  // Keep customer search PII strictly in transient React state — never in URLs or Web Storage.
  const [draftSearch, setDraftSearch] = React.useState("");
  const [committedSearch, setCommittedSearch] = React.useState("");
  const [limit, setLimit] = React.useState<number>(20);
  const [cursorStack, setCursorStack] = React.useState<string[]>([]);
  const currentCursor = cursorStack[cursorStack.length - 1];

  const [privacyStatus, setPrivacyStatus] = React.useState<PrivacyRequestStatusValue | "">("");
  const [privacyLimit, setPrivacyLimit] = React.useState<number>(20);
  const [privacyCursorStack, setPrivacyCursorStack] = React.useState<string[]>([]);
  const currentPrivacyCursor = privacyCursorStack[privacyCursorStack.length - 1];

  const [decisionTarget, setDecisionTarget] = React.useState<{
    readonly request: PrivacyRequestResponse;
    readonly action: "COMPLETE" | "REJECT";
  } | null>(null);
  const [privacyNotice, setPrivacyNotice] = React.useState<string | null>(null);

  React.useEffect(() => {
    const timer = window.setTimeout(() => {
      setCommittedSearch((prev) => {
        if (prev === draftSearch) return prev;
        setCursorStack([]);
        return draftSearch;
      });
    }, 300);
    return () => window.clearTimeout(timer);
  }, [draftSearch]);

  const draftValidation = React.useMemo(
    () => validateCustomerSearchQuery(draftSearch),
    [draftSearch],
  );
  const searchValidation = React.useMemo(
    () => validateCustomerSearchQuery(committedSearch),
    [committedSearch],
  );

  const customersQuery = useQuery({
    queryKey: activeTenantId
      ? [
          ...merchantQueryKeys.tenant(activeTenantId).customers(),
          {
            q: searchValidation.ok ? (searchValidation.value ?? null) : null,
            cursor: currentCursor ?? null,
            limit,
          },
        ]
      : ["merchant", "customers", "unselected"],
    queryFn: ({ signal }) => {
      if (!activeTenantId || !searchValidation.ok) {
        return Promise.resolve({ items: [], hasMore: false });
      }
      return listCustomers(
        apiClient,
        {
          q: searchValidation.value,
          cursor: currentCursor,
          limit,
        },
        signal,
      );
    },
    enabled: Boolean(activeTenantId) && searchValidation.ok,
    retry: false,
  });

  const privacyQuery = useQuery({
    queryKey: activeTenantId
      ? [
          ...merchantQueryKeys.tenant(activeTenantId).privacyRequests(),
          {
            status: privacyStatus || null,
            cursor: currentPrivacyCursor ?? null,
            limit: privacyLimit,
          },
        ]
      : ["merchant", "privacy-requests", "unselected"],
    queryFn: ({ signal }) => {
      if (!activeTenantId) {
        return Promise.resolve({ items: [], hasMore: false });
      }
      return listPrivacyRequests(
        apiClient,
        {
          status: privacyStatus || undefined,
          cursor: currentPrivacyCursor,
          limit: privacyLimit,
        },
        signal,
      );
    },
    enabled: Boolean(activeTenantId) && canManagePrivacy,
    retry: false,
  });

  const items = customersQuery.data?.items ?? [];
  const hasMore = Boolean(customersQuery.data?.hasMore && customersQuery.data?.nextCursor);
  const hasPrevious = cursorStack.length > 0;
  const isFiltered = Boolean(draftSearch.trim());
  const customerCursorInvalid =
    customersQuery.isError && isInvalidCursorError(customersQuery.error);

  const privacyItems = privacyQuery.data?.items ?? [];
  const privacyHasMore = Boolean(privacyQuery.data?.hasMore && privacyQuery.data?.nextCursor);
  const privacyHasPrevious = privacyCursorStack.length > 0;
  const privacyCursorInvalid = privacyQuery.isError && isInvalidCursorError(privacyQuery.error);

  function resetSearch() {
    setDraftSearch("");
    setCommittedSearch("");
    setCursorStack([]);
  }

  return (
    <div className="space-y-6">
      <PageHeader
        title="Customers"
        description="Tenant customer directory with masked list contacts, saved address counts, and authorized DPDP privacy requests."
        actions={
          <Button
            variant="outline"
            size="md"
            onClick={() => {
              if (!activeTenantId) return;
              void queryClient.invalidateQueries({
                queryKey: merchantQueryKeys.tenant(activeTenantId).customers(),
              });
            }}
            disabled={customersQuery.isFetching}
          >
            <RefreshCw className="h-4 w-4" aria-hidden="true" />
            Refresh
          </Button>
        }
      />

      <SurfaceCard
        title="Customer directory"
        description="Directory rows display masked contact identifiers and saved address counts only. Open a customer profile to view authorized details and linked orders."
      >
        <div className="space-y-4">
          {!draftValidation.ok || !searchValidation.ok ? (
            <Alert tone="warning" title="Search needs at least 3 characters">
              {!draftValidation.ok
                ? draftValidation.message
                : !searchValidation.ok
                  ? searchValidation.message
                  : ""}
            </Alert>
          ) : null}

          {customersQuery.isError ? (
            customerCursorInvalid ? (
              <ErrorState
                title="Pagination cursor expired"
                description="Your current customer directory cursor is no longer valid for this workspace or query."
                action={
                  <Button
                    variant="primary"
                    size="md"
                    onClick={() => {
                      setCursorStack([]);
                      void customersQuery.refetch();
                    }}
                  >
                    Reset to first page
                  </Button>
                }
              />
            ) : (
              <ErrorState
                title="Could not load customers"
                description={getMerchantErrorMessage(customersQuery.error)}
                action={
                  <Button variant="primary" size="md" onClick={() => void customersQuery.refetch()}>
                    Retry
                  </Button>
                }
              />
            )
          ) : null}

          <DataTableContainer
            caption="Tenant customer directory"
            toolbar={
              <div className="space-y-2 border-b border-border">
                <DataTableToolbar
                  className="border-b-0"
                  searchValue={draftSearch}
                  onSearchChange={setDraftSearch}
                  searchPlaceholder="Search name (3+), exact email, or last 4 phone…"
                  searchLabel="Search customers by name, exact email, 10-digit phone, or last 4 digits"
                  filterSlot={
                    <Select
                      aria-label="Customer rows per page"
                      value={String(limit)}
                      onChange={(event) => {
                        setLimit(Number(event.target.value));
                        setCursorStack([]);
                      }}
                      className="min-h-10 w-full sm:w-auto"
                    >
                      {CUSTOMER_PAGE_SIZE_OPTIONS.map((opt) => (
                        <option key={opt} value={String(opt)}>
                          {opt} per page
                        </option>
                      ))}
                    </Select>
                  }
                  actionSlot={
                    isFiltered ? (
                      <Button variant="outline" size="sm" onClick={resetSearch}>
                        Clear search
                      </Button>
                    ) : undefined
                  }
                />
                <p className="px-4 pb-3 text-xs text-ink-muted">
                  Search matches display name, exact normalized email, exact 10-digit phone, or
                  exact last 4 phone digits (3–120 characters). Queries stay out of browser URLs and
                  storage.
                </p>
              </div>
            }
            pagination={{
              hasPrevious,
              hasNext: hasMore,
              pageLabel: `Page ${cursorStack.length + 1} (${items.length} loaded)`,
              onPrevious: () => setCursorStack((prev) => prev.slice(0, -1)),
              onNext: () => {
                const next = customersQuery.data?.nextCursor;
                if (next) setCursorStack((prev) => [...prev, next]);
              },
            }}
          >
            <thead>
              <tr>
                <DataTableHeaderCell>Customer</DataTableHeaderCell>
                <DataTableHeaderCell>Masked email</DataTableHeaderCell>
                <DataTableHeaderCell>Masked phone</DataTableHeaderCell>
                <DataTableHeaderCell>Verification</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Saved addresses</DataTableHeaderCell>
                <DataTableHeaderCell>Status</DataTableHeaderCell>
                <DataTableHeaderCell>Created (IST)</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Details</DataTableHeaderCell>
              </tr>
            </thead>
            {customersQuery.isLoading ? (
              <DataTableLoadingRows columns={8} rows={5} />
            ) : items.length === 0 ? (
              <DataTableEmptyRow
                colSpan={8}
                title={isFiltered ? "No matching customers" : "No registered customers yet"}
                description={
                  isFiltered
                    ? "Try a full name (3+ chars), exact email address, 10-digit phone number, or last 4 phone digits. Erased accounts are excluded from directory searches."
                    : "Registered storefront accounts appear here once created. Guest orders do not create directory profiles unless verified and linked."
                }
              />
            ) : (
              <tbody>
                {items.map((customer) => {
                  const anonymized = isCustomerAnonymized(customer);
                  return (
                    <tr
                      key={customer.id}
                      className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                    >
                      <td className="px-4 py-3 align-top">
                        <div className="space-y-1">
                          <div className="flex flex-wrap items-center gap-1.5">
                            {customer.id ? (
                              <Link
                                to={`/customers/${customer.id}`}
                                className="font-medium text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                              >
                                {customer.displayName ||
                                  (anonymized ? "Deleted Customer" : "Customer")}
                              </Link>
                            ) : (
                              <span className="font-medium text-ink">
                                {customer.displayName || "Customer"}
                              </span>
                            )}
                            {anonymized ? <Badge tone="neutral">DPDP Erased</Badge> : null}
                          </div>
                          <p className="font-mono text-xs text-ink-muted">
                            {formatShortCustomerId(customer.id)}
                          </p>
                        </div>
                      </td>
                      <td className="px-4 py-3 align-top font-mono text-xs text-ink">
                        {anonymized ? (
                          <span className="text-ink-muted">Erased</span>
                        ) : (
                          (customer.emailMasked ?? "—")
                        )}
                      </td>
                      <td className="px-4 py-3 align-top font-mono text-xs text-ink">
                        {anonymized ? (
                          <span className="text-ink-muted">Erased</span>
                        ) : (
                          (customer.phoneMasked ?? "—")
                        )}
                      </td>
                      <td className="px-4 py-3 align-top whitespace-nowrap">
                        {anonymized ? (
                          <Badge tone="neutral">Cleared</Badge>
                        ) : customer.emailVerified ? (
                          <Badge tone="success">Email verified</Badge>
                        ) : (
                          <Badge tone="warning">Unverified</Badge>
                        )}
                      </td>
                      <td className="px-4 py-3 align-top text-right cos-tabular text-ink">
                        {customer.savedAddressCount ?? 0}
                      </td>
                      <td className="px-4 py-3 align-top whitespace-nowrap">
                        <CustomerStatusBadge status={customer.status} />
                      </td>
                      <td className="px-4 py-3 align-top whitespace-nowrap text-xs text-ink-muted">
                        {formatCustomerTimestamp(customer.createdAt)}
                      </td>
                      <td className="px-4 py-3 align-top whitespace-nowrap text-right">
                        {customer.id ? (
                          <Link
                            to={`/customers/${customer.id}`}
                            className="inline-flex min-h-8 whitespace-nowrap items-center rounded-[4px] border border-border px-2.5 text-xs font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                          >
                            View profile
                          </Link>
                        ) : null}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            )}
          </DataTableContainer>
        </div>
      </SurfaceCard>

      <PermissionGate anyOf={["PRIVACY_MANAGE"]}>
        <SurfaceCard
          title="DPDP privacy requests"
          description="Review verified shopper export, access, correction, and erasure requests. Completing a Delete request triggers synchronous DPDP anonymization."
        >
          <div className="space-y-4">
            {privacyNotice ? (
              <Alert tone="info" title="Privacy request updated">
                {privacyNotice}
              </Alert>
            ) : null}

            {privacyQuery.isError ? (
              privacyCursorInvalid ? (
                <ErrorState
                  title="Privacy request cursor expired"
                  description="Your current pagination cursor is no longer valid."
                  action={
                    <Button
                      variant="primary"
                      size="md"
                      onClick={() => {
                        setPrivacyCursorStack([]);
                        void privacyQuery.refetch();
                      }}
                    >
                      Reset to first page
                    </Button>
                  }
                />
              ) : (
                <ErrorState
                  title="Could not load privacy requests"
                  description={getMerchantErrorMessage(privacyQuery.error)}
                  action={
                    <Button variant="primary" size="md" onClick={() => void privacyQuery.refetch()}>
                      Retry
                    </Button>
                  }
                />
              )
            ) : null}

            <DataTableContainer
              caption="Tenant DPDP privacy requests"
              toolbar={
                <DataTableToolbar
                  filterSlot={
                    <>
                      <Select
                        aria-label="Filter privacy requests by status"
                        value={privacyStatus}
                        onChange={(event) => {
                          setPrivacyStatus(event.target.value as PrivacyRequestStatusValue | "");
                          setPrivacyCursorStack([]);
                        }}
                        className="min-h-10 w-full sm:w-auto"
                      >
                        <option value="">All statuses</option>
                        {PRIVACY_REQUEST_STATUS_OPTIONS.map((opt) => (
                          <option key={opt.value} value={opt.value}>
                            {opt.label}
                          </option>
                        ))}
                      </Select>
                      <Select
                        aria-label="Privacy rows per page"
                        value={String(privacyLimit)}
                        onChange={(event) => {
                          setPrivacyLimit(Number(event.target.value));
                          setPrivacyCursorStack([]);
                        }}
                        className="min-h-10 w-full sm:w-auto"
                      >
                        {CUSTOMER_PAGE_SIZE_OPTIONS.map((opt) => (
                          <option key={opt} value={String(opt)}>
                            {opt} per page
                          </option>
                        ))}
                      </Select>
                    </>
                  }
                  actionSlot={
                    privacyStatus ? (
                      <Button
                        variant="outline"
                        size="sm"
                        onClick={() => {
                          setPrivacyStatus("");
                          setPrivacyCursorStack([]);
                        }}
                      >
                        Clear filter
                      </Button>
                    ) : undefined
                  }
                />
              }
              pagination={{
                hasPrevious: privacyHasPrevious,
                hasNext: privacyHasMore,
                pageLabel: `Page ${privacyCursorStack.length + 1} (${privacyItems.length} loaded)`,
                onPrevious: () => setPrivacyCursorStack((prev) => prev.slice(0, -1)),
                onNext: () => {
                  const next = privacyQuery.data?.nextCursor;
                  if (next) setPrivacyCursorStack((prev) => [...prev, next]);
                },
              }}
            >
              <thead>
                <tr>
                  <DataTableHeaderCell>Request</DataTableHeaderCell>
                  <DataTableHeaderCell>Type</DataTableHeaderCell>
                  <DataTableHeaderCell>Verification</DataTableHeaderCell>
                  <DataTableHeaderCell>Status & decision</DataTableHeaderCell>
                  <DataTableHeaderCell>Submitted (IST)</DataTableHeaderCell>
                  <DataTableHeaderCell align="right">Actions</DataTableHeaderCell>
                </tr>
              </thead>
              {privacyQuery.isLoading ? (
                <DataTableLoadingRows columns={6} rows={3} />
              ) : privacyItems.length === 0 ? (
                <DataTableEmptyRow
                  colSpan={6}
                  title={privacyStatus ? "No matching privacy requests" : "No privacy requests"}
                  description="Customer access, export, correction, and deletion requests appear here when submitted."
                />
              ) : (
                <tbody>
                  {privacyItems.map((req) => {
                    const isTerminal = req.status === "COMPLETED" || req.status === "REJECTED";
                    return (
                      <tr
                        key={req.id}
                        className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                      >
                        <td className="px-4 py-3 align-top">
                          <div className="space-y-1">
                            <p className="font-mono text-xs text-ink">
                              {formatShortCustomerId(req.id)}
                            </p>
                            {req.customerId ? (
                              <Link
                                to={`/customers/${req.customerId}`}
                                className="text-xs font-medium text-ink underline-offset-4 hover:underline"
                              >
                                Subject {formatShortCustomerId(req.customerId)}
                              </Link>
                            ) : (
                              <span className="text-xs text-ink-muted">Detached subject</span>
                            )}
                          </div>
                        </td>
                        <td className="px-4 py-3 align-top">
                          <PrivacyRequestTypeBadge type={req.type} />
                        </td>
                        <td className="px-4 py-3 align-top text-xs text-ink-muted">
                          {formatVerificationMethod(req.verificationMethod)}
                        </td>
                        <td className="px-4 py-3 align-top">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <PrivacyRequestStatusBadge status={req.status} />
                            {req.decision ? <PrivacyDecisionBadge decision={req.decision} /> : null}
                          </div>
                          {req.decisionReason ? (
                            <p className="mt-1 max-w-xs break-words text-xs text-ink-muted">
                              {req.decisionReason}
                            </p>
                          ) : null}
                        </td>
                        <td className="px-4 py-3 align-top whitespace-nowrap text-xs text-ink-muted">
                          {formatCustomerTimestamp(req.createdAt)}
                        </td>
                        <td className="px-4 py-3 align-top text-right">
                          {isTerminal ? (
                            <span className="text-xs text-ink-muted">
                              {formatCustomerTimestamp(req.completedAt ?? req.rejectedAt)}
                            </span>
                          ) : (
                            <div className="inline-flex flex-wrap justify-end gap-2">
                              <Button
                                size="sm"
                                variant={req.type === "DELETE" ? "destructive" : "primary"}
                                onClick={() =>
                                  setDecisionTarget({ request: req, action: "COMPLETE" })
                                }
                              >
                                {req.type === "DELETE" ? "Complete erasure" : "Complete"}
                              </Button>
                              <Button
                                size="sm"
                                variant="outline"
                                onClick={() =>
                                  setDecisionTarget({ request: req, action: "REJECT" })
                                }
                              >
                                Reject
                              </Button>
                            </div>
                          )}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              )}
            </DataTableContainer>
          </div>
        </SurfaceCard>
      </PermissionGate>

      {activeTenantId ? (
        <PrivacyDecisionDialog
          open={Boolean(decisionTarget)}
          request={decisionTarget?.request ?? null}
          action={decisionTarget?.action ?? "COMPLETE"}
          tenantId={activeTenantId}
          onClose={() => setDecisionTarget(null)}
          onCompleted={(updated) => {
            setPrivacyNotice(
              `Request ${formatShortCustomerId(updated.id)} transitioned to ${updated.status ?? "UPDATED"}.`,
            );
          }}
        />
      ) : null}
    </div>
  );
}
