import * as React from "react";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { CustomerAddressResponse, CustomerProfileResponse } from "@commerceos/api-client";
import type { BrowserAccountClient } from "../lib/account/account-client";
import { StorefrontApiError } from "../lib/api/errors";
import { ShopperSessionProvider } from "../components/auth/ShopperSessionProvider";
import { AccountAddressForm } from "../components/account/AccountAddressForm";
import { AddressBookView } from "../components/account/AddressBookView";
import { ProfileForm } from "../components/account/ProfileForm";

const pushMock = vi.fn();
const refreshMock = vi.fn();

vi.mock("next/navigation", () => ({
  useRouter: () => ({ push: pushMock, refresh: refreshMock }),
}));

const BASE_PROFILE: CustomerProfileResponse = {
  id: "11111111-1111-4111-8111-111111111111",
  normalizedEmail: "meera@kitroom.example",
  displayName: "Meera Nair",
  phone: "9876543210",
  marketingConsent: false,
  emailVerified: true,
  status: "ACTIVE",
  version: 2,
  createdAt: "2026-12-01T00:00:00Z",
  updatedAt: "2026-12-02T00:00:00Z",
};

const ADDR_1: CustomerAddressResponse = {
  id: "22222222-2222-4222-8222-222222222222",
  recipientName: "Meera Nair",
  phone: "9876543210",
  line1: "42 MG Road",
  line2: "Apt 4B",
  city: "Bengaluru",
  stateCode: "KA",
  postalCode: "560001",
  country: "IN",
  defaultFlag: true,
  version: 1,
};

const ADDR_2: CustomerAddressResponse = {
  id: "33333333-3333-4333-8333-333333333333",
  recipientName: "Meera Office",
  phone: "9876543211",
  line1: "100 Feet Road",
  city: "Bengaluru",
  stateCode: "KA",
  postalCode: "560038",
  country: "IN",
  defaultFlag: false,
  version: 3,
};

function makeAccountClient(overrides: Partial<BrowserAccountClient> = {}): BrowserAccountClient {
  return {
    basePath: "/api",
    getCsrfToken: vi.fn(async () => ({
      csrfToken: "csrf-acct-1",
      headerName: "X-CSRF-Token",
      audience: "SHOPPER" as const,
    })),
    getProfile: vi.fn(async () => BASE_PROFILE),
    updateProfile: vi.fn(async (payload) => ({
      ...BASE_PROFILE,
      displayName: payload.displayName ?? BASE_PROFILE.displayName,
      phone: payload.clearPhone ? undefined : (payload.phone ?? BASE_PROFILE.phone),
      marketingConsent: payload.marketingConsent ?? BASE_PROFILE.marketingConsent,
      version: 3,
    })),
    listAddresses: vi.fn(async () => ({ items: [ADDR_1, ADDR_2] })),
    getAddress: vi.fn(async () => ADDR_1),
    createAddress: vi.fn(async () => ADDR_2),
    updateAddress: vi.fn(async () => ({ ...ADDR_1, version: 2 })),
    deleteAddress: vi.fn(async () => undefined),
    ...overrides,
  };
}

describe("Phase 8F.3 profile & address book flows", () => {
  beforeEach(() => {
    pushMock.mockReset();
    refreshMock.mockReset();
  });

  it("saves profile edits with If-Match version, sends clearPhone when emptied, and handles 412 conflicts", async () => {
    const updateProfile = vi
      .fn<BrowserAccountClient["updateProfile"]>()
      .mockRejectedValueOnce(
        new StorefrontApiError({
          status: 412,
          code: "PRECONDITION_FAILED",
          title: "Conflict",
          detail: "Stale version",
          violations: [],
          retryable: false,
        }),
      )
      .mockResolvedValueOnce({
        ...BASE_PROFILE,
        displayName: "Meera K. Nair",
        phone: undefined,
        marketingConsent: true,
        version: 4,
      });
    const getProfile = vi.fn(async () => ({ ...BASE_PROFILE, version: 3 }));
    const client = makeAccountClient({ updateProfile, getProfile });

    render(
      <ShopperSessionProvider
        initialSession={{
          status: "AUTHENTICATED",
          shopper: {
            displayName: "Meera Nair",
            emailMasked: "m***@k.example",
            emailVerified: true,
          },
        }}
      >
        <ProfileForm initialProfile={BASE_PROFILE} clientFactory={() => client} />
      </ShopperSessionProvider>,
    );

    const emailInput = screen.getByLabelText(/sign-in email address/i);
    expect(emailInput).toBeDisabled();
    expect(screen.getByRole("link", { name: /request a password reset link/i })).toHaveAttribute(
      "href",
      "/auth/forgot-password",
    );

    fireEvent.change(screen.getByLabelText(/display name/i), {
      target: { value: "Meera K. Nair" },
    });
    fireEvent.change(screen.getByLabelText(/mobile number/i), { target: { value: "" } });
    fireEvent.click(screen.getByRole("checkbox", { name: /receive product updates/i }));
    fireEvent.click(screen.getByRole("button", { name: /save changes/i }));

    expect(await screen.findByText(/profile updated elsewhere/i)).toBeVisible();
    expect(updateProfile).toHaveBeenNthCalledWith(
      1,
      { displayName: "Meera K. Nair", clearPhone: true, marketingConsent: true },
      2,
      "csrf-acct-1",
    );

    fireEvent.click(screen.getByRole("button", { name: /reload latest/i }));
    await waitFor(() => expect(getProfile).toHaveBeenCalledTimes(1));

    fireEvent.change(screen.getByLabelText(/display name/i), {
      target: { value: "Meera K. Nair" },
    });
    fireEvent.change(screen.getByLabelText(/mobile number/i), { target: { value: "" } });
    fireEvent.click(screen.getByRole("checkbox", { name: /receive product updates/i }));
    fireEvent.click(screen.getByRole("button", { name: /save changes/i }));

    expect(await screen.findByText(/profile saved/i)).toBeVisible();
    expect(updateProfile).toHaveBeenNthCalledWith(
      2,
      { displayName: "Meera K. Nair", clearPhone: true, marketingConsent: true },
      3,
      "csrf-acct-1",
    );
  });

  it("supports set-as-default and accessible delete confirmation dialog on AddressBookView", async () => {
    const updateAddress = vi.fn(async () => ({ ...ADDR_2, defaultFlag: true, version: 4 }));
    const deleteAddress = vi.fn(async () => undefined);
    const listAddresses = vi
      .fn<BrowserAccountClient["listAddresses"]>()
      .mockResolvedValueOnce({
        items: [
          { ...ADDR_1, defaultFlag: false },
          { ...ADDR_2, defaultFlag: true, version: 4 },
        ],
      })
      .mockResolvedValueOnce({ items: [{ ...ADDR_2, defaultFlag: true, version: 4 }] });

    const client = makeAccountClient({ updateAddress, deleteAddress, listAddresses });

    render(
      <ShopperSessionProvider
        initialSession={{
          status: "AUTHENTICATED",
          shopper: { displayName: "Meera", emailMasked: null, emailVerified: true },
        }}
      >
        <AddressBookView
          initialAddresses={[ADDR_1, ADDR_2]}
          fromCheckout
          clientFactory={() => client}
        />
      </ShopperSessionProvider>,
    );

    expect(screen.getByRole("link", { name: /return to checkout/i })).toHaveAttribute(
      "href",
      "/checkout",
    );
    fireEvent.click(screen.getByRole("button", { name: /set as default/i }));
    expect(await screen.findByText(/default address updated/i)).toBeVisible();
    expect(updateAddress).toHaveBeenCalledWith(ADDR_2.id, { defaultFlag: true }, 3, "csrf-acct-1");

    fireEvent.click(screen.getByRole("button", { name: /delete address for meera nair/i }));
    expect(screen.getByRole("dialog")).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: /confirm delete/i }));

    expect(await screen.findByText(/address removed/i)).toBeVisible();
    expect(deleteAddress).toHaveBeenCalledWith(ADDR_1.id, "csrf-acct-1");
  });

  it("validates address fields and sends clearLine2=true when optional line 2 is emptied during edit", async () => {
    const updateAddress = vi.fn(async () => ({ ...ADDR_1, line2: undefined, version: 2 }));
    const client = makeAccountClient({ updateAddress });

    render(
      <ShopperSessionProvider
        initialSession={{
          status: "AUTHENTICATED",
          shopper: { displayName: "Meera", emailMasked: null, emailVerified: true },
        }}
      >
        <AccountAddressForm mode="edit" initialAddress={ADDR_1} clientFactory={() => client} />
      </ShopperSessionProvider>,
    );

    fireEvent.change(screen.getByLabelText(/6-digit pin code/i), { target: { value: "012" } });
    fireEvent.click(screen.getByRole("button", { name: /save address/i }));
    expect(await screen.findByText(/valid 6-digit indian pin code/i)).toBeVisible();
    expect(updateAddress).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText(/6-digit pin code/i), { target: { value: "560001" } });
    fireEvent.change(screen.getByLabelText(/address line 2/i), { target: { value: "" } });
    fireEvent.click(screen.getByRole("button", { name: /save address/i }));

    await waitFor(() => expect(updateAddress).toHaveBeenCalledTimes(1));
    expect(updateAddress).toHaveBeenCalledWith(
      ADDR_1.id,
      expect.objectContaining({ clearLine2: true, postalCode: "560001" }),
      1,
      "csrf-acct-1",
    );
    expect(pushMock).toHaveBeenCalledWith("/account/addresses");
  });
});
