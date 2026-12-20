import { formatMinorCurrency } from "@commerceos/ui";
import type {
  PublicMediaSummary,
  PublicProductDetail,
  PublicVariantDetail,
} from "@commerceos/api-client";
import type { ProductPriceSummaryModel } from "./content-types";
import { adaptStorefrontMedia, isValidMediaId } from "./media";
import { normalizeContentSlug } from "./presentation";
import { parseSafeRichText, type RichTextBlockNode, type RichTextInlineNode } from "./rich-text";
import type {
  ProductCategoryLinkModel,
  ProductDetailModel,
  ProductGalleryImageModel,
  ProductInformationAttributeModel,
  ProductVariantAxisModel,
  ProductVariantAxisOptionModel,
  ProductVariantModel,
  ProductVariantOptionModel,
  ProductVariantPriceModel,
} from "./product-detail-types";

const MAX_IMAGES = 24;
const MAX_VARIANTS = 100;
const MAX_CATEGORIES = 10;
const MAX_ATTRIBUTES = 32;
const ISO_ALPHA2_RE = /^[A-Z]{2}$/;
const MARKUP_OR_EVENT_RE =
  /<\s*\/?[a-zA-Z!][^>]*>|\bon[a-z]+\s*=|(javascript|data|vbscript|file)\s*:/i;

const regionNames =
  typeof Intl !== "undefined" && typeof Intl.DisplayNames === "function"
    ? new Intl.DisplayNames(["en"], { type: "region" })
    : null;

function sanitizePlainText(raw: unknown, maxLen: number): string | null {
  if (typeof raw !== "string") {
    return null;
  }
  const cleaned = raw.replace(/\s+/g, " ").trim();
  if (cleaned.length === 0 || MARKUP_OR_EVENT_RE.test(cleaned)) {
    return null;
  }
  return cleaned.length > maxLen ? cleaned.slice(0, maxLen) : cleaned;
}

function collectInlineText(nodes: readonly RichTextInlineNode[]): string {
  return nodes
    .map((node) => {
      switch (node.type) {
        case "text":
        case "code":
          return node.value;
        case "br":
          return " ";
        case "strong":
        case "em":
        case "link":
          return collectInlineText(node.children);
      }
    })
    .join("");
}

function collectBlockText(blocks: readonly RichTextBlockNode[]): string {
  return blocks
    .map((block) => {
      switch (block.type) {
        case "heading":
        case "paragraph":
          return collectInlineText(block.children);
        case "blockquote":
          return collectBlockText(block.children);
        case "list":
          return block.items.map(collectBlockText).join(" ");
        case "pre":
          return block.value;
        case "table":
        case "image":
        case "hr":
          return "";
      }
    })
    .filter((segment) => segment.trim().length > 0)
    .join(" ");
}

function resolveCountryLabel(rawCode: unknown): {
  readonly code: string | null;
  readonly label: string | null;
} {
  if (typeof rawCode !== "string") {
    return { code: null, label: null };
  }
  const upper = rawCode.trim().toUpperCase();
  if (!ISO_ALPHA2_RE.test(upper)) {
    return { code: null, label: null };
  }
  try {
    const formatted = regionNames?.of(upper) ?? upper;
    return {
      code: upper,
      label: formatted && formatted.trim().length > 0 ? formatted : upper,
    };
  } catch {
    return { code: upper, label: upper };
  }
}

function adaptVariantPrice(variant: PublicVariantDetail): ProductVariantPriceModel | null {
  const currency = variant.currency ?? "INR";
  if (currency !== "INR") {
    return null;
  }
  const amountMinor = variant.pricePaise;
  if (typeof amountMinor !== "number" || !Number.isSafeInteger(amountMinor) || amountMinor < 0) {
    return null;
  }
  const validCompareAt =
    typeof variant.compareAtPaise === "number" &&
    Number.isSafeInteger(variant.compareAtPaise) &&
    variant.compareAtPaise > amountMinor
      ? variant.compareAtPaise
      : null;

  return {
    currency: "INR",
    amountMinor,
    compareAtMinor: validCompareAt,
    formattedPrice: formatMinorCurrency(amountMinor, "INR"),
    formattedCompareAt: validCompareAt !== null ? formatMinorCurrency(validCompareAt, "INR") : null,
  };
}

function adaptProductGalleryImages(
  images: readonly PublicMediaSummary[] | undefined,
  productTitle: string,
): readonly ProductGalleryImageModel[] {
  if (!Array.isArray(images) || images.length === 0) {
    return [];
  }
  const adapted: ProductGalleryImageModel[] = [];
  const seenIds = new Set<string>();

  for (const rawImg of images) {
    if (adapted.length >= MAX_IMAGES) {
      break;
    }
    const base = adaptStorefrontMedia(rawImg, productTitle);
    if (!base || seenIds.has(base.mediaId)) {
      continue;
    }
    seenIds.add(base.mediaId);
    const variantId = isValidMediaId(rawImg.variantId)
      ? rawImg.variantId.trim().toLowerCase()
      : null;
    const sortOrder =
      typeof rawImg.sortOrder === "number" && Number.isInteger(rawImg.sortOrder)
        ? rawImg.sortOrder
        : adapted.length;
    adapted.push({
      ...base,
      variantId,
      sortOrder,
    });
  }

  adapted.sort((a, b) => a.sortOrder - b.sortOrder);
  return adapted;
}

function adaptVariantOptions(
  rawOptions: PublicVariantDetail["options"],
): readonly ProductVariantOptionModel[] {
  if (!Array.isArray(rawOptions) || rawOptions.length === 0) {
    return [];
  }
  const out: ProductVariantOptionModel[] = [];
  const seenAttributeIds = new Set<string>();

  for (const raw of rawOptions) {
    if (!raw || !isValidMediaId(raw.attributeId) || !isValidMediaId(raw.attributeValueId)) {
      continue;
    }
    const attributeId = raw.attributeId.trim().toLowerCase();
    const attributeValueId = raw.attributeValueId.trim().toLowerCase();
    if (seenAttributeIds.has(attributeId)) {
      continue;
    }
    const attributeCode = sanitizePlainText(raw.attributeCode, 64);
    const attributeLabel = sanitizePlainText(raw.attributeLabel, 120);
    const valueCode = sanitizePlainText(raw.valueCode, 64);
    const valueLabel = sanitizePlainText(raw.valueLabel, 120);
    if (!attributeCode || !attributeLabel || !valueCode || !valueLabel) {
      continue;
    }
    seenAttributeIds.add(attributeId);
    out.push({
      attributeId,
      attributeCode,
      attributeLabel,
      attributeValueId,
      valueCode,
      valueLabel,
    });
  }
  return out;
}

const APPAREL_SIZE_ORDER = new Map<string, number>([
  ["xxs", 0],
  ["xs", 1],
  ["s", 2],
  ["m", 3],
  ["l", 4],
  ["xl", 5],
  ["xxl", 6],
  ["2xl", 6],
  ["3xl", 7],
]);

function compareAxisOptionValues(
  a: ProductVariantAxisOptionModel,
  b: ProductVariantAxisOptionModel,
): number {
  const rankA = APPAREL_SIZE_ORDER.get(a.valueCode.toLowerCase());
  const rankB = APPAREL_SIZE_ORDER.get(b.valueCode.toLowerCase());
  if (rankA !== undefined && rankB !== undefined && rankA !== rankB) {
    return rankA - rankB;
  }
  return a.valueLabel.localeCompare(b.valueLabel, undefined, { numeric: true });
}

function buildVariantAxes(
  variants: readonly ProductVariantModel[],
): readonly ProductVariantAxisModel[] {
  const axesMap = new Map<
    string,
    {
      readonly attributeId: string;
      readonly attributeCode: string;
      readonly attributeLabel: string;
      readonly optionsMap: Map<string, ProductVariantAxisOptionModel>;
    }
  >();

  for (const variant of variants) {
    for (const opt of variant.options) {
      let axis = axesMap.get(opt.attributeId);
      if (!axis) {
        axis = {
          attributeId: opt.attributeId,
          attributeCode: opt.attributeCode,
          attributeLabel: opt.attributeLabel,
          optionsMap: new Map(),
        };
        axesMap.set(opt.attributeId, axis);
      }
      if (!axis.optionsMap.has(opt.attributeValueId)) {
        axis.optionsMap.set(opt.attributeValueId, {
          attributeValueId: opt.attributeValueId,
          valueCode: opt.valueCode,
          valueLabel: opt.valueLabel,
        });
      }
    }
  }

  return Array.from(axesMap.values())
    .sort((a, b) => a.attributeLabel.localeCompare(b.attributeLabel))
    .map((axis) => ({
      attributeId: axis.attributeId,
      attributeCode: axis.attributeCode,
      attributeLabel: axis.attributeLabel,
      options: Array.from(axis.optionsMap.values()).sort(compareAxisOptionValues),
    }));
}

function buildProductPriceOverview(
  dto: PublicProductDetail,
  variants: readonly ProductVariantModel[],
): ProductPriceSummaryModel | null {
  if ((dto.currency ?? "INR") !== "INR") {
    return null;
  }

  let minAmountMinor: number;
  let maxAmountMinor: number;
  if (variants.length > 0) {
    minAmountMinor = variants.reduce(
      (min, v) => Math.min(min, v.price.amountMinor),
      variants[0]!.price.amountMinor,
    );
    maxAmountMinor = variants.reduce(
      (max, v) => Math.max(max, v.price.amountMinor),
      variants[0]!.price.amountMinor,
    );
  } else if (
    typeof dto.minPricePaise === "number" &&
    Number.isSafeInteger(dto.minPricePaise) &&
    dto.minPricePaise >= 0
  ) {
    minAmountMinor = dto.minPricePaise;
    maxAmountMinor =
      typeof dto.maxPricePaise === "number" &&
      Number.isSafeInteger(dto.maxPricePaise) &&
      dto.maxPricePaise >= minAmountMinor
        ? dto.maxPricePaise
        : minAmountMinor;
  } else {
    return null;
  }

  const isRange = maxAmountMinor > minAmountMinor;
  const formattedMin = formatMinorCurrency(minAmountMinor, "INR");
  const formattedPrice = isRange ? `From ${formattedMin}` : formattedMin;
  const validCompareAt =
    !isRange &&
    typeof dto.compareAtPaise === "number" &&
    Number.isSafeInteger(dto.compareAtPaise) &&
    dto.compareAtPaise > minAmountMinor
      ? dto.compareAtPaise
      : null;

  return {
    currency: "INR",
    minAmountMinor,
    maxAmountMinor,
    isRange,
    compareAtMinor: validCompareAt,
    formattedPrice,
    formattedCompareAt: validCompareAt !== null ? formatMinorCurrency(validCompareAt, "INR") : null,
  };
}

export function buildProductDetailHref(rawSlug: string): string {
  const normalized = normalizeContentSlug(rawSlug);
  if (!normalized) {
    return "/products";
  }
  return `/products/${encodeURIComponent(normalized)}`;
}

export function adaptProductDetail(
  dto: PublicProductDetail | null | undefined,
): ProductDetailModel | null {
  if (!dto || !isValidMediaId(dto.id)) {
    return null;
  }
  const slug = normalizeContentSlug(dto.slug);
  const title = sanitizePlainText(dto.title, 180);
  if (!slug || !title) {
    return null;
  }

  const images = adaptProductGalleryImages(dto.images, title);

  const variants: ProductVariantModel[] = [];
  if (Array.isArray(dto.variants)) {
    for (const rawVariant of dto.variants) {
      if (variants.length >= MAX_VARIANTS) {
        break;
      }
      if (!rawVariant || !isValidMediaId(rawVariant.id)) {
        continue;
      }
      const variantId = rawVariant.id.trim().toLowerCase();
      const sku = sanitizePlainText(rawVariant.sku, 64);
      const price = adaptVariantPrice(rawVariant);
      if (!sku || !price) {
        continue;
      }
      const optionSignature = sanitizePlainText(rawVariant.optionSignature, 240) ?? sku;
      const weightG =
        typeof rawVariant.weightG === "number" &&
        Number.isInteger(rawVariant.weightG) &&
        rawVariant.weightG > 0
          ? rawVariant.weightG
          : null;
      const variantMedia = images.filter((img) => img.variantId === variantId);

      variants.push({
        id: variantId,
        sku,
        optionSignature,
        price,
        weightG,
        options: adaptVariantOptions(rawVariant.options),
        inStock: rawVariant.inStock === true,
        media: variantMedia,
      });
    }
  }

  if (variants.length === 0) {
    return null;
  }

  const priceSummary = buildProductPriceOverview(dto, variants);
  if (!priceSummary) {
    return null;
  }

  const categories: ProductCategoryLinkModel[] = [];
  if (Array.isArray(dto.categories)) {
    for (const cat of dto.categories) {
      if (categories.length >= MAX_CATEGORIES) break;
      if (!cat || !isValidMediaId(cat.id)) continue;
      const catSlug = normalizeContentSlug(cat.slug);
      const catTitle = sanitizePlainText(cat.title, 80);
      if (!catSlug || !catTitle) continue;
      categories.push({ id: cat.id.trim().toLowerCase(), slug: catSlug, title: catTitle });
    }
  }

  const attrGrouped = new Map<
    string,
    { readonly code: string; readonly label: string; readonly values: Set<string> }
  >();
  if (Array.isArray(dto.attributes)) {
    for (const attr of dto.attributes) {
      if (!attr || attrGrouped.size >= MAX_ATTRIBUTES) continue;
      const code = sanitizePlainText(attr.attributeCode, 64);
      const label = sanitizePlainText(attr.attributeLabel, 120);
      const valLabel = sanitizePlainText(attr.valueLabel, 120);
      if (!code || !label || !valLabel) continue;
      let group = attrGrouped.get(code);
      if (!group) {
        group = { code, label, values: new Set() };
        attrGrouped.set(code, group);
      }
      group.values.add(valLabel);
    }
  }

  const attributes: ProductInformationAttributeModel[] = Array.from(attrGrouped.values()).map(
    (g) => ({
      code: g.code,
      label: g.label,
      values: Array.from(g.values),
    }),
  );

  const country = resolveCountryLabel(dto.countryOfOrigin);
  const descriptionDocument = parseSafeRichText(
    typeof dto.description === "string" ? dto.description : null,
  );
  const plainDescription = collectBlockText(descriptionDocument.blocks).replace(/\s+/g, " ").trim();

  return {
    id: dto.id.trim().toLowerCase(),
    slug,
    href: buildProductDetailHref(slug),
    title,
    description: plainDescription.length > 0 ? plainDescription.slice(0, 8000) : null,
    descriptionDocument,
    countryOfOriginCode: country.code,
    countryOfOriginLabel: country.label,
    codAllowed: Boolean(dto.codAllowed),
    publishedAt: typeof dto.publishedAt === "string" ? dto.publishedAt : null,
    priceSummary,
    images,
    variants,
    variantAxes: buildVariantAxes(variants),
    categories,
    attributes,
    sizeGuide: dto.sizeGuide ?? null,
    addons: Array.isArray(dto.addons) ? dto.addons : [],
    anyVariantInStock: variants.some((v) => v.inStock),
  };
}
