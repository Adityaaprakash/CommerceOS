import type { Metadata } from "next";
import { notFound } from "next/navigation";
import { UiPreviewShowcase } from "./UiPreviewShowcase";

export const dynamic = "force-dynamic";

export const metadata: Metadata = {
  title: "UI Primitives Preview",
  robots: {
    index: false,
    follow: false,
  },
};

export default function DevUiPreviewPage() {
  const allowPreview =
    process.env.NODE_ENV !== "production" || process.env.STOREFRONT_ALLOW_UI_PREVIEW === "true";

  if (!allowPreview) {
    notFound();
  }

  return <UiPreviewShowcase />;
}
