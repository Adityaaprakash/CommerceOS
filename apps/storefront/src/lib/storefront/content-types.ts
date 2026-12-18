import type { StorefrontPageResponse, StorefrontSectionResponse } from "@commerceos/api-client";

export type {
  PublicCollectionDetail,
  PublicCollectionPage,
  PublicCollectionSummary,
  PublicMediaSummary,
  PublicProductCard,
  PublicProductPage,
  StorefrontConfigResponse,
  StorefrontPageResponse,
  StorefrontSectionResponse,
} from "@commerceos/api-client";

export type StorefrontContentSectionType = NonNullable<StorefrontSectionResponse["type"]>;

export interface AnnouncementSectionModel {
  readonly id: string;
  readonly position: number;
  readonly schemaVersion: number;
  readonly type: "ANNOUNCEMENT";
  readonly text: string;
  readonly href: string | null;
}

export interface HeroSectionModel {
  readonly id: string;
  readonly position: number;
  readonly schemaVersion: number;
  readonly type: "HERO";
  readonly heading: string;
  readonly subheading: string | null;
  readonly ctaLabel: string | null;
  readonly ctaHref: string | null;
}

export interface FeaturedCollectionsSectionModel {
  readonly id: string;
  readonly position: number;
  readonly schemaVersion: number;
  readonly type: "FEATURED_COLLECTIONS";
  readonly heading: string;
  readonly maxItems: number;
}

export interface NewArrivalsSectionModel {
  readonly id: string;
  readonly position: number;
  readonly schemaVersion: number;
  readonly type: "NEW_ARRIVALS";
  readonly heading: string;
  readonly maxItems: number;
}

export interface TrustPolicyStripSectionModel {
  readonly id: string;
  readonly position: number;
  readonly schemaVersion: number;
  readonly type: "TRUST_POLICY_STRIP";
  readonly items: readonly string[];
}

export interface FooterSectionModel {
  readonly id: string;
  readonly position: number;
  readonly schemaVersion: number;
  readonly type: "FOOTER";
  readonly copyright: string;
}

export type StorefrontHomeSectionModel =
  | AnnouncementSectionModel
  | HeroSectionModel
  | FeaturedCollectionsSectionModel
  | NewArrivalsSectionModel
  | TrustPolicyStripSectionModel
  | FooterSectionModel;

export interface StorefrontMediaModel {
  readonly mediaId: string;
  readonly src: string;
  readonly alt: string;
  readonly width: number | null;
  readonly height: number | null;
  readonly contentType: "image/jpeg" | "image/png" | null;
}

export interface ProductPriceSummaryModel {
  readonly currency: "INR";
  readonly minAmountMinor: number;
  readonly maxAmountMinor: number;
  readonly isRange: boolean;
  readonly compareAtMinor: number | null;
  readonly formattedPrice: string;
  readonly formattedCompareAt: string | null;
}

export interface StorefrontProductCardModel {
  readonly id: string;
  readonly slug: string;
  readonly href: string;
  readonly title: string;
  readonly description: string | null;
  readonly primaryImage: StorefrontMediaModel | null;
  readonly price: ProductPriceSummaryModel | null;
  readonly categoryTitles: readonly string[];
  readonly codAllowed: boolean;
}

export interface StorefrontCollectionCardModel {
  readonly id: string;
  readonly slug: string;
  readonly href: string;
  readonly title: string;
  readonly description: string | null;
}

export interface StorefrontHomePageModel {
  readonly pageTitle: string;
  readonly seoTitle: string | null;
  readonly seoDescription: string | null;
  readonly sections: readonly StorefrontHomeSectionModel[];
  readonly featuredCollections: readonly StorefrontCollectionCardModel[];
  readonly featuredProducts: readonly StorefrontProductCardModel[];
}

export type StorefrontPageLoadResult =
  | { readonly status: "OK"; readonly page: StorefrontPageResponse }
  | { readonly status: "NOT_FOUND" }
  | { readonly status: "UNAVAILABLE" }
  | { readonly status: "ERROR"; readonly httpStatus: number };

export type StorefrontCollectionIndexLoadResult =
  | {
      readonly status: "OK";
      readonly collections: readonly StorefrontCollectionCardModel[];
      readonly nextCursor: string | null;
      readonly hasMore: boolean;
    }
  | { readonly status: "UNAVAILABLE" }
  | { readonly status: "ERROR"; readonly httpStatus: number };

export type StorefrontCollectionDetailLoadResult =
  | {
      readonly status: "OK";
      readonly collection: StorefrontCollectionCardModel;
      readonly products: readonly StorefrontProductCardModel[];
      readonly nextCursor: string | null;
      readonly hasMore: boolean;
    }
  | { readonly status: "NOT_FOUND" }
  | { readonly status: "UNAVAILABLE" }
  | { readonly status: "ERROR"; readonly httpStatus: number };

export type StorefrontProductListLoadResult =
  | {
      readonly status: "OK";
      readonly products: readonly StorefrontProductCardModel[];
      readonly nextCursor: string | null;
      readonly hasMore: boolean;
    }
  | { readonly status: "UNAVAILABLE" }
  | { readonly status: "ERROR"; readonly httpStatus: number };
