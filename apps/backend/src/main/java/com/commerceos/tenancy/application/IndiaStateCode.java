package com.commerceos.tenancy.application;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Canonical India State and Union Territory GST code registry mapping 2-digit GST codes
 * and 2-letter state/UT abbreviations consistently for place-of-supply and GSTIN validation.
 */
public enum IndiaStateCode {
    JAMMU_AND_KASHMIR("01", "JK", Set.of(), "Jammu and Kashmir", false, false),
    HIMACHAL_PRADESH("02", "HP", Set.of(), "Himachal Pradesh", false, false),
    PUNJAB("03", "PB", Set.of(), "Punjab", false, false),
    CHANDIGARH("04", "CH", Set.of(), "Chandigarh", true, false),
    UTTARAKHAND("05", "UK", Set.of("UT"), "Uttarakhand", false, false),
    HARYANA("06", "HR", Set.of(), "Haryana", false, false),
    DELHI("07", "DL", Set.of(), "Delhi", false, false),
    RAJASTHAN("08", "RJ", Set.of(), "Rajasthan", false, false),
    UTTAR_PRADESH("09", "UP", Set.of(), "Uttar Pradesh", false, false),
    BIHAR("10", "BR", Set.of(), "Bihar", false, false),
    SIKKIM("11", "SK", Set.of(), "Sikkim", false, false),
    ARUNACHAL_PRADESH("12", "AR", Set.of(), "Arunachal Pradesh", false, false),
    NAGALAND("13", "NL", Set.of(), "Nagaland", false, false),
    MANIPUR("14", "MN", Set.of(), "Manipur", false, false),
    MIZORAM("15", "MZ", Set.of(), "Mizoram", false, false),
    TRIPURA("16", "TR", Set.of(), "Tripura", false, false),
    MEGHALAYA("17", "ML", Set.of(), "Meghalaya", false, false),
    ASSAM("18", "AS", Set.of(), "Assam", false, false),
    WEST_BENGAL("19", "WB", Set.of(), "West Bengal", false, false),
    JHARKHAND("20", "JH", Set.of(), "Jharkhand", false, false),
    ODISHA("21", "OD", Set.of("OR"), "Odisha", false, false),
    CHHATTISGARH("22", "CG", Set.of(), "Chhattisgarh", false, false),
    MADHYA_PRADESH("23", "MP", Set.of(), "Madhya Pradesh", false, false),
    GUJARAT("24", "GJ", Set.of(), "Gujarat", false, false),
    DADRA_NAGAR_HAVELI_DAMAN_DIU("26", "DH", Set.of("DD"), "Dadra and Nagar Haveli and Daman and Diu", true, false),
    MAHARASHTRA("27", "MH", Set.of(), "Maharashtra", false, false),
    KARNATAKA("29", "KA", Set.of(), "Karnataka", false, false),
    GOA("30", "GA", Set.of(), "Goa", false, false),
    LAKSHADWEEP("31", "LD", Set.of(), "Lakshadweep", true, false),
    KERALA("32", "KL", Set.of(), "Kerala", false, false),
    TAMIL_NADU("33", "TN", Set.of(), "Tamil Nadu", false, false),
    PUDUCHERRY("34", "PY", Set.of(), "Puducherry", false, false),
    ANDAMAN_AND_NICOBAR("35", "AN", Set.of(), "Andaman and Nicobar Islands", true, false),
    TELANGANA("36", "TS", Set.of("TG"), "Telangana", false, false),
    ANDHRA_PRADESH("37", "AP", Set.of(), "Andhra Pradesh", false, false),
    LADAKH("38", "LA", Set.of(), "Ladakh", true, false),
    OTHER_TERRITORY("97", "OT", Set.of(), "Other Territory", true, true);

    private static final Map<String, IndiaStateCode> BY_CODE = buildLookupMap();

    private final String gstCode;
    private final String alphaCode;
    private final Set<String> aliases;
    private final String displayName;
    private final boolean utgstJurisdiction;
    private final boolean otherTerritory;

    IndiaStateCode(
            String gstCode,
            String alphaCode,
            Set<String> aliases,
            String displayName,
            boolean utgstJurisdiction,
            boolean otherTerritory) {
        this.gstCode = gstCode;
        this.alphaCode = alphaCode;
        this.aliases = aliases;
        this.displayName = displayName;
        this.utgstJurisdiction = utgstJurisdiction;
        this.otherTerritory = otherTerritory;
    }

    public String gstCode() {
        return gstCode;
    }

    public String alphaCode() {
        return alphaCode;
    }

    public String displayName() {
        return displayName;
    }

    /**
     * Returns {@code true} for Union Territories without a legislature subject to UTGST
     * (Chandigarh, Dadra &amp; Nagar Haveli and Daman &amp; Diu, Lakshadweep, Andaman &amp; Nicobar, Ladakh).
     * Delhi, Puducherry, and Jammu &amp; Kashmir have legislatures and use SGST.
     */
    public boolean isUtgstJurisdiction() {
        return utgstJurisdiction;
    }

    public boolean isOtherTerritory() {
        return otherTerritory;
    }

    public static Optional<IndiaStateCode> resolve(String rawCode) {
        if (rawCode == null || rawCode.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_CODE.get(rawCode.trim().toUpperCase(Locale.ROOT)));
    }

    public static Optional<IndiaStateCode> resolveGstCode(String twoDigitCode) {
        if (twoDigitCode == null || twoDigitCode.isBlank()) {
            return Optional.empty();
        }
        String normalized = twoDigitCode.trim();
        if (normalized.length() != 2
                || !Character.isDigit(normalized.charAt(0))
                || !Character.isDigit(normalized.charAt(1))) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_CODE.get(normalized));
    }

    private static Map<String, IndiaStateCode> buildLookupMap() {
        Map<String, IndiaStateCode> map = new HashMap<>();
        for (IndiaStateCode entry : values()) {
            map.put(entry.gstCode, entry);
            map.put(entry.alphaCode, entry);
            for (String alias : entry.aliases) {
                map.put(alias, entry);
            }
        }
        return Map.copyOf(map);
    }
}
