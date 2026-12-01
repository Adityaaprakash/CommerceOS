package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.domain.AddonInputPolicy;
import com.commerceos.catalog.domain.AddonInputPolicy.CanonicalSelectionEntry;
import com.commerceos.catalog.domain.AddonTextSanitizer;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.AddonValidationSchema.ComponentAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.NumberAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.TextAddonSchema;
import com.commerceos.catalog.domain.ProductAddonConstraints;
import com.commerceos.catalog.domain.TextCharacterClass;
import com.commerceos.catalog.domain.VariantInputPolicy;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exhaustive Phase 3D unit, Unicode/BiDi/grapheme boundary, bounded fuzz, numeric-string
 * preservation, Jackson strict-string coercion, and canonical hash tests per BR-CAT-03.
 */
class AddonUnicodeAndDomainValidationUnitTests {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test
    void textSanitizerEnforcesNfcGraphemeLimitsAndDefaultCharacterClass() {
        List<FieldViolation> v = new ArrayList<>();
        // Default: PRINT_LATIN_UPPER_DIGITS, strict uppercase (uppercaseFold = false), max 20 graphemes
        String ok = AddonTextSanitizer.normalizeAndValidate(
                "  J. DOE-07  ", 1, 20, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false, "/v", v);
        assertThat(ok).isEqualTo("J. DOE-07");
        assertThat(v).isEmpty();

        // Lowercase rejected cleanly when uppercaseFold=false, folded when uppercaseFold=true
        List<FieldViolation> lowerRejected = new ArrayList<>();
        AddonTextSanitizer.normalizeAndValidate(
                "Virat", 1, 20, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false, "/v", lowerRejected);
        assertThat(lowerRejected).extracting(FieldViolation::code).contains("DISALLOWED_CHARACTERS");

        List<FieldViolation> lowerFolded = new ArrayList<>();
        String folded = AddonTextSanitizer.normalizeAndValidate(
                "Virat 18", 1, 20, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, true, "/v", lowerFolded);
        assertThat(folded).isEqualTo("VIRAT 18");
        assertThat(lowerFolded).isEmpty();

        // 19 and 20 graphemes pass; 21 fails
        List<FieldViolation> g19 = new ArrayList<>();
        AddonTextSanitizer.normalizeAndValidate(
                "A".repeat(19), 1, 20, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false, "/v", g19);
        assertThat(g19).isEmpty();

        List<FieldViolation> g20 = new ArrayList<>();
        AddonTextSanitizer.normalizeAndValidate(
                "A".repeat(20), 1, 20, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false, "/v", g20);
        assertThat(g20).isEmpty();

        List<FieldViolation> g21 = new ArrayList<>();
        AddonTextSanitizer.normalizeAndValidate(
                "A".repeat(21), 1, 20, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false, "/v", g21);
        assertThat(g21).extracting(FieldViolation::code).containsExactly("MAX_GRAPHEMES_EXCEEDED");

        // Custom lower maximum (e.g. 10)
        List<FieldViolation> customFail = new ArrayList<>();
        AddonTextSanitizer.normalizeAndValidate(
                "A".repeat(11), 1, 10, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false, "/v", customFail);
        assertThat(customFail).extracting(FieldViolation::code).containsExactly("MAX_GRAPHEMES_EXCEEDED");

        // Empty and whitespace-only rejected
        for (String blank : List.of("", "   ", "\u0020\u0020")) {
            List<FieldViolation> bv = new ArrayList<>();
            AddonTextSanitizer.normalizeAndValidate(
                    blank, 1, 20, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false, "/v", bv);
            assertThat(bv).extracting(FieldViolation::code).contains("REQUIRED");
        }
    }

    @Test
    void unicodeCombiningSequencesNfcEquivalenceAndProhibitedCharactersBehaveSafely() {
        // 19 ASCII + ("e\u0301\u0327" = 3 UTF-16 code units, 1 grapheme cluster) = 20 graphemes (21 UTF-16 units) ->
        // PASS
        String nfd20 = "A".repeat(19) + "e\u0301\u0327";
        assertThat(nfd20.length()).isGreaterThan(20);
        List<FieldViolation> okV = new ArrayList<>();
        String normalized20 = AddonTextSanitizer.normalizeAndValidate(
                nfd20, 1, 20, TextCharacterClass.UNICODE_LETTERS_MARKS_DIGITS_BASIC, false, "/v", okV);
        assertThat(okV).isEmpty();
        assertThat(Normalizer.isNormalized(normalized20, Normalizer.Form.NFC)).isTrue();
        assertThat(AddonTextSanitizer.countGraphemes(normalized20)).isEqualTo(20);

        // 20 ASCII + "e\u0301" = 21 graphemes -> REJECTED
        List<FieldViolation> fail21 = new ArrayList<>();
        AddonTextSanitizer.normalizeAndValidate(
                "A".repeat(20) + "e\u0301",
                1,
                20,
                TextCharacterClass.UNICODE_LETTERS_MARKS_DIGITS_BASIC,
                false,
                "/v",
                fail21);
        assertThat(fail21).extracting(FieldViolation::code).contains("MAX_GRAPHEMES_EXCEEDED");

        // NFC equivalence: NFD "Jose\u0301" and NFC "Jos\u00E9" become byte-identical and idempotent
        List<FieldViolation> eq1 = new ArrayList<>();
        List<FieldViolation> eq2 = new ArrayList<>();
        String resNfd = AddonTextSanitizer.normalizeAndValidate(
                "Jose\u0301", 1, 20, TextCharacterClass.UNICODE_LETTERS_MARKS_DIGITS_BASIC, false, "/v", eq1);
        String resNfc = AddonTextSanitizer.normalizeAndValidate(
                "Jos\u00E9", 1, 20, TextCharacterClass.UNICODE_LETTERS_MARKS_DIGITS_BASIC, false, "/v", eq2);
        assertThat(eq1).isEmpty();
        assertThat(eq2).isEmpty();
        assertThat(resNfd).isEqualTo(resNfc);

        // Repeated combining marks within raw limit still count as 1 grapheme (regardless of char policy)
        String repeatedMarks = "A" + "\u0301".repeat(10);
        assertThat(AddonTextSanitizer.countGraphemes(repeatedMarks)).isEqualTo(1);
        List<FieldViolation> stackedFailRaw = new ArrayList<>();
        AddonTextSanitizer.normalizeAndValidate(
                "A" + "\u0301".repeat(AddonTextSanitizer.MAX_RAW_TEXT_UTF16_UNITS + 5),
                1,
                20,
                TextCharacterClass.UNICODE_LETTERS_MARKS_DIGITS_BASIC,
                false,
                "/v",
                stackedFailRaw);
        assertThat(stackedFailRaw).extracting(FieldViolation::code).containsExactly("RAW_INPUT_TOO_LARGE");

        // All prohibited control, BiDi, format, non-ASCII space, unpaired surrogates, and HTML/XSS rejected
        List<String> forbiddenInputs = List.of(
                "AB\u0000CD",
                "AB\nCD",
                "AB\rCD",
                "AB\tCD",
                "AB\u001BCD",
                "AB\u007FCD",
                "AB\u0085CD",
                "AB\u202ACD",
                "AB\u202ECD",
                "AB\u2066CD",
                "AB\u2069CD",
                "AB\u200ECD",
                "AB\u200FCD",
                "AB\u061CCD",
                "AB\u200BCD",
                "AB\u00A0CD",
                "AB\uD83DCD",
                "AB\uDC00CD",
                "<script>alert(1)</script>");
        for (String evil : forbiddenInputs) {
            for (TextCharacterClass cc : TextCharacterClass.values()) {
                List<FieldViolation> ev = new ArrayList<>();
                AddonTextSanitizer.normalizeAndValidate(evil, 1, 20, cc, false, "/v", ev);
                assertThat(ev)
                        .as("Input [%s] must be rejected under %s", evil, cc)
                        .isNotEmpty();
            }
        }
    }

    @Test
    void boundedDeterministicUnicodeFuzzMaintainsSecurityAndNormalizationInvariants() {
        Random rng = new Random(20261201L);
        String alphabet = "ABCabc012 -.\u0301\u0327\u00E9\u0915\u094D\u202E\u2066\u200B\u0000\n<>/";
        for (int i = 0; i < 250; i++) {
            int len = rng.nextInt(32);
            StringBuilder sb = new StringBuilder(len);
            for (int j = 0; j < len; j++) {
                sb.append(alphabet.charAt(rng.nextInt(alphabet.length())));
            }
            List<FieldViolation> violations = new ArrayList<>();
            String out = AddonTextSanitizer.normalizeAndValidate(
                    sb.toString(),
                    1,
                    20,
                    TextCharacterClass.UNICODE_LETTERS_MARKS_DIGITS_BASIC,
                    false,
                    "/fuzz",
                    violations);
            if (violations.isEmpty()) {
                assertThat(out).isNotNull();
                assertThat(Normalizer.isNormalized(out, Normalizer.Form.NFC)).isTrue();
                assertThat(AddonTextSanitizer.countGraphemes(out)).isBetween(1, 20);
                assertThat(out).doesNotContain("\u0000", "\n", "\u202E", "\u2066", "\u200B", "<", ">", "/");
            }
        }
    }

    @Test
    void numberValidationPreservesLeadingZerosAndRejectsJsonNumberCoercion() throws Exception {
        NumberAddonSchema fullRange = NumberAddonSchema.defaults();
        for (String valid : List.of("0", "00", "7", "07", "10", "99")) {
            List<FieldViolation> v = new ArrayList<>();
            String out = AddonInputPolicy.validateNumberString(valid, fullRange, "/val", v);
            assertThat(v).as("Expected valid number string '%s'", valid).isEmpty();
            assertThat(out).isEqualTo(valid);
        }

        for (String invalid : List.of("", "100", "-1", "1.5", " 7", "7 ", "7\n", "\u0967", "\uFF17", "AB")) {
            List<FieldViolation> v = new ArrayList<>();
            AddonInputPolicy.validateNumberString(invalid, fullRange, "/val", v);
            assertThat(v).as("Expected rejection for '%s'", invalid).isNotEmpty();
        }

        NumberAddonSchema twoDigitsOnly = new NumberAddonSchema(2, 2);
        List<FieldViolation> oneDigitV = new ArrayList<>();
        AddonInputPolicy.validateNumberString("7", twoDigitsOnly, "/val", oneDigitV);
        assertThat(oneDigitV).extracting(FieldViolation::code).containsExactly("INVALID_DIGIT_LENGTH");

        // Strict JSON deserialization forbids JSON number 7 -> "7" coercion
        UUID addonId = UUID.randomUUID();
        assertThatThrownBy(() -> jsonMapper.readValue(
                        "{\"addonId\":\"" + addonId + "\",\"inputValue\":7}", AddonSelectionInput.class))
                .isInstanceOf(JacksonException.class);

        AddonSelectionInput stringPreserved = jsonMapper.readValue(
                "{\"addonId\":\"" + addonId + "\",\"inputValue\":\"07\"}", AddonSelectionInput.class);
        assertThat(stringPreserved.inputValue()).isEqualTo("07");
    }

    @Test
    void schemaConstraintNarrowingPricingOverflowAndCanonicalHashBehaveDeterministically() {
        // Schema upper limit > 20 rejected
        List<FieldViolation> over20 = new ArrayList<>();
        AddonInputPolicy.resolveAndValidateDefinitionSchema(
                AddonType.TEXT,
                new TextAddonSchema(1, 21, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false),
                "/schema",
                over20);
        assertThat(over20).extracting(FieldViolation::code).contains("OUT_OF_RANGE");

        // Widening product override rejected
        TextAddonSchema defText = new TextAddonSchema(1, 12, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false);
        List<FieldViolation> widen = new ArrayList<>();
        AddonInputPolicy.validateBindingConstraints(
                defText,
                new ProductAddonConstraints(false, 15, TextCharacterClass.LATIN_ALPHANUMERIC_BASIC, null, null),
                "/c",
                widen);
        assertThat(widen).extracting(FieldViolation::code).contains("CONSTRAINT_WIDENING_FORBIDDEN");

        // Incompatible constraint rejected on NUMBER / COMPONENT
        List<FieldViolation> wrongType = new ArrayList<>();
        AddonInputPolicy.validateBindingConstraints(
                ComponentAddonSchema.INSTANCE,
                new ProductAddonConstraints(false, 10, null, null, null),
                "/c",
                wrongType);
        assertThat(wrongType).extracting(FieldViolation::code).containsExactly("INCOMPATIBLE_CONSTRAINT");

        // Monetary overflow rejected safely
        assertThatThrownBy(() ->
                        AddonInputPolicy.checkedAddMonetaryUnit(VariantInputPolicy.MAX_SAFE_JS_PAISE, 1L, "/price"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> AddonInputPolicy.checkedAddMonetaryUnit(Long.MAX_VALUE, 1L, "/price"))
                .isInstanceOf(CommerceOsException.class);

        // Negative price rejected
        List<FieldViolation> neg = new ArrayList<>();
        AddonInputPolicy.validatePricePaise(-10L, "/price", neg);
        assertThat(neg).extracting(FieldViolation::code).containsExactly("INVALID_PRICE");

        // Canonical hash: identical regardless of list order if caller sorts, distinguishes "07" vs "7"
        UUID a1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID a2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
        String hash07 = AddonInputPolicy.computeConfigurationHash(List.of(
                new CanonicalSelectionEntry(a1, AddonType.TEXT, "ROHIT", null),
                new CanonicalSelectionEntry(a2, AddonType.NUMBER, "07", null)));
        String hash7 = AddonInputPolicy.computeConfigurationHash(List.of(
                new CanonicalSelectionEntry(a1, AddonType.TEXT, "ROHIT", null),
                new CanonicalSelectionEntry(a2, AddonType.NUMBER, "7", null)));
        assertThat(hash07).isNotEqualTo(hash7);
        assertThat(hash07).hasSize(64);

        // Effective schema intersection never silently widens narrowed definition character class or digit bounds
        TextAddonSchema narrowedDef = new TextAddonSchema(1, 10, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, false);
        TextAddonSchema effectiveText = AddonInputPolicy.resolveEffectiveTextSchema(
                narrowedDef,
                new ProductAddonConstraints(false, 15, TextCharacterClass.LATIN_ALPHANUMERIC_BASIC, null, null));
        assertThat(effectiveText.maxGraphemes()).isEqualTo(10);
        assertThat(effectiveText.characterClass()).isEqualTo(TextCharacterClass.PRINT_LATIN_UPPER_DIGITS);

        NumberAddonSchema effectiveNum = AddonInputPolicy.resolveEffectiveNumberSchema(
                new NumberAddonSchema(1, 1), new ProductAddonConstraints(false, null, null, 2, null));
        assertThat(effectiveNum.minDigits()).isLessThanOrEqualTo(effectiveNum.maxDigits());
        assertThat(effectiveNum).isEqualTo(new NumberAddonSchema(1, 1));

        // Additional Unicode Cf format & non-ASCII space separators rejected pre/post NFC
        for (String extraForbidden : List.of("\u2003AB", "AB\u3000", "AB\u00ADCD", "AB\u2060CD")) {
            List<FieldViolation> ef = new ArrayList<>();
            AddonTextSanitizer.normalizeAndValidate(
                    extraForbidden, 1, 20, TextCharacterClass.UNICODE_LETTERS_MARKS_DIGITS_BASIC, false, "/v", ef);
            assertThat(ef).as("Expected rejection for %s", extraForbidden).isNotEmpty();
        }
    }
}
