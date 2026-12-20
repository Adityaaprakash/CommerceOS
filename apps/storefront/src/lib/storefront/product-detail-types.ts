import type { PublicProductAddon, ResolvedSizeGuideDto } from "@commerceos/api-client";
import type { ProductPriceSummaryModel, StorefrontMediaModel } from "./content-types";
import type { RichTextDocument } from "./rich-text";

export type {
  PublicProductAddon,
  PublicProductDetail,
  PublicVariantDetail,
  ResolvedSizeGuideDto,
} from "@commerceos/api-client";

export interface ProductGalleryImageModel extends StorefrontMediaModel {
  readonly variantId: string | null;
  readonly sortOrder: number;
}

export interface ProductVariantOptionModel {
  readonly attributeId: string;
  readonly attributeCode: string;
  readonly attributeLabel: string;
  readonly attributeValueId: string;
  readonly valueCode: string;
  readonly valueLabel: string;
}

export interface ProductVariantAxisOptionModel {
  readonly attributeValueId: string;
  readonly valueCode: string;
  readonly valueLabel: string;
}

export interface ProductVariantAxisModel {
  readonly attributeId: string;
  readonly attributeCode: string;
  readonly attributeLabel: string;
  readonly options: readonly ProductVariantAxisOptionModel[];
}

export interface ProductVariantPriceModel {
  readonly currency: "INR";
  readonly amountMinor: number;
  readonly compareAtMinor: number | null;
  readonly formattedPrice: string;
  readonly formattedCompareAt: string | null;
}

export interface ProductVariantModel {
  readonly id: string;
  readonly sku: string;
  readonly optionSignature: string;
  readonly price: ProductVariantPriceModel;
  readonly weightG: number | null;
  readonly options: readonly ProductVariantOptionModel[];
  readonly inStock: boolean;
  readonly media: readonly ProductGalleryImageModel[];
}

export interface ProductCategoryLinkModel {
  readonly id: string;
  readonly slug: string;
  readonly title: string;
}

export interface ProductInformationAttributeModel {
  readonly code: string;
  readonly label: string;
  readonly values: readonly string[];
}

export interface ProductDetailModel {
  readonly id: string;
  readonly slug: string;
  readonly href: string;
  readonly title: string;
  readonly description: string | null;
  readonly descriptionDocument: RichTextDocument;
  readonly countryOfOriginCode: string | null;
  readonly countryOfOriginLabel: string | null;
  readonly codAllowed: boolean;
  readonly publishedAt: string | null;
  readonly priceSummary: ProductPriceSummaryModel;
  readonly images: readonly ProductGalleryImageModel[];
  readonly variants: readonly ProductVariantModel[];
  readonly variantAxes: readonly ProductVariantAxisModel[];
  readonly categories: readonly ProductCategoryLinkModel[];
  readonly attributes: readonly ProductInformationAttributeModel[];
  readonly sizeGuide: ResolvedSizeGuideDto | null;
  readonly addons: readonly PublicProductAddon[];
  readonly anyVariantInStock: boolean;
}

export type StorefrontProductDetailLoadResult =
  | { readonly status: "OK"; readonly product: ProductDetailModel }
  | { readonly status: "NOT_FOUND" }
  | { readonly status: "UNAVAILABLE" }
  | { readonly status: "ERROR"; readonly httpStatus: number };
