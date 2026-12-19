import Link from "next/link";
import { Divider, Heading, MediaFrame, Stack, Text, TextLink } from "@commerceos/ui";
import type {
  RichTextBlockNode,
  RichTextDocument,
  RichTextInlineNode,
} from "../../lib/storefront/rich-text";

export interface RichTextRendererProps {
  readonly document: RichTextDocument;
  readonly className?: string;
}

function renderInlineNodes(
  nodes: readonly RichTextInlineNode[],
  keyPrefix: string,
): React.ReactNode[] {
  return nodes.map((node, index) => {
    const key = `${keyPrefix}-i-${index}`;
    switch (node.type) {
      case "text":
        return <span key={key}>{node.value}</span>;
      case "br":
        return <br key={key} />;
      case "strong":
        return (
          <strong key={key} className="font-semibold text-ink">
            {renderInlineNodes(node.children, key)}
          </strong>
        );
      case "em":
        return (
          <em key={key} className="italic">
            {renderInlineNodes(node.children, key)}
          </em>
        );
      case "code":
        return (
          <code
            key={key}
            className="rounded-[4px] border border-border bg-surface-muted px-1.5 py-0.5 font-mono text-[0.875em] text-ink"
          >
            {node.value}
          </code>
        );
      case "link":
        if (node.kind === "internal") {
          return (
            <TextLink
              key={key}
              asChild
              variant="inline"
              className="break-words underline underline-offset-4"
            >
              <Link href={node.href} prefetch={false}>
                {renderInlineNodes(node.children, key)}
              </Link>
            </TextLink>
          );
        }
        if (node.external) {
          return (
            <TextLink
              key={key}
              href={node.href}
              target="_blank"
              rel="noopener noreferrer"
              variant="inline"
              className="break-words underline underline-offset-4"
            >
              {renderInlineNodes(node.children, key)}
              <span className="sr-only"> (opens in new tab)</span>
            </TextLink>
          );
        }
        return (
          <TextLink
            key={key}
            href={node.href}
            variant="inline"
            className="break-all underline underline-offset-4"
          >
            {renderInlineNodes(node.children, key)}
          </TextLink>
        );
    }
  });
}

function renderBlockNodes(
  blocks: readonly RichTextBlockNode[],
  keyPrefix: string,
): React.ReactNode[] {
  return blocks.map((block, index) => {
    const key = `${keyPrefix}-b-${index}`;
    switch (block.type) {
      case "heading": {
        const variant = block.level === 2 ? "section" : "card";
        const Tag = block.level === 2 ? "h2" : block.level === 3 ? "h3" : "h4";
        return (
          <Heading
            key={key}
            as={Tag}
            variant={variant}
            className="max-w-prose break-words pt-3 text-ink first:pt-0"
          >
            {renderInlineNodes(block.children, key)}
          </Heading>
        );
      }
      case "paragraph":
        return (
          <p key={key} className="max-w-prose break-words text-base leading-7 text-ink">
            {renderInlineNodes(block.children, key)}
          </p>
        );
      case "list": {
        const ListTag = block.ordered ? "ol" : "ul";
        const listStyle = block.ordered ? "list-decimal" : "list-disc";
        return (
          <ListTag
            key={key}
            className={`max-w-prose space-y-2 pl-5 text-base leading-7 text-ink ${listStyle}`}
          >
            {block.items.map((itemBlocks, itemIndex) => (
              <li key={`${key}-li-${itemIndex}`} className="break-words">
                <div className="space-y-2">
                  {renderBlockNodes(itemBlocks, `${key}-li-${itemIndex}`)}
                </div>
              </li>
            ))}
          </ListTag>
        );
      }
      case "blockquote":
        return (
          <blockquote
            key={key}
            className="max-w-prose border-l-2 border-border-strong pl-4 text-ink-muted"
          >
            <Stack gap="sm">{renderBlockNodes(block.children, key)}</Stack>
          </blockquote>
        );
      case "pre":
        return (
          <pre
            key={key}
            className="max-w-prose overflow-x-auto rounded-[6px] border border-border bg-surface-muted p-4 font-mono text-xs leading-relaxed text-ink"
          >
            {block.value}
          </pre>
        );
      case "hr":
        return <Divider key={key} className="my-4" />;
      case "table":
        return (
          <div
            key={key}
            className="w-full max-w-full overflow-x-auto rounded-[6px] border border-border bg-surface"
          >
            <table className="w-full border-collapse text-left text-sm">
              {block.caption ? (
                <caption className="border-b border-border bg-surface-muted px-4 py-2 text-left text-xs font-medium text-ink-muted">
                  {block.caption}
                </caption>
              ) : null}
              {block.headers.length > 0 ? (
                <thead>
                  <tr className="border-b border-border bg-surface-muted">
                    {block.headers.map((cell, cellIdx) => (
                      <th
                        key={`${key}-th-${cellIdx}`}
                        scope="col"
                        className="px-4 py-2.5 font-semibold text-ink"
                      >
                        {renderInlineNodes(cell, `${key}-th-${cellIdx}`)}
                      </th>
                    ))}
                  </tr>
                </thead>
              ) : null}
              <tbody>
                {block.rows.map((row, rowIdx) => (
                  <tr
                    key={`${key}-tr-${rowIdx}`}
                    className="border-b border-border last:border-b-0"
                  >
                    {row.map((cell, cellIdx) => (
                      <td
                        key={`${key}-td-${rowIdx}-${cellIdx}`}
                        className="px-4 py-2.5 align-top break-words text-ink-muted"
                      >
                        {renderInlineNodes(cell, `${key}-td-${rowIdx}-${cellIdx}`)}
                      </td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        );
      case "image":
        return (
          <figure key={key} className="max-w-xl space-y-2">
            <MediaFrame
              ratio="16/9"
              src={block.src}
              alt={block.alt || "Published page image"}
              className="border border-border"
            />
            {block.alt ? (
              <figcaption className="text-xs text-ink-subtle">{block.alt}</figcaption>
            ) : null}
          </figure>
        );
    }
  });
}

/**
 * Pure React renderer for sanitized policy/content rich text.
 * Never invokes `dangerouslySetInnerHTML`.
 */
export function RichTextRenderer({ document, className }: RichTextRendererProps) {
  if (document.blocks.length === 0) {
    return null;
  }

  return (
    <div data-slot="rich-text-content" className={className}>
      <Stack gap="md">
        {renderBlockNodes(document.blocks, "rt")}
        {document.truncated ? (
          <Text variant="subtle">
            This document exceeded the maximum display length and was truncated safely.
          </Text>
        ) : null}
      </Stack>
    </div>
  );
}
