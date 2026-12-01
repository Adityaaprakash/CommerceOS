package com.commerceos.catalog.domain;

/**
 * Closed allowlist of character classes permitted for {@link AddonType#TEXT} add-ons.
 * Merchants select a policy from this bounded enum rather than supplying arbitrary regular expressions.
 * Policies are ordered monotonically by permissiveness rank so product-level constraints may
 * only equal or narrow the definition-level policy.
 */
public enum TextCharacterClass {
    PRINT_LATIN_UPPER_DIGITS(0),
    LATIN_ALPHANUMERIC_BASIC(1),
    UNICODE_LETTERS_MARKS_DIGITS_BASIC(2);

    private final int permissivenessRank;

    TextCharacterClass(int permissivenessRank) {
        this.permissivenessRank = permissivenessRank;
    }

    public boolean isAtMostAsPermissiveAs(TextCharacterClass parent) {
        return parent != null && this.permissivenessRank <= parent.permissivenessRank;
    }

    public boolean permitsCodePoint(int codePoint) {
        return switch (this) {
            case PRINT_LATIN_UPPER_DIGITS -> isPrintUpperDigit(codePoint);
            case LATIN_ALPHANUMERIC_BASIC -> isLatinAlphanumericBasic(codePoint);
            case UNICODE_LETTERS_MARKS_DIGITS_BASIC -> isUnicodeLetterMarkDigitBasic(codePoint);
        };
    }

    private static boolean isPrintUpperDigit(int cp) {
        return (cp >= 'A' && cp <= 'Z') || isDigitOrBasicPunctuation(cp);
    }

    private static boolean isLatinAlphanumericBasic(int cp) {
        return (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') || cp == '\'' || isDigitOrBasicPunctuation(cp);
    }

    private static boolean isUnicodeLetterMarkDigitBasic(int cp) {
        int type = Character.getType(cp);
        return Character.isLetter(cp)
                || type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || isDigitOrBasicPunctuation(cp);
    }

    private static boolean isDigitOrBasicPunctuation(int cp) {
        return (cp >= '0' && cp <= '9') || cp == ' ' || cp == '-' || cp == '.';
    }
}
