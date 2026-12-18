export interface SsrShopperIdentity {
  readonly displayName: string;
  readonly emailMasked: string | null;
  readonly emailVerified: boolean;
}

export type SsrShopperSession =
  | { readonly status: "ANONYMOUS" }
  | { readonly status: "AUTHENTICATED"; readonly shopper: SsrShopperIdentity }
  | { readonly status: "SESSION_EXPIRED" }
  | { readonly status: "AUTH_UNAVAILABLE" };
