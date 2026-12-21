export const RAZORPAY_CHECKOUT_SDK_URL = "https://checkout.razorpay.com/v1/checkout.js";

export interface RazorpaySuccessPayload {
  readonly razorpay_payment_id: string;
  readonly razorpay_order_id: string;
  readonly razorpay_signature: string;
}

export interface RazorpayFailureEvent {
  readonly error?: {
    readonly code?: string;
    readonly description?: string;
    readonly source?: string;
    readonly step?: string;
    readonly reason?: string;
  };
}

export interface RazorpayCheckoutOptions {
  readonly key: string;
  readonly amount: number;
  readonly currency: string;
  readonly order_id: string;
  readonly name: string;
  readonly description?: string;
  readonly prefill?: {
    readonly name?: string;
    readonly email?: string;
    readonly contact?: string;
  };
  readonly callback_url?: string;
  readonly redirect?: boolean;
  readonly retry?: {
    readonly enabled?: boolean;
  };
  readonly modal?: {
    readonly ondismiss?: () => void;
    readonly escape?: boolean;
    readonly backdropclose?: boolean;
  };
  readonly handler: (response: RazorpaySuccessPayload) => void;
}

export interface RazorpayInstance {
  open(): void;
  close?(): void;
  on?(event: "payment.failed", listener: (payload: RazorpayFailureEvent) => void): void;
}

export type RazorpayConstructor = new (options: RazorpayCheckoutOptions) => RazorpayInstance;

declare global {
  interface Window {
    Razorpay?: RazorpayConstructor;
  }
}

export interface LoadRazorpaySdkOptions {
  readonly cspNonce?: string | null;
  readonly timeoutMs?: number;
  readonly scriptUrl?: string;
}

let inFlightSdkPromise: Promise<RazorpayConstructor> | null = null;

function resolveDocumentNonce(explicitNonce?: string | null): string | undefined {
  if (explicitNonce && explicitNonce.trim().length > 0) {
    return explicitNonce.trim();
  }
  if (typeof document === "undefined") {
    return undefined;
  }
  const styleWithNonce = document.querySelector("style[nonce]") as HTMLStyleElement | null;
  if (styleWithNonce?.nonce) {
    return styleWithNonce.nonce;
  }
  return undefined;
}

/**
 * Lazily loads the official Razorpay Checkout script ONLY on checkout payment interaction,
 * deduplicating concurrent/repeated loads and attaching the page CSP nonce.
 */
export function loadRazorpayCheckoutSdk(
  options: LoadRazorpaySdkOptions = {},
): Promise<RazorpayConstructor> {
  if (typeof window === "undefined" || typeof document === "undefined") {
    return Promise.reject(new Error("Razorpay Checkout requires a browser environment."));
  }

  if (typeof window.Razorpay === "function") {
    return Promise.resolve(window.Razorpay);
  }

  if (inFlightSdkPromise) {
    return inFlightSdkPromise;
  }

  const targetUrl = options.scriptUrl ?? RAZORPAY_CHECKOUT_SDK_URL;
  const timeoutMs = Math.min(Math.max(options.timeoutMs ?? 12_000, 500), 30_000);
  const nonce = resolveDocumentNonce(options.cspNonce);

  const loadPromise = new Promise<RazorpayConstructor>((resolve, reject) => {
    const existingScript = document.querySelector<HTMLScriptElement>(
      `script[data-cos-razorpay-sdk="true"]`,
    );

    const handleReady = () => {
      if (typeof window.Razorpay === "function") {
        resolve(window.Razorpay);
      } else {
        inFlightSdkPromise = null;
        reject(new Error("Razorpay Checkout SDK loaded without constructor."));
      }
    };

    const handleError = () => {
      inFlightSdkPromise = null;
      existingScript?.remove();
      reject(new Error("Unable to load Razorpay Checkout SDK. Check network or CSP settings."));
    };

    if (existingScript) {
      if (typeof window.Razorpay === "function") {
        resolve(window.Razorpay);
        return;
      }
      const timer = setTimeout(() => {
        inFlightSdkPromise = null;
        reject(new Error("Timed out loading Razorpay Checkout SDK."));
      }, timeoutMs);
      existingScript.addEventListener(
        "load",
        () => {
          clearTimeout(timer);
          handleReady();
        },
        { once: true },
      );
      existingScript.addEventListener(
        "error",
        () => {
          clearTimeout(timer);
          handleError();
        },
        { once: true },
      );
      return;
    }

    const script = document.createElement("script");
    script.src = targetUrl;
    script.async = true;
    script.defer = true;
    script.setAttribute("data-cos-razorpay-sdk", "true");
    if (nonce) {
      script.setAttribute("nonce", nonce);
    }

    const timer = setTimeout(() => {
      inFlightSdkPromise = null;
      script.remove();
      reject(new Error("Timed out loading Razorpay Checkout SDK."));
    }, timeoutMs);

    script.addEventListener(
      "load",
      () => {
        clearTimeout(timer);
        handleReady();
      },
      { once: true },
    );
    script.addEventListener(
      "error",
      () => {
        clearTimeout(timer);
        script.remove();
        inFlightSdkPromise = null;
        reject(new Error("Unable to load Razorpay Checkout SDK. Check network or CSP settings."));
      },
      { once: true },
    );

    document.head.appendChild(script);
  });

  inFlightSdkPromise = loadPromise;
  return loadPromise;
}

export function resetRazorpaySdkLoaderForTests(): void {
  inFlightSdkPromise = null;
}
