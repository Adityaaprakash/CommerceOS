import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { resolveStorefrontBrandName } from "../../lib/navigation/storefront-navigation";
import type { StorefrontHomePageModel } from "../../lib/storefront/content-types";
import { HomeSectionRenderer } from "./HomeSectionRenderer";

export interface StorefrontHomeProps {
  readonly config: StorefrontConfigResponse;
  readonly model: StorefrontHomePageModel;
}

export function StorefrontHome({ config, model }: StorefrontHomeProps) {
  const merchantName = resolveStorefrontBrandName(config);

  return (
    <HomeSectionRenderer
      merchantName={merchantName}
      sections={model.sections}
      collections={model.featuredCollections}
      products={model.featuredProducts}
    />
  );
}
