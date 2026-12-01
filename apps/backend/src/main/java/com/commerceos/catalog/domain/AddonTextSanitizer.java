package com.commerceos.catalog.domain;

import com.commerceos.shared.error.FieldViolation;
import java.text.BreakIterator;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;

/**
 * Unicode-aware text sanitizer enforcing NFC normalization (never NFKC), extended grapheme cluster
 * length counting via {@link BreakIterator#getCharacterInstance(Locale)}, strict rejection of
 * control characters, BiDi formatting codes, unpaired surrogates, invisible {@code Format} characters,
 * and closed allowlist character checking for {@link AddonType#TEXT} add-ons.
 */
public final class AddonTextSanitizer {

    /**
     * Defensive upper bound on raw UTF-16 code units before NFC normalization to prevent
     * combining-mark denial-of-service or memory exhaustion while accommodating legitimate combining
     * sequences within the 20-grapheme maximum.
     */
    public static final int MAX_RAW_TEXT_UTF16_UNITS = 160;

    private AddonTextSanitizer() {}

    public static String normalizeAndValidate(
            String rawInput,
            int minGraphemes,
            int maxGraphemes,
            TextCharacterClass characterClass,
            boolean uppercaseFold,
            String pointer,
            List<FieldViolation> violations) {
        if (rawInput == null) {
            violations.add(new FieldViolation(pointer, "Customization text is required.", "REQUIRED"));
            return null;
        }
        if (rawInput.length() > MAX_RAW_TEXT_UTF16_UNITS) {
            violations.add(new FieldViolation(
                    pointer,
                    "Customization text raw length must not exceed " + MAX_RAW_TEXT_UTF16_UNITS + " UTF-16 units.",
                    "RAW_INPUT_TOO_LARGE"));
            return null;
        }
        if (hasUnpairedSurrogates(rawInput) || hasProhibitedCodePoints(rawInput)) {
            violations.add(new FieldViolation(
                    pointer,
                    "Customization text contains prohibited control, BiDi, or invisible formatting characters.",
                    "INVALID_CHARACTERS"));
            return null;
        }

        String trimmed = rawInput.trim();
        if (trimmed.isEmpty()) {
            violations.add(new FieldViolation(pointer, "Customization text must not be blank.", "REQUIRED"));
            return null;
        }

        String nfc = Normalizer.normalize(trimmed, Normalizer.Form.NFC);
        if (hasUnpairedSurrogates(nfc) || hasProhibitedCodePoints(nfc)) {
            violations.add(new FieldViolation(
                    pointer,
                    "Customization text contains prohibited control, BiDi, or invisible formatting characters.",
                    "INVALID_CHARACTERS"));
            return null;
        }

        String canonical = uppercaseFold && characterClass == TextCharacterClass.PRINT_LATIN_UPPER_DIGITS
                ? foldAsciiLowercase(nfc)
                : nfc;

        validateGraphemeBounds(canonical, minGraphemes, maxGraphemes, pointer, violations);
        if (!permitsAllCodePoints(canonical, characterClass)) {
            violations.add(new FieldViolation(
                    pointer,
                    "Customization text contains characters outside the allowed policy " + characterClass.name() + ".",
                    "DISALLOWED_CHARACTERS"));
        }
        return canonical;
    }

    private static void validateGraphemeBounds(
            String canonical, int minGraphemes, int maxGraphemes, String pointer, List<FieldViolation> violations) {
        int graphemes = countGraphemes(canonical);
        if (graphemes < minGraphemes) {
            violations.add(new FieldViolation(
                    pointer,
                    "Customization text must contain at least " + minGraphemes + " grapheme character(s).",
                    "MIN_GRAPHEMES_NOT_MET"));
        } else if (graphemes > maxGraphemes) {
            violations.add(new FieldViolation(
                    pointer,
                    "Customization text must not exceed " + maxGraphemes + " grapheme character(s).",
                    "MAX_GRAPHEMES_EXCEEDED"));
        }
    }

    public static int countGraphemes(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        BreakIterator boundary = BreakIterator.getCharacterInstance(Locale.ROOT);
        boundary.setText(text);
        int count = 0;
        int start = boundary.first();
        for (int end = boundary.next(); end != BreakIterator.DONE; start = end, end = boundary.next()) {
            if (end > start) {
                count++;
            }
        }
        return count;
    }

    static boolean hasUnpairedSurrogates(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasProhibitedCodePoints(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (isDisallowedSecurityCodePoint(cp)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDisallowedSecurityCodePoint(int cp) {
        if (isControlChar(cp) || isBidiChar(cp)) {
            return true;
        }
        int type = Character.getType(cp);
        return type == Character.FORMAT || (type == Character.SPACE_SEPARATOR && cp != ' ');
    }

    private static boolean isControlChar(int cp) {
        return cp <= 0x1F || (cp >= 0x7F && cp <= 0x9F);
    }

    private static boolean isBidiChar(int cp) {
        return (cp >= 0x202A && cp <= 0x202E)
                || (cp >= 0x2066 && cp <= 0x2069)
                || cp == 0x200E
                || cp == 0x200F
                || cp == 0x061C;
    }

    private static boolean permitsAllCodePoints(String text, TextCharacterClass characterClass) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!characterClass.permitsCodePoint(cp)) {
                return false;
            }
        }
        return true;
    }

    private static String foldAsciiLowercase(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= 'a' && c <= 'z') {
                sb.append((char) (c - ('a' - 'A')));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
