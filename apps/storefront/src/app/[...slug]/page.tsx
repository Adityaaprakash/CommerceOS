import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";

export const dynamic = "force-dynamic";

export const metadata: Metadata = {
  title: "Storefront Unavailable",
  robots: {
    index: false,
    follow: false,
  },
};

export default async function StorefrontCatchAllNotFoundPage() {
  // Ensure 404 responses execute dynamically per request so CSP nonces are attached.
  await headers();
  notFound();
}
