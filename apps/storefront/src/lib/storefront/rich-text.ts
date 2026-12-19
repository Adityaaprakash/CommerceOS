import { parseFragment, type DefaultTreeAdapterTypes } from "parse5";
import { sanitizeStorefrontHref } from "../navigation/storefront-navigation";
import { extractSafeBffMediaPath } from "./media";

export type SafeLinkKind = "internal" | "external" | "mailto" | "tel";

export type RichTextInlineNode =
  | { readonly type: "text"; readonly value: string }
  | { readonly type: "strong"; readonly children: readonly RichTextInlineNode[] }
  | { readonly type: "em"; readonly children: readonly RichTextInlineNode[] }
  | { readonly type: "code"; readonly value: string }
  | { readonly type: "br" }
  | {
      readonly type: "link";
      readonly href: string;
      readonly kind: SafeLinkKind;
      readonly external: boolean;
      readonly children: readonly RichTextInlineNode[];
    };

export type RichTextBlockNode =
  | {
      readonly type: "heading";
      readonly level: 2 | 3 | 4;
      readonly children: readonly RichTextInlineNode[];
    }
  | { readonly type: "paragraph"; readonly children: readonly RichTextInlineNode[] }
  | {
      readonly type: "list";
      readonly ordered: boolean;
      readonly items: readonly (readonly RichTextBlockNode[])[];
    }
  | { readonly type: "blockquote"; readonly children: readonly RichTextBlockNode[] }
  | { readonly type: "pre"; readonly value: string }
  | { readonly type: "hr" }
  | {
      readonly type: "table";
      readonly caption: string | null;
      readonly headers: readonly (readonly RichTextInlineNode[])[];
      readonly rows: readonly (readonly (readonly RichTextInlineNode[])[])[];
    }
  | {
      readonly type: "image";
      readonly src: string;
      readonly alt: string;
    };

export interface RichTextDocument {
  readonly blocks: readonly RichTextBlockNode[];
  readonly truncated: boolean;
}

const MAX_RICH_TEXT_CHARS = 50_000;
const MAX_AST_DEPTH = 24;
const MAX_AST_NODES = 2_000;
const MAX_TEXT_NODE_LEN = 8_000;
const MAX_LIST_ITEMS = 100;
const MAX_TABLE_ROWS = 100;
const MAX_TABLE_COLS = 16;

// Foreign / executable / interactive containers whose entire subtree must be dropped.
const SKIP_SUBTREE_TAGS = new Set([
  "script",
  "style",
  "svg",
  "math",
  "iframe",
  "frame",
  "frameset",
  "object",
  "embed",
  "applet",
  "template",
  "noscript",
  "noembed",
  "xmp",
  "textarea",
  "title",
  "audio",
  "video",
  "source",
  "track",
  "canvas",
  "form",
  "input",
  "button",
  "select",
  "option",
  "optgroup",
  "fieldset",
  "label",
  "meta",
  "link",
  "base",
  "head",
]);

const SAFE_MAILTO_RE = /^mailto:[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,63}$/i;
const SAFE_TEL_RE = /^tel:\+?[0-9][0-9().\s-]{5,24}$/;
const IPV4_LITERAL_RE = /^\d{1,3}(?:\.\d{1,3}){3}$/;

function isDisallowedControlCode(code: number): boolean {
  if (code <= 0x08 || code === 0x0b || code === 0x0c || (code >= 0x0e && code <= 0x1f)) {
    return true;
  }
  if (code === 0x7f) {
    return true;
  }
  return (
    (code >= 0x200b && code <= 0x200f) ||
    (code >= 0x202a && code <= 0x202e) ||
    (code >= 0x2060 && code <= 0x2069) ||
    code === 0xfeff
  );
}

function cleanControlChars(value: string): string {
  let out = "";
  let changed = false;
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (isDisallowedControlCode(code)) {
      if (!changed) {
        out = value.slice(0, i);
        changed = true;
      }
      continue;
    }
    if (changed) {
      out += value[i];
    }
  }
  return changed ? out : value;
}

function normalizeInlineText(value: string): string {
  return cleanControlChars(value).replace(/\s+/g, " ");
}

function hasUnsafeControlOrBackslash(value: string): boolean {
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code <= 0x20 || code === 0x7f || value[i] === "\\") {
      return true;
    }
  }
  return false;
}

function isDisallowedExternalHostname(hostname: string): boolean {
  const lower = hostname.toLowerCase();
  return (
    lower === "localhost" ||
    lower.endsWith(".localhost") ||
    lower.endsWith(".local") ||
    lower.endsWith(".internal") ||
    lower.includes(":") ||
    IPV4_LITERAL_RE.test(lower)
  );
}

/**
 * Validates rich-text link destinations: relative storefront routes (`sanitizeStorefrontHref`),
 * strict `mailto:` / `tel:` contact URIs, and safe public `https:` URLs.
 */
export function sanitizeRichTextHref(
  rawHref: unknown,
): { readonly href: string; readonly kind: SafeLinkKind; readonly external: boolean } | null {
  if (typeof rawHref !== "string") {
    return null;
  }
  const cleaned = cleanControlChars(rawHref).trim();
  if (cleaned.length === 0 || cleaned.length > 512) {
    return null;
  }

  if (cleaned.startsWith("/")) {
    const safeRelative = sanitizeStorefrontHref(cleaned);
    return safeRelative ? { href: safeRelative, kind: "internal", external: false } : null;
  }

  if (/^mailto:/i.test(cleaned)) {
    return SAFE_MAILTO_RE.test(cleaned) ? { href: cleaned, kind: "mailto", external: false } : null;
  }

  if (/^tel:/i.test(cleaned)) {
    return SAFE_TEL_RE.test(cleaned)
      ? { href: `tel:${cleaned.slice(4).trim()}`, kind: "tel", external: false }
      : null;
  }

  if (hasUnsafeControlOrBackslash(cleaned)) {
    return null;
  }

  let parsed: URL;
  try {
    parsed = new URL(cleaned);
  } catch {
    return null;
  }

  if (parsed.protocol !== "https:") {
    return null;
  }
  if (parsed.username || parsed.password || isDisallowedExternalHostname(parsed.hostname)) {
    return null;
  }

  return { href: parsed.toString(), kind: "external", external: true };
}

function getAttr(element: DefaultTreeAdapterTypes.Element, name: string): string | null {
  const attr = element.attrs.find((candidate) => candidate.name.toLowerCase() === name);
  return attr ? cleanControlChars(attr.value) : null;
}

function extractPlainTextFromNodes(
  nodes: readonly DefaultTreeAdapterTypes.ChildNode[],
  depth = 0,
): string {
  if (depth > MAX_AST_DEPTH) {
    return "";
  }
  let out = "";
  for (const node of nodes) {
    if (node.nodeName === "#text") {
      out += cleanControlChars((node as DefaultTreeAdapterTypes.TextNode).value);
    } else if ("childNodes" in node && Array.isArray(node.childNodes)) {
      const tag = node.nodeName.toLowerCase();
      if (!SKIP_SUBTREE_TAGS.has(tag)) {
        out += extractPlainTextFromNodes(node.childNodes, depth + 1);
      }
    }
    if (out.length >= MAX_TEXT_NODE_LEN) {
      return out.slice(0, MAX_TEXT_NODE_LEN);
    }
  }
  return out;
}

interface WalkBudget {
  nodes: number;
  truncated: boolean;
}

function consumeBudget(budget: WalkBudget): boolean {
  if (budget.nodes >= MAX_AST_NODES) {
    budget.truncated = true;
    return false;
  }
  budget.nodes += 1;
  return true;
}

function collectInlines(
  nodes: readonly DefaultTreeAdapterTypes.ChildNode[],
  depth: number,
  budget: WalkBudget,
): RichTextInlineNode[] {
  if (depth > MAX_AST_DEPTH || budget.truncated) {
    budget.truncated = true;
    return [];
  }
  const result: RichTextInlineNode[] = [];

  for (const node of nodes) {
    if (!consumeBudget(budget)) {
      break;
    }

    if (node.nodeName === "#text") {
      const value = normalizeInlineText((node as DefaultTreeAdapterTypes.TextNode).value);
      if (value.length > 0) {
        result.push({ type: "text", value });
      }
      continue;
    }

    if (node.nodeName === "#comment" || !("tagName" in node)) {
      continue;
    }

    const el = node as DefaultTreeAdapterTypes.Element;
    const tag = el.tagName.toLowerCase();
    if (SKIP_SUBTREE_TAGS.has(tag)) {
      continue;
    }

    if (tag === "br") {
      result.push({ type: "br" });
      continue;
    }

    if (tag === "strong" || tag === "b") {
      const children = collectInlines(el.childNodes, depth + 1, budget);
      if (children.length > 0) {
        result.push({ type: "strong", children });
      }
      continue;
    }

    if (tag === "em" || tag === "i") {
      const children = collectInlines(el.childNodes, depth + 1, budget);
      if (children.length > 0) {
        result.push({ type: "em", children });
      }
      continue;
    }

    if (tag === "code" || tag === "kbd" || tag === "samp") {
      const codeText = normalizeInlineText(extractPlainTextFromNodes(el.childNodes, depth + 1));
      if (codeText.trim().length > 0) {
        result.push({ type: "code", value: codeText.trim() });
      }
      continue;
    }

    if (tag === "a") {
      const children = collectInlines(el.childNodes, depth + 1, budget);
      if (children.length === 0) {
        continue;
      }
      const safeLink = sanitizeRichTextHref(getAttr(el, "href"));
      if (!safeLink) {
        // Unwrap unsafe or invalid links into inert text without rendering <a>.
        result.push(...children);
      } else {
        result.push({
          type: "link",
          href: safeLink.href,
          kind: safeLink.kind,
          external: safeLink.external,
          children,
        });
      }
      continue;
    }

    // Flatten benign inline/unknown containers while preserving text safely.
    result.push(...collectInlines(el.childNodes, depth + 1, budget));
  }

  return trimEdgeWhitespaceInlines(result);
}

function trimEdgeWhitespaceInlines(nodes: readonly RichTextInlineNode[]): RichTextInlineNode[] {
  const out = [...nodes];
  while (out.length > 0) {
    const first = out[0];
    if (first?.type === "text" && first.value.trim().length === 0) {
      out.shift();
      continue;
    }
    break;
  }
  while (out.length > 0) {
    const last = out[out.length - 1];
    if (last?.type === "text" && last.value.trim().length === 0) {
      out.pop();
      continue;
    }
    break;
  }
  return out;
}

function collectListItems(
  listEl: DefaultTreeAdapterTypes.Element,
  depth: number,
  budget: WalkBudget,
): RichTextBlockNode[][] {
  const items: RichTextBlockNode[][] = [];
  for (const child of listEl.childNodes) {
    if (items.length >= MAX_LIST_ITEMS || budget.truncated) {
      break;
    }
    if (!("tagName" in child) || child.tagName.toLowerCase() !== "li") {
      continue;
    }
    if (!consumeBudget(budget)) {
      break;
    }
    const itemBlocks = collectBlocks(child.childNodes, depth + 1, budget);
    if (itemBlocks.length > 0) {
      items.push(itemBlocks);
    }
  }
  return items;
}

function collectTable(
  tableEl: DefaultTreeAdapterTypes.Element,
  depth: number,
  budget: WalkBudget,
): Extract<RichTextBlockNode, { readonly type: "table" }> | null {
  if (depth > MAX_AST_DEPTH) {
    return null;
  }
  let caption: string | null = null;
  let headers: RichTextInlineNode[][] = [];
  const rows: RichTextInlineNode[][][] = [];

  const rowElements: { inHeader: boolean; el: DefaultTreeAdapterTypes.Element }[] = [];

  for (const child of tableEl.childNodes) {
    if (!("tagName" in child)) continue;
    const tag = child.tagName.toLowerCase();
    if (SKIP_SUBTREE_TAGS.has(tag)) continue;

    if (tag === "caption") {
      const cap = normalizeInlineText(
        extractPlainTextFromNodes(child.childNodes, depth + 1),
      ).trim();
      if (cap) caption = cap.slice(0, 200);
    } else if (tag === "thead") {
      for (const tr of child.childNodes) {
        if ("tagName" in tr && tr.tagName.toLowerCase() === "tr") {
          rowElements.push({ inHeader: true, el: tr });
        }
      }
    } else if (tag === "tbody" || tag === "tfoot") {
      for (const tr of child.childNodes) {
        if ("tagName" in tr && tr.tagName.toLowerCase() === "tr") {
          rowElements.push({ inHeader: false, el: tr });
        }
      }
    } else if (tag === "tr") {
      rowElements.push({ inHeader: false, el: child });
    }
  }

  for (const entry of rowElements) {
    if (rows.length >= MAX_TABLE_ROWS || budget.truncated) {
      break;
    }
    if (!consumeBudget(budget)) {
      break;
    }
    const cells: RichTextInlineNode[][] = [];
    let allTh = true;
    for (const cell of entry.el.childNodes) {
      if (cells.length >= MAX_TABLE_COLS) break;
      if (!("tagName" in cell)) continue;
      const cellTag = cell.tagName.toLowerCase();
      if (cellTag !== "th" && cellTag !== "td") continue;
      if (cellTag !== "th") allTh = false;
      cells.push(collectInlines(cell.childNodes, depth + 2, budget));
    }
    if (cells.length === 0) continue;

    if ((entry.inHeader || allTh) && headers.length === 0 && rows.length === 0) {
      headers = cells;
    } else {
      rows.push(cells);
    }
  }

  if (headers.length === 0 && rows.length === 0) {
    return null;
  }
  return { type: "table", caption, headers, rows };
}

function flushPendingInlines(
  pending: DefaultTreeAdapterTypes.ChildNode[],
  blocks: RichTextBlockNode[],
  depth: number,
  budget: WalkBudget,
): void {
  if (pending.length === 0) {
    return;
  }
  const inlines = collectInlines(pending, depth, budget);
  pending.length = 0;
  if (inlines.length > 0) {
    blocks.push({ type: "paragraph", children: inlines });
  }
}

const BLOCK_LEVEL_TAGS = new Set([
  "h1",
  "h2",
  "h3",
  "h4",
  "h5",
  "h6",
  "p",
  "ul",
  "ol",
  "blockquote",
  "pre",
  "hr",
  "table",
  "img",
  "div",
  "section",
  "article",
  "main",
  "header",
  "footer",
  "aside",
  "figure",
  "figcaption",
]);

function collectBlocks(
  nodes: readonly DefaultTreeAdapterTypes.ChildNode[],
  depth: number,
  budget: WalkBudget,
): RichTextBlockNode[] {
  if (depth > MAX_AST_DEPTH || budget.truncated) {
    budget.truncated = true;
    return [];
  }

  const blocks: RichTextBlockNode[] = [];
  const pendingInlines: DefaultTreeAdapterTypes.ChildNode[] = [];

  for (const node of nodes) {
    if (!consumeBudget(budget)) {
      break;
    }

    if (node.nodeName === "#comment") {
      continue;
    }

    if (!("tagName" in node)) {
      pendingInlines.push(node);
      continue;
    }

    const el = node as DefaultTreeAdapterTypes.Element;
    const tag = el.tagName.toLowerCase();

    if (SKIP_SUBTREE_TAGS.has(tag)) {
      continue;
    }

    if (!BLOCK_LEVEL_TAGS.has(tag)) {
      pendingInlines.push(el);
      continue;
    }

    flushPendingInlines(pendingInlines, blocks, depth + 1, budget);

    if (tag === "h1" || tag === "h2") {
      const children = collectInlines(el.childNodes, depth + 1, budget);
      if (children.length > 0) {
        blocks.push({ type: "heading", level: 2, children });
      }
      continue;
    }

    if (tag === "h3") {
      const children = collectInlines(el.childNodes, depth + 1, budget);
      if (children.length > 0) {
        blocks.push({ type: "heading", level: 3, children });
      }
      continue;
    }

    if (tag === "h4" || tag === "h5" || tag === "h6") {
      const children = collectInlines(el.childNodes, depth + 1, budget);
      if (children.length > 0) {
        blocks.push({ type: "heading", level: 4, children });
      }
      continue;
    }

    if (tag === "p") {
      const children = collectInlines(el.childNodes, depth + 1, budget);
      if (children.length > 0) {
        blocks.push({ type: "paragraph", children });
      }
      continue;
    }

    if (tag === "ul" || tag === "ol") {
      const items = collectListItems(el, depth + 1, budget);
      if (items.length > 0) {
        blocks.push({ type: "list", ordered: tag === "ol", items });
      }
      continue;
    }

    if (tag === "blockquote") {
      const children = collectBlocks(el.childNodes, depth + 1, budget);
      if (children.length > 0) {
        blocks.push({ type: "blockquote", children });
      }
      continue;
    }

    if (tag === "pre") {
      const codeText = cleanControlChars(
        extractPlainTextFromNodes(el.childNodes, depth + 1),
      ).trim();
      if (codeText.length > 0) {
        blocks.push({ type: "pre", value: codeText });
      }
      continue;
    }

    if (tag === "hr") {
      blocks.push({ type: "hr" });
      continue;
    }

    if (tag === "table") {
      const table = collectTable(el, depth + 1, budget);
      if (table) {
        blocks.push(table);
      }
      continue;
    }

    if (tag === "img") {
      // Policy images are permitted exclusively via tenant-scoped BFF media endpoints.
      const safeSrc = extractSafeBffMediaPath(getAttr(el, "src"));
      if (safeSrc) {
        const alt = normalizeInlineText(getAttr(el, "alt") ?? "")
          .trim()
          .slice(0, 200);
        blocks.push({ type: "image", src: safeSrc, alt });
      }
      continue;
    }

    // Benign wrapper blocks unwrap their sanitized children cleanly.
    blocks.push(...collectBlocks(el.childNodes, depth + 1, budget));
  }

  flushPendingInlines(pendingInlines, blocks, depth + 1, budget);
  return blocks;
}

function parsePlainOrMarkdownInlines(text: string): RichTextInlineNode[] {
  const nodes: RichTextInlineNode[] = [];
  const tokenRe = /\[([^\]\n]{1,120})\]\(([^)\s]{1,512})\)|\*\*([^*\n]{1,160})\*\*/g;
  let lastIndex = 0;
  let match: RegExpExecArray | null;

  while ((match = tokenRe.exec(text)) !== null) {
    if (match.index > lastIndex) {
      nodes.push({ type: "text", value: text.slice(lastIndex, match.index) });
    }
    if (match[1] !== undefined && match[2] !== undefined) {
      const safeLink = sanitizeRichTextHref(match[2]);
      if (safeLink) {
        nodes.push({
          type: "link",
          href: safeLink.href,
          kind: safeLink.kind,
          external: safeLink.external,
          children: [{ type: "text", value: match[1] }],
        });
      } else {
        nodes.push({ type: "text", value: match[1] });
      }
    } else if (match[3] !== undefined) {
      nodes.push({ type: "strong", children: [{ type: "text", value: match[3] }] });
    }
    lastIndex = match.index + match[0].length;
  }

  if (lastIndex < text.length) {
    nodes.push({ type: "text", value: text.slice(lastIndex) });
  }
  return nodes;
}

function parseStructuredPlainText(rawText: string): RichTextBlockNode[] {
  const blocks: RichTextBlockNode[] = [];
  const lines = rawText.replace(/\r\n?/g, "\n").split("\n");
  let paragraphLines: string[] = [];
  let listType: "ul" | "ol" | null = null;
  let listItems: RichTextBlockNode[][] = [];

  const flushParagraph = () => {
    if (paragraphLines.length === 0) return;
    const text = paragraphLines.join(" ").trim();
    paragraphLines = [];
    if (text.length > 0) {
      blocks.push({ type: "paragraph", children: parsePlainOrMarkdownInlines(text) });
    }
  };

  const flushList = () => {
    if (!listType || listItems.length === 0) {
      listType = null;
      listItems = [];
      return;
    }
    blocks.push({ type: "list", ordered: listType === "ol", items: listItems });
    listType = null;
    listItems = [];
  };

  for (const rawLine of lines) {
    const line = cleanControlChars(rawLine).trim();
    if (line.length === 0) {
      flushParagraph();
      flushList();
      continue;
    }

    const headingMatch = /^(#{1,3})\s+(.+)$/.exec(line);
    if (headingMatch) {
      flushParagraph();
      flushList();
      const rawHashes = headingMatch[1]?.length ?? 2;
      const level: 2 | 3 | 4 = rawHashes <= 2 ? 2 : 3;
      const headingText = (headingMatch[2] ?? "").trim();
      if (headingText) {
        blocks.push({
          type: "heading",
          level,
          children: parsePlainOrMarkdownInlines(headingText),
        });
      }
      continue;
    }

    const bulletMatch = /^[-*]\s+(.+)$/.exec(line);
    if (bulletMatch) {
      flushParagraph();
      if (listType === "ol") flushList();
      listType = "ul";
      const itemText = (bulletMatch[1] ?? "").trim();
      if (itemText && listItems.length < MAX_LIST_ITEMS) {
        listItems.push([{ type: "paragraph", children: parsePlainOrMarkdownInlines(itemText) }]);
      }
      continue;
    }

    const orderedMatch = /^\d+\.\s+(.+)$/.exec(line);
    if (orderedMatch) {
      flushParagraph();
      if (listType === "ul") flushList();
      listType = "ol";
      const itemText = (orderedMatch[1] ?? "").trim();
      if (itemText && listItems.length < MAX_LIST_ITEMS) {
        listItems.push([{ type: "paragraph", children: parsePlainOrMarkdownInlines(itemText) }]);
      }
      continue;
    }

    flushList();
    paragraphLines.push(line);
  }

  flushParagraph();
  flushList();
  return blocks;
}

/**
 * Converts untrusted page `bodyText` (plain text, structured Markdown-lite blocks, or HTML fragments)
 * into a sanitized, React-renderable AST without `dangerouslySetInnerHTML` or regex HTML sanitization.
 */
export function parseSafeRichText(rawBody: string | null | undefined): RichTextDocument {
  if (typeof rawBody !== "string") {
    return { blocks: [], truncated: false };
  }

  const cleaned = cleanControlChars(rawBody);
  if (cleaned.trim().length === 0) {
    return { blocks: [], truncated: false };
  }

  const truncated = cleaned.length > MAX_RICH_TEXT_CHARS;
  const boundedInput = truncated ? cleaned.slice(0, MAX_RICH_TEXT_CHARS) : cleaned;

  const fragment = parseFragment(boundedInput);
  const containsHtmlElement = fragment.childNodes.some((node) => "tagName" in node);

  if (!containsHtmlElement) {
    return {
      blocks: parseStructuredPlainText(boundedInput),
      truncated,
    };
  }

  const budget: WalkBudget = { nodes: 0, truncated };
  const blocks = collectBlocks(fragment.childNodes, 0, budget);
  return {
    blocks,
    truncated: budget.truncated,
  };
}
