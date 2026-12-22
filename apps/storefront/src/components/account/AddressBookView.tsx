"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { MapPin, Plus, Trash2 } from "lucide-react";
import type { CustomerAddressResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, Dialog, EmptyState, Text } from "@commerceos/ui";
import {
  createBrowserAccountClient,
  type BrowserAccountClient,
} from "../../lib/account/account-client";
import { classifyAccountError } from "../../lib/account/account-validation";
import { requireCsrfToken } from "../../lib/auth/auth-validation";
import { useShopperSession } from "../auth/ShopperSessionProvider";

export interface AddressBookViewProps {
  readonly initialAddresses: readonly CustomerAddressResponse[];
  readonly fromCheckout?: boolean;
  readonly clientFactory?: () => BrowserAccountClient;
}

export function AddressBookView({
  initialAddresses,
  fromCheckout = false,
  clientFactory,
}: AddressBookViewProps): React.JSX.Element {
  const router = useRouter();
  const { setSession } = useShopperSession();
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserAccountClient()),
    [clientFactory],
  );

  const [addresses, setAddresses] =
    React.useState<readonly CustomerAddressResponse[]>(initialAddresses);
  const [busyId, setBusyId] = React.useState<string | null>(null);
  const [deleteTarget, setDeleteTarget] = React.useState<CustomerAddressResponse | null>(null);
  const [feedback, setFeedback] = React.useState<{
    readonly tone: "success" | "warning" | "danger";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  async function refreshList() {
    const res = await client.listAddresses();
    setAddresses(Array.isArray(res.items) ? res.items : []);
  }

  async function handleSetDefault(address: CustomerAddressResponse) {
    if (!address.id || busyId) {
      return;
    }
    setBusyId(address.id);
    setFeedback(null);
    try {
      const csrf = await client.getCsrfToken();
      await client.updateAddress(
        address.id,
        { defaultFlag: true },
        typeof address.version === "number" ? address.version : 1,
        requireCsrfToken(csrf.csrfToken),
      );
      await refreshList();
      setFeedback({
        tone: "success",
        title: "Default address updated",
        message: "This address will be pre-selected at checkout.",
      });
      router.refresh();
    } catch (error) {
      const classified = classifyAccountError(error);
      if (classified.kind === "SESSION_EXPIRED") {
        setSession({ status: "SESSION_EXPIRED" });
        router.push("/auth/login?next=%2Faccount%2Faddresses&reason=expired");
        return;
      }
      if (classified.kind === "VERSION_CONFLICT" || classified.kind === "NOT_FOUND") {
        await refreshList().catch(() => undefined);
      }
      setFeedback({
        tone: classified.kind === "VERSION_CONFLICT" ? "warning" : "danger",
        title: "Could not update default address",
        message: classified.message,
      });
    } finally {
      setBusyId(null);
    }
  }

  async function confirmDelete() {
    if (!deleteTarget?.id || busyId) {
      return;
    }
    const target = deleteTarget;
    setBusyId(target.id!);
    setFeedback(null);
    try {
      const csrf = await client.getCsrfToken();
      await client.deleteAddress(target.id!, requireCsrfToken(csrf.csrfToken));
      await refreshList();
      setDeleteTarget(null);
      setFeedback({
        tone: "success",
        title: "Address removed",
        message: target.defaultFlag
          ? "Address removed. If other addresses remain, your earliest saved address is now the default."
          : "The delivery address has been removed from your account.",
      });
      router.refresh();
    } catch (error) {
      const classified = classifyAccountError(error);
      setDeleteTarget(null);
      if (classified.kind === "SESSION_EXPIRED") {
        setSession({ status: "SESSION_EXPIRED" });
        router.push("/auth/login?next=%2Faccount%2Faddresses&reason=expired");
        return;
      }
      await refreshList().catch(() => undefined);
      setFeedback({
        tone: "danger",
        title: "Could not delete address",
        message: classified.message,
      });
    } finally {
      setBusyId(null);
    }
  }

  return (
    <div className="space-y-5" data-slot="account-address-book">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <Text variant="muted" className="text-sm">
          Saved India delivery addresses (IN). PIN serviceability is verified live during checkout.
        </Text>
        <div className="flex flex-wrap gap-2">
          {fromCheckout ? (
            <Button asChild variant="outline" size="sm">
              <Link href="/checkout" prefetch={false}>
                Return to checkout
              </Link>
            </Button>
          ) : null}
          <Button asChild variant="primary" size="sm" data-slot="account-add-address-link">
            <Link href="/account/addresses/new" prefetch={false}>
              <Plus className="h-4 w-4" aria-hidden="true" />
              <span>Add new address</span>
            </Link>
          </Button>
        </div>
      </div>

      {feedback ? (
        <Alert tone={feedback.tone} title={feedback.title} data-slot="account-address-feedback">
          {feedback.message}
        </Alert>
      ) : null}

      {addresses.length === 0 ? (
        <EmptyState
          icon={<MapPin className="h-6 w-6" aria-hidden="true" />}
          title="No saved addresses yet"
          description="Save an India delivery address to reuse it across checkout quotes and future orders."
          action={
            <Button asChild variant="primary">
              <Link href="/account/addresses/new" prefetch={false}>
                Add your first address
              </Link>
            </Button>
          }
        />
      ) : (
        <ul className="grid grid-cols-1 gap-4 md:grid-cols-2" data-slot="account-address-list">
          {addresses.map((addr) => {
            const addrId = addr.id ?? "";
            const busy = busyId === addrId;
            return (
              <li
                key={addrId}
                data-slot="account-address-card"
                data-default={addr.defaultFlag ? "true" : "false"}
                className="flex flex-col justify-between gap-4 rounded-[8px] border border-border bg-surface p-5"
              >
                <div className="space-y-2">
                  <div className="flex flex-wrap items-start justify-between gap-2">
                    <p className="font-medium text-ink">{addr.recipientName}</p>
                    {addr.defaultFlag ? <Badge tone="success">Default</Badge> : null}
                  </div>
                  <address className="not-italic text-sm leading-relaxed text-ink-muted">
                    <p>{addr.line1}</p>
                    {addr.line2 ? <p>{addr.line2}</p> : null}
                    <p>
                      {addr.city}, {addr.stateCode} {addr.postalCode}
                    </p>
                    <p>India (IN)</p>
                    <p className="mt-1">Mobile: {addr.phone}</p>
                  </address>
                </div>

                <div className="flex flex-wrap items-center gap-2 border-t border-border pt-3">
                  <Button asChild variant="outline" size="sm">
                    <Link href={`/account/addresses/${addrId}/edit`} prefetch={false}>
                      Edit
                    </Link>
                  </Button>
                  {!addr.defaultFlag ? (
                    <Button
                      type="button"
                      variant="ghost"
                      size="sm"
                      loading={busy}
                      loadingText="Updating"
                      disabled={busyId !== null}
                      onClick={() => handleSetDefault(addr)}
                      data-slot="account-set-default-btn"
                    >
                      Set as default
                    </Button>
                  ) : null}
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    disabled={busyId !== null}
                    onClick={() => setDeleteTarget(addr)}
                    aria-label={`Delete address for ${addr.recipientName ?? "recipient"}`}
                    data-slot="account-delete-address-btn"
                  >
                    <Trash2 className="h-4 w-4 text-danger" aria-hidden="true" />
                    <span>Delete</span>
                  </Button>
                </div>
              </li>
            );
          })}
        </ul>
      )}

      <Dialog
        open={deleteTarget !== null}
        onClose={() => {
          if (!busyId) {
            setDeleteTarget(null);
          }
        }}
        title="Delete delivery address?"
        description="This removes the saved address from your account. Existing placed orders keep their historical shipping snapshot."
      >
        {deleteTarget ? (
          <div className="space-y-4">
            <div className="rounded-[6px] border border-border bg-surface-subtle p-3 text-sm text-ink-muted">
              <p className="font-medium text-ink">{deleteTarget.recipientName}</p>
              <p>{deleteTarget.line1}</p>
              <p>
                {deleteTarget.city}, {deleteTarget.stateCode} {deleteTarget.postalCode}
              </p>
            </div>
            <div className="flex flex-wrap justify-end gap-2">
              <Button
                type="button"
                variant="outline"
                disabled={busyId !== null}
                onClick={() => setDeleteTarget(null)}
              >
                Cancel
              </Button>
              <Button
                type="button"
                variant="destructive"
                loading={busyId === deleteTarget.id}
                loadingText="Deleting"
                onClick={confirmDelete}
                data-slot="account-confirm-delete-btn"
              >
                Confirm delete
              </Button>
            </div>
          </div>
        ) : null}
      </Dialog>
    </div>
  );
}
