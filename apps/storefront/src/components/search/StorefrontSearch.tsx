"use client";

import { useCallback, useEffect, useId, useMemo, useRef, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { Loader2, Search, X } from "lucide-react";
import { Button, Input } from "@commerceos/ui";
import {
  type BrowserStorefrontClient,
  createBrowserStorefrontClient,
} from "../../lib/api/browser-client";
import { StorefrontApiError } from "../../lib/api/errors";
import {
  DEFAULT_SUGGESTION_LIMIT,
  MAX_SEARCH_QUERY_LENGTH,
  MAX_SUGGESTION_QUERY_LENGTH,
  MIN_SUGGESTION_QUERY_LENGTH,
  SEARCH_DEBOUNCE_MS,
  type StorefrontSearchSuggestionModel,
  adaptSearchSuggestions,
  buildGlobalSearchHref,
  normalizeSuggestionQuery,
  sanitizeSearchInputText,
  validateSearchSubmission,
} from "../../lib/storefront/search";
import { SearchSuggestionItem } from "./SearchSuggestionItem";

type SearchUiStatus =
  | "idle"
  | "too-short"
  | "loading"
  | "results"
  | "empty"
  | "rate-limited"
  | "error"
  | "invalid";

export interface StorefrontSearchProps {
  readonly brandName: string;
  readonly client?: BrowserStorefrontClient;
  readonly debounceMs?: number;
}

export function StorefrontSearch({
  brandName,
  client,
  debounceMs = SEARCH_DEBOUNCE_MS,
}: StorefrontSearchProps) {
  const router = useRouter();
  const searchParams = useSearchParams();
  const browserClient = useMemo(() => client ?? createBrowserStorefrontClient(), [client]);

  const [open, setOpen] = useState(false);
  const [inputValue, setInputValue] = useState("");
  const [status, setStatus] = useState<SearchUiStatus>("idle");
  const [suggestions, setSuggestions] = useState<readonly StorefrontSearchSuggestionModel[]>([]);
  const [activeIndex, setActiveIndex] = useState(-1);
  const [retryAfterSeconds, setRetryAfterSeconds] = useState<number | null>(null);
  const [validationMessage, setValidationMessage] = useState<string | null>(null);

  const wrapperRef = useRef<HTMLDivElement | null>(null);
  const panelRef = useRef<HTMLDivElement | null>(null);
  const previousFocusRef = useRef<HTMLElement | null>(null);
  const isComposingRef = useRef(false);
  const debounceTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const abortControllerRef = useRef<AbortController | null>(null);
  const requestSeqRef = useRef(0);
  const rateLimitedUntilRef = useRef(0);
  const lastFetchedQueryRef = useRef<string | null>(null);

  const dialogId = useId();
  const inputId = useId();
  const listboxId = useId();
  const statusId = useId();

  const cancelPendingSearch = useCallback(() => {
    if (debounceTimerRef.current !== null) {
      clearTimeout(debounceTimerRef.current);
      debounceTimerRef.current = null;
    }
    if (abortControllerRef.current) {
      abortControllerRef.current.abort();
      abortControllerRef.current = null;
    }
    // Bump sequence so late-arriving responses from previous calls cannot apply.
    requestSeqRef.current += 1;
  }, []);

  const closeDialog = useCallback(() => {
    cancelPendingSearch();
    isComposingRef.current = false;
    setOpen(false);
    setActiveIndex(-1);
  }, [cancelPendingSearch]);

  const scheduleSuggestionFetch = useCallback(
    (rawText: string) => {
      cancelPendingSearch();
      setActiveIndex(-1);

      const cleaned = sanitizeSearchInputText(rawText);
      const trimmed = cleaned.trim();

      if (trimmed.length === 0) {
        lastFetchedQueryRef.current = null;
        setSuggestions([]);
        setValidationMessage(null);
        setStatus("idle");
        return;
      }

      if (trimmed.length > MAX_SEARCH_QUERY_LENGTH) {
        setSuggestions([]);
        setValidationMessage(`Search query must not exceed ${MAX_SEARCH_QUERY_LENGTH} characters.`);
        setStatus("invalid");
        return;
      }

      setValidationMessage(null);

      if (trimmed.length > MAX_SUGGESTION_QUERY_LENGTH) {
        setSuggestions([]);
        setStatus("idle");
        return;
      }

      const suggestQuery = normalizeSuggestionQuery(trimmed);
      if (!suggestQuery) {
        lastFetchedQueryRef.current = null;
        setSuggestions([]);
        setStatus("too-short");
        return;
      }

      const now = Date.now();
      if (rateLimitedUntilRef.current > now) {
        const remaining = Math.max(1, Math.ceil((rateLimitedUntilRef.current - now) / 1000));
        setRetryAfterSeconds(remaining);
        setStatus("rate-limited");
        return;
      }

      if (lastFetchedQueryRef.current === suggestQuery && suggestions.length > 0) {
        setStatus("results");
        return;
      }

      const seq = requestSeqRef.current;
      setStatus("loading");

      debounceTimerRef.current = setTimeout(async () => {
        debounceTimerRef.current = null;
        const controller = new AbortController();
        abortControllerRef.current = controller;

        try {
          const dtos = await browserClient.suggestPublicProducts({
            q: suggestQuery,
            limit: DEFAULT_SUGGESTION_LIMIT,
            signal: controller.signal,
          });

          if (seq !== requestSeqRef.current || controller.signal.aborted) {
            return;
          }

          abortControllerRef.current = null;
          lastFetchedQueryRef.current = suggestQuery;
          const nextItems = adaptSearchSuggestions(dtos, DEFAULT_SUGGESTION_LIMIT);
          setSuggestions(nextItems);
          setActiveIndex(-1);
          setStatus(nextItems.length > 0 ? "results" : "empty");
        } catch (error) {
          if (seq !== requestSeqRef.current || controller.signal.aborted) {
            return;
          }

          abortControllerRef.current = null;

          if (error instanceof StorefrontApiError) {
            if (error.code === "ABORTED") {
              return;
            }
            if (
              error.status === 429 ||
              error.category === "RATE_LIMITED" ||
              error.code === "RATE_LIMITED"
            ) {
              const waitSeconds = Math.min(Math.max(error.retryAfterSeconds ?? 10, 1), 120);
              rateLimitedUntilRef.current = Date.now() + waitSeconds * 1000;
              setRetryAfterSeconds(waitSeconds);
              setSuggestions([]);
              setStatus("rate-limited");
              return;
            }
            if (error.status === 400 || error.status === 422) {
              setSuggestions([]);
              setValidationMessage(error.detail);
              setStatus("invalid");
              return;
            }
          }

          setSuggestions([]);
          setStatus("error");
        }
      }, debounceMs);
    },
    [browserClient, cancelPendingSearch, debounceMs, suggestions.length],
  );

  const focusSearchInput = useCallback(() => {
    const el = document.getElementById(inputId);
    if (el instanceof HTMLElement) {
      el.focus();
    }
  }, [inputId]);

  const openDialog = useCallback(() => {
    const triggerEl =
      wrapperRef.current?.querySelector<HTMLElement>('[data-slot="search-trigger"]') ?? null;
    const active = document.activeElement;
    previousFocusRef.current =
      active instanceof HTMLElement &&
      active !== document.body &&
      active !== document.documentElement
        ? active
        : triggerEl;

    const currentUrlQuery = sanitizeSearchInputText(searchParams.get("q") ?? "").trim();

    setInputValue(currentUrlQuery);
    setOpen(true);

    if (currentUrlQuery.length > 0) {
      scheduleSuggestionFetch(currentUrlQuery);
    } else {
      lastFetchedQueryRef.current = null;
      setSuggestions([]);
      setValidationMessage(null);
      setStatus("idle");
    }
  }, [scheduleSuggestionFetch, searchParams]);

  useEffect(() => {
    if (!open) {
      return;
    }

    const wrapperEl = wrapperRef.current;
    const previousOverflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";

    const rafId = requestAnimationFrame(() => {
      focusSearchInput();
    });

    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        closeDialog();
        return;
      }

      if (event.key === "Tab" && panelRef.current) {
        const focusable = Array.from(
          panelRef.current.querySelectorAll<HTMLElement>(
            'a[href], button:not([disabled]), input:not([disabled]), [tabindex]:not([tabindex="-1"])',
          ),
        );
        if (focusable.length === 0) {
          return;
        }
        const first = focusable[0]!;
        const last = focusable[focusable.length - 1]!;
        if (event.shiftKey && document.activeElement === first) {
          event.preventDefault();
          last.focus();
        } else if (!event.shiftKey && document.activeElement === last) {
          event.preventDefault();
          first.focus();
        }
      }
    };

    document.addEventListener("keydown", handleKeyDown);
    return () => {
      cancelAnimationFrame(rafId);
      document.body.style.overflow = previousOverflow;
      document.removeEventListener("keydown", handleKeyDown);
      if (previousFocusRef.current?.isConnected) {
        previousFocusRef.current.focus();
      } else {
        wrapperEl?.querySelector<HTMLElement>('[data-slot="search-trigger"]')?.focus();
      }
    };
  }, [open, closeDialog, focusSearchInput]);

  useEffect(() => {
    return () => {
      cancelPendingSearch();
    };
  }, [cancelPendingSearch]);

  const navigateToDestination = useCallback(
    (href: string) => {
      closeDialog();
      router.push(href);
    },
    [closeDialog, router],
  );

  const handleSubmit = (event?: React.FormEvent<HTMLFormElement>) => {
    if (event) {
      event.preventDefault();
    }
    if (isComposingRef.current) {
      return;
    }

    if (activeIndex >= 0 && suggestions[activeIndex]) {
      navigateToDestination(suggestions[activeIndex].targetHref);
      return;
    }

    const validation = validateSearchSubmission(inputValue);
    if (validation.kind === "empty") {
      if (searchParams.get("q")) {
        navigateToDestination("/products");
      } else {
        setStatus("too-short");
        focusSearchInput();
      }
      return;
    }

    if (validation.kind === "invalid") {
      setValidationMessage(validation.message);
      setStatus("invalid");
      return;
    }

    navigateToDestination(buildGlobalSearchHref(validation.query));
  };

  const handleInputChange = (nextValue: string) => {
    const cleaned = sanitizeSearchInputText(nextValue);
    setInputValue(cleaned);
    if (!isComposingRef.current) {
      scheduleSuggestionFetch(cleaned);
    }
  };

  const handleInputKeyDown = (event: React.KeyboardEvent<HTMLInputElement>) => {
    if (isComposingRef.current) {
      return;
    }

    if (event.key === "ArrowDown") {
      if (suggestions.length > 0) {
        event.preventDefault();
        setActiveIndex((prev) => (prev + 1) % suggestions.length);
      }
    } else if (event.key === "ArrowUp") {
      if (suggestions.length > 0) {
        event.preventDefault();
        setActiveIndex((prev) => (prev <= 0 ? suggestions.length - 1 : prev - 1));
      }
    } else if (event.key === "Enter") {
      event.preventDefault();
      handleSubmit();
    }
  };

  const trimmedQuery = sanitizeSearchInputText(inputValue).trim();
  const activeOptionId =
    activeIndex >= 0 && suggestions[activeIndex] ? `${listboxId}-opt-${activeIndex}` : undefined;
  const showListbox = status === "results" && suggestions.length > 0;

  let liveAnnouncement = "";
  if (status === "loading") {
    liveAnnouncement = "Searching catalog suggestions.";
  } else if (showListbox) {
    liveAnnouncement = `${suggestions.length} product suggestion${suggestions.length === 1 ? "" : "s"} available.`;
  } else if (status === "empty") {
    liveAnnouncement = `No suggestions found for ${trimmedQuery}. Press Enter to view search results.`;
  } else if (status === "rate-limited") {
    liveAnnouncement = `Suggestions temporarily paused. Retry in ${retryAfterSeconds ?? 10} seconds or press Enter to search.`;
  } else if (status === "error") {
    liveAnnouncement = "Suggestions temporarily unavailable. Press Enter to run a full search.";
  } else if (status === "invalid" && validationMessage) {
    liveAnnouncement = validationMessage;
  }

  return (
    <div ref={wrapperRef} data-slot="storefront-search">
      <Button
        type="button"
        variant="ghost"
        size="md"
        aria-label="Open catalog search"
        aria-haspopup="dialog"
        aria-expanded={open}
        aria-controls={open ? dialogId : undefined}
        onClick={openDialog}
        data-slot="search-trigger"
        className="gap-2 px-2.5 sm:px-3"
      >
        <Search className="h-4 w-4 shrink-0" aria-hidden="true" />
        <span className="hidden text-sm font-medium sm:inline">Search</span>
      </Button>

      {open ? (
        <div
          data-slot="search-dialog-backdrop"
          className="fixed inset-0 z-40 flex items-start justify-center bg-black/45 px-3 pt-3 sm:px-6 sm:pt-16"
          onMouseDown={(event) => {
            if (event.target === event.currentTarget) {
              closeDialog();
            }
          }}
        >
          <div
            ref={panelRef}
            id={dialogId}
            role="dialog"
            aria-modal="true"
            aria-label={`Search ${brandName}`}
            tabIndex={-1}
            data-slot="search-dialog"
            className="flex max-h-[85dvh] w-full max-w-xl flex-col overflow-hidden rounded-[8px] border border-border bg-surface shadow-xl focus:outline-none"
          >
            <form
              onSubmit={handleSubmit}
              className="flex items-center gap-2 border-b border-border px-3 py-3 sm:px-4"
              role="search"
            >
              <Search className="h-4 w-4 shrink-0 text-ink-muted" aria-hidden="true" />
              <label htmlFor={inputId} className="sr-only">
                Search products
              </label>
              <Input
                id={inputId}
                type="text"
                role="combobox"
                aria-autocomplete="list"
                aria-expanded={showListbox}
                aria-controls={showListbox ? listboxId : undefined}
                aria-activedescendant={activeOptionId}
                aria-describedby={statusId}
                placeholder={`Search ${brandName}…`}
                value={inputValue}
                maxLength={MAX_SEARCH_QUERY_LENGTH + 20}
                autoComplete="off"
                enterKeyHint="search"
                onChange={(event) => handleInputChange(event.target.value)}
                onKeyDown={handleInputKeyDown}
                onCompositionStart={() => {
                  isComposingRef.current = true;
                  cancelPendingSearch();
                }}
                onCompositionEnd={(event) => {
                  isComposingRef.current = false;
                  scheduleSuggestionFetch(event.currentTarget.value);
                }}
                className="border-0 px-1 py-1 focus-visible:outline-none"
              />

              {inputValue.length > 0 ? (
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  aria-label="Clear search query"
                  onClick={() => {
                    cancelPendingSearch();
                    lastFetchedQueryRef.current = null;
                    setInputValue("");
                    setSuggestions([]);
                    setActiveIndex(-1);
                    setValidationMessage(null);
                    setStatus("idle");
                    focusSearchInput();
                  }}
                  className="shrink-0 px-2 text-xs text-ink-muted hover:text-ink"
                >
                  Clear
                </Button>
              ) : null}

              <Button type="submit" variant="primary" size="sm" className="shrink-0">
                Search
              </Button>

              <Button
                type="button"
                variant="ghost"
                size="icon"
                aria-label="Close search"
                onClick={closeDialog}
              >
                <X className="h-4 w-4" aria-hidden="true" />
              </Button>
            </form>

            <div className="min-h-0 flex-1 overflow-y-auto px-3 py-3 sm:px-4">
              <div id={statusId} role="status" aria-live="polite" className="sr-only">
                {liveAnnouncement}
              </div>

              {status === "invalid" && validationMessage ? (
                <p className="py-3 text-sm font-medium text-danger" role="alert">
                  {validationMessage}
                </p>
              ) : null}

              {status === "loading" ? (
                <div className="flex items-center gap-2.5 py-4 text-sm text-ink-muted">
                  <Loader2 className="h-4 w-4 motion-safe:animate-spin" aria-hidden="true" />
                  <span>Searching published items…</span>
                </div>
              ) : null}

              {showListbox ? (
                <div className="space-y-2">
                  <ul
                    id={listboxId}
                    role="listbox"
                    aria-label="Suggested products"
                    className="space-y-1 p-0"
                  >
                    {suggestions.map((suggestion, idx) => (
                      <SearchSuggestionItem
                        key={suggestion.productId}
                        id={`${listboxId}-opt-${idx}`}
                        suggestion={suggestion}
                        isActive={idx === activeIndex}
                        onHover={() => setActiveIndex(idx)}
                        onSelect={(selected) => navigateToDestination(selected.targetHref)}
                      />
                    ))}
                  </ul>

                  {trimmedQuery.length > 0 ? (
                    <div className="border-t border-border pt-2">
                      <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        className="w-full justify-start text-ink"
                        onClick={() => handleSubmit()}
                      >
                        View all search results for &ldquo;{trimmedQuery}&rdquo;
                      </Button>
                    </div>
                  ) : null}
                </div>
              ) : null}

              {status === "empty" ? (
                <p className="py-3 text-sm text-ink-muted">
                  No direct product suggestions for &ldquo;{trimmedQuery}&rdquo;. Press{" "}
                  <span className="font-medium text-ink">Enter</span> to browse catalog search
                  results.
                </p>
              ) : null}

              {status === "rate-limited" ? (
                <p className="py-3 text-sm text-ink-muted">
                  Suggestions are temporarily paused (retry in {retryAfterSeconds ?? 10}
                  s). Press <span className="font-medium text-ink">Enter</span> to submit a full
                  catalog search.
                </p>
              ) : null}

              {status === "error" ? (
                <p className="py-3 text-sm text-ink-muted">
                  Suggestions are temporarily unavailable. Press{" "}
                  <span className="font-medium text-ink">Enter</span> to search the full catalog.
                </p>
              ) : null}

              {status === "too-short" || status === "idle" ? (
                <p className="py-2 text-xs text-ink-muted">
                  Type at least {MIN_SUGGESTION_QUERY_LENGTH} characters for instant suggestions, or
                  press Enter to search published items.
                </p>
              ) : null}
            </div>
          </div>
        </div>
      ) : null}
    </div>
  );
}
