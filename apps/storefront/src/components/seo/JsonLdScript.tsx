import * as React from "react";
import { serializeSafeJsonLd } from "../../lib/seo/structured-data";

export interface JsonLdScriptProps {
  readonly data: Readonly<Record<string, unknown>> | null | undefined;
  readonly nonce?: string;
}

/**
 * Renders a CSP-nonced `<script type="application/ld+json">` block using React 19's raw-text
 * script child rendering and RFC 8259 Unicode-escaped `<`/`>`/`&` serialization.
 * Never invokes `dangerouslySetInnerHTML` and never requires `'unsafe-inline'` in `script-src`.
 */
export function JsonLdScript({ data, nonce }: JsonLdScriptProps): React.JSX.Element | null {
  if (!data) {
    return null;
  }
  const serialized = serializeSafeJsonLd(data);
  return (
    <script
      type="application/ld+json"
      nonce={nonce && nonce.trim().length > 0 ? nonce.trim() : undefined}
    >
      {serialized}
    </script>
  );
}
