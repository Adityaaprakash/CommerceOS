/**
 * Strictly in-memory CSRF synchronizer token store.
 * Tokens are never written to localStorage, sessionStorage, or JavaScript-readable cookies.
 */
export interface CsrfManager {
  getToken(): string | null;
  setToken(token: string | null): void;
  reset(): void;
  ensureToken(fetcher: () => Promise<string | null>): Promise<string>;
}

export function createCsrfManager(): CsrfManager {
  let token: string | null = null;
  let inFlight: Promise<string> | null = null;
  let generation = 0;

  return {
    getToken: () => token,
    setToken: (next) => {
      token = next && next.trim().length > 0 ? next.trim() : null;
    },
    reset: () => {
      generation += 1;
      token = null;
      inFlight = null;
    },
    async ensureToken(fetcher) {
      if (token) {
        return token;
      }
      if (inFlight) {
        return inFlight;
      }
      const capturedGeneration = generation;
      const promise = (async () => {
        try {
          const fetched = await fetcher();
          const cleaned = fetched?.trim() ?? "";
          if (!cleaned) {
            throw new Error("Server did not return a CSRF token.");
          }
          if (capturedGeneration === generation) {
            token = cleaned;
          }
          return cleaned;
        } finally {
          if (capturedGeneration === generation) {
            inFlight = null;
          }
        }
      })();
      inFlight = promise;
      return promise;
    },
  };
}
