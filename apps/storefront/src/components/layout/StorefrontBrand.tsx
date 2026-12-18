import Image from "next/image";
import Link from "next/link";

export interface StorefrontBrandProps {
  readonly brandName: string;
  readonly logoUrl?: string | null;
}

export function StorefrontBrand({ brandName, logoUrl }: StorefrontBrandProps) {
  return (
    <Link
      href="/"
      className="inline-flex min-h-11 min-w-0 max-w-[240px] items-center gap-2.5 rounded-[4px] py-1 text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus sm:max-w-[320px]"
    >
      {logoUrl ? (
        <Image
          src={logoUrl}
          alt={brandName}
          width={140}
          height={28}
          unoptimized
          className="h-7 w-auto max-w-[140px] shrink-0 object-contain"
        />
      ) : null}
      <span className="truncate text-base font-semibold tracking-tight text-ink sm:text-lg">
        {brandName}
      </span>
    </Link>
  );
}
