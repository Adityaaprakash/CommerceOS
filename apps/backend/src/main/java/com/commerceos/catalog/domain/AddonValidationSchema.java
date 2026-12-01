package com.commerceos.catalog.domain;

/**
 * Discriminated, strongly typed validation schema persisted in {@code addon_definitions.validation_schema}.
 * Never permits arbitrary regular expressions, client pricing scripts, or untyped keys.
 */
public sealed interface AddonValidationSchema
        permits AddonValidationSchema.TextAddonSchema,
                AddonValidationSchema.NumberAddonSchema,
                AddonValidationSchema.ComponentAddonSchema {

    int DEFAULT_MIN_TEXT_GRAPHEMES = 1;
    int DEFAULT_MAX_TEXT_GRAPHEMES = 20;
    int MAX_TEXT_GRAPHEMES = 20;
    int MIN_NUMBER_DIGITS = 1;
    int MAX_NUMBER_DIGITS = 2;

    AddonType type();

    record TextAddonSchema(int minGraphemes, int maxGraphemes, TextCharacterClass characterClass, boolean uppercaseFold)
            implements AddonValidationSchema {

        public static TextAddonSchema defaults() {
            return new TextAddonSchema(
                    DEFAULT_MIN_TEXT_GRAPHEMES,
                    DEFAULT_MAX_TEXT_GRAPHEMES,
                    TextCharacterClass.PRINT_LATIN_UPPER_DIGITS,
                    false);
        }

        @Override
        public AddonType type() {
            return AddonType.TEXT;
        }
    }

    record NumberAddonSchema(int minDigits, int maxDigits) implements AddonValidationSchema {

        public static NumberAddonSchema defaults() {
            return new NumberAddonSchema(MIN_NUMBER_DIGITS, MAX_NUMBER_DIGITS);
        }

        @Override
        public AddonType type() {
            return AddonType.NUMBER;
        }
    }

    record ComponentAddonSchema() implements AddonValidationSchema {

        public static final ComponentAddonSchema INSTANCE = new ComponentAddonSchema();

        @Override
        public AddonType type() {
            return AddonType.OPTION_COMPONENT;
        }
    }
}
