package com.commerceos.platformops.internal.billing;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure exact minor-unit GST & fiscal-series calculator for CommerceOS B2B SaaS invoices.
 * Never fabricates seller GSTINs, SAC codes, or statutory approvals: when seller GST details
 * or tax rates are unconfigured, emits {@code UNCONFIGURED_PROVISIONAL} with zero tax.
 */
public final class SaasBillingTaxCalculator {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private SaasBillingTaxCalculator() {}

    public record TaxBreakdown(
            long baseAmountPaise,
            int taxRateBps,
            long cgstPaise,
            long sgstPaise,
            long igstPaise,
            long taxPaise,
            long totalAmountPaise,
            String supplyType,
            boolean provisional) {}

    public static TaxBreakdown compute(
            long baseAmountPaise,
            int configuredTaxRateBps,
            String sellerGstin,
            String sellerStateCode,
            String placeOfSupplyStateCode,
            boolean configProvisional) {
        if (baseAmountPaise < 0L) {
            throw new IllegalArgumentException("baseAmountPaise must be >= 0");
        }
        if (configuredTaxRateBps < 0 || configuredTaxRateBps > 10_000) {
            throw new IllegalArgumentException("configuredTaxRateBps must be between 0 and 10000");
        }
        boolean sellerReady = isNonBlank(sellerGstin) && isNonBlank(sellerStateCode);
        boolean posReady = isNonBlank(placeOfSupplyStateCode);
        if (configuredTaxRateBps == 0 || !sellerReady || !posReady) {
            return new TaxBreakdown(
                    baseAmountPaise, 0, 0L, 0L, 0L, 0L, baseAmountPaise, "UNCONFIGURED_PROVISIONAL", true);
        }
        long taxPaise = Math.addExact(Math.multiplyExact(baseAmountPaise, configuredTaxRateBps), 5_000L) / 10_000L;
        long totalPaise = Math.addExact(baseAmountPaise, taxPaise);
        String sellerState = sellerStateCode.trim().toUpperCase(Locale.ROOT);
        String posState = placeOfSupplyStateCode.trim().toUpperCase(Locale.ROOT);
        if (sellerState.equals(posState)) {
            long cgst = taxPaise / 2L;
            long sgst = taxPaise - cgst;
            return new TaxBreakdown(
                    baseAmountPaise,
                    configuredTaxRateBps,
                    cgst,
                    sgst,
                    0L,
                    taxPaise,
                    totalPaise,
                    "INTRA_STATE",
                    configProvisional);
        }
        return new TaxBreakdown(
                baseAmountPaise,
                configuredTaxRateBps,
                0L,
                0L,
                taxPaise,
                taxPaise,
                totalPaise,
                "INTER_STATE",
                configProvisional);
    }

    /**
     * Derives the India April-March fiscal series dynamically in {@code Asia/Kolkata}
     * (e.g. {@code 2027-01-01} -> {@code FY26-27}; {@code 2027-04-01} -> {@code FY27-28}).
     */
    public static String fiscalSeries(Instant instant) {
        Objects.requireNonNull(instant, "instant must not be null");
        ZonedDateTime zdt = ZonedDateTime.ofInstant(instant, IST);
        int year = zdt.getYear();
        int startYear = zdt.getMonthValue() >= 4 ? year : year - 1;
        int endYear = startYear + 1;
        return String.format(Locale.ROOT, "FY%02d-%02d", startYear % 100, endYear % 100);
    }

    public static String formatInvoiceNumber(String prefix, String fiscalSeries, long sequenceNumber) {
        String cleanPrefix = isNonBlank(prefix) ? prefix.trim().toUpperCase(Locale.ROOT) : "COS";
        String fyShort = fiscalSeries.startsWith("FY") ? fiscalSeries.substring(2) : fiscalSeries;
        return String.format(Locale.ROOT, "%s-%s-%05d", cleanPrefix, fyShort, sequenceNumber);
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }
}
