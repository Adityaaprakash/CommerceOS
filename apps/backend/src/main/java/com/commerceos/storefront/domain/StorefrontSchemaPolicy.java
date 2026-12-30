package com.commerceos.storefront.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strictly validates storefront theme settings, page SEO/slug/body, and block section props.
 * Rejects arbitrary HTML/CSS/script injections, unsafe URL schemes, unknown raw styling fields,
 * and oversized JSON documents.
 */
public final class StorefrontSchemaPolicy {

    public static final int MAX_SETTINGS_BYTES = 65_536;
    public static final int MAX_SEO_BYTES = 16_384;
    public static final int MAX_SECTION_PROPS_BYTES = 32_768;
    public static final int MAX_SECTIONS_PER_PAGE = 12;
    public static final int MAX_NAV_ITEMS = 8;

    public static final Set<String> ALLOWED_PRESET_CODES = Set.of("EDITORIAL_DEFAULT", "MINIMAL_GRID", "WARM_CRAFT");
    public static final Set<String> ALLOWED_FONT_PRESETS = Set.of("GEIST", "INTER", "SYSTEM");
    public static final Set<String> ALLOWED_LAYOUT_PRESETS = Set.of("EDITORIAL", "COMPACT_GRID", "SHOWCASE");

    public static final Set<String> RESERVED_PAGE_SLUGS = Set.of(
            "home",
            "products",
            "collections",
            "cart",
            "checkout",
            "account",
            "auth",
            "track",
            "api",
            "pages",
            "robots",
            "sitemap",
            "storefront-theme",
            "dev",
            "admin",
            "merchant",
            "platform",
            "internal",
            "health",
            "actuator",
            "static",
            "assets",
            "search",
            "login",
            "logout",
            "signup",
            "register");

    private static final Pattern PRESET_CODE_PATTERN = Pattern.compile("^[A-Z0-9][A-Z0-9_-]{1,62}[A-Z0-9]$");
    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9]+(?:-[a-z0-9]+)*$");
    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<\\s*/?[a-zA-Z!][^>]*>");
    private static final Pattern INLINE_EVENT_PATTERN = Pattern.compile("(?i)\\bon[a-z]+\\s*=");
    private static final Pattern UNSAFE_URI_PATTERN = Pattern.compile("(?i)(javascript|data|vbscript|file)\\s*:");
    private static final Pattern CSS_INJECTION_PATTERN =
            Pattern.compile("(?i)(url\\s*\\(|expression\\s*\\(|@import|var\\s*\\(|--[a-z0-9_-]+\\s*:)");
    private static final Pattern CSS_DELIMITER_PATTERN = Pattern.compile("[;{}<>\\\\]");

    private static final Set<String> ANNOUNCEMENT_KEYS = Set.of("text", "href");
    private static final Set<String> HERO_KEYS = Set.of("heading", "subheading", "ctaLabel", "ctaHref");
    private static final Set<String> COLLECTION_AND_ARRIVAL_KEYS = Set.of("heading", "maxItems");
    private static final Set<String> TRUST_KEYS = Set.of("items");
    private static final Set<String> FOOTER_KEYS = Set.of("copyright");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private StorefrontSchemaPolicy() {}

    public static String normalizePresetCode(String presetCode) {
        String normalized = requirePlainText(presetCode, "presetCode", 3, 64).toUpperCase(Locale.ROOT);
        if (!PRESET_CODE_PATTERN.matcher(normalized).matches() || !ALLOWED_PRESET_CODES.contains(normalized)) {
            throw validationError("Unsupported storefront presetCode: " + normalized);
        }
        return normalized;
    }

    public static String normalizePageSlug(String slug) {
        if (slug == null) {
            throw validationError("Page slug must not be blank.");
        }
        String normalized = slug.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() < 2
                || normalized.length() > 160
                || !SLUG_PATTERN.matcher(normalized).matches()) {
            throw validationError("Page slug has invalid format.");
        }
        return normalized;
    }

    public static String requireNonReservedPageSlug(String slug) {
        String normalized = normalizePageSlug(slug);
        if (RESERVED_PAGE_SLUGS.contains(normalized)) {
            throw validationError("Page slug '" + normalized + "' is reserved for storefront system routes.");
        }
        return normalized;
    }

    public static ThemeSettings validateThemeSettings(ThemeSettings settings) {
        if (settings == null) {
            throw validationError("Theme settings must not be null.");
        }
        String brandName = requireThemePlainText(settings.brandName(), "brandName", 1, 120);
        String accentColor = requireHexColor(settings.accentColor(), "accentColor");
        String onAccentColor = requireHexColor(settings.onAccentColor(), "onAccentColor");
        String fontPreset = requireAllowedEnum(settings.fontPreset(), ALLOWED_FONT_PRESETS, "fontPreset");
        String layoutPreset = requireAllowedEnum(settings.layoutPreset(), ALLOWED_LAYOUT_PRESETS, "layoutPreset");

        if (settings.navigation().size() > MAX_NAV_ITEMS) {
            throw validationError("Navigation items exceed limit of " + MAX_NAV_ITEMS);
        }
        List<ThemeNavItem> sanitizedNav = new ArrayList<>(settings.navigation().size());
        for (ThemeNavItem item : settings.navigation()) {
            String label = requireThemePlainText(item.label(), "navigation.label", 1, 40);
            String href = requireSafeRelativePath(item.href(), "navigation.href");
            sanitizedNav.add(new ThemeNavItem(label, href));
        }

        String tagline = settings.footer().tagline() == null
                ? ""
                : sanitizeOptionalThemeText(settings.footer().tagline(), "footer.tagline", 160);
        ThemeFooterConfig sanitizedFooter =
                new ThemeFooterConfig(tagline, settings.footer().showPolicyLinks());

        ThemeSettings sanitized = new ThemeSettings(
                brandName,
                accentColor,
                onAccentColor,
                fontPreset,
                layoutPreset,
                sanitizedNav,
                sanitizedFooter,
                settings.logoMediaId());
        assertJsonByteLimit(sanitized, MAX_SETTINGS_BYTES, "settings");
        return sanitized;
    }

    private static String requireThemePlainText(String value, String fieldName, int minLen, int maxLen) {
        String cleaned = sanitizeOptionalThemeText(value, fieldName, maxLen);
        if (cleaned == null || cleaned.length() < minLen) {
            throw validationError(fieldName + " must have length between " + minLen + " and " + maxLen);
        }
        return cleaned;
    }

    private static String sanitizeOptionalThemeText(String value, String fieldName, int maxLen) {
        if (value == null) {
            return null;
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC);
        if (CSS_INJECTION_PATTERN.matcher(normalized).find()
                || CSS_DELIMITER_PATTERN.matcher(normalized).find()) {
            throw validationError(fieldName + " contains disallowed CSS or markup characters.");
        }
        return sanitizeOptionalText(normalized, fieldName, maxLen);
    }

    public static PageSeo validateSeo(PageSeo seo) {
        if (seo == null) {
            return new PageSeo(null, null);
        }
        String title = seo.title() == null ? null : sanitizeOptionalText(seo.title(), "seo.title", 120);
        String description =
                seo.description() == null ? null : sanitizeOptionalText(seo.description(), "seo.description", 320);
        PageSeo sanitized = new PageSeo(title, description);
        assertJsonByteLimit(sanitized, MAX_SEO_BYTES, "seo");
        return sanitized;
    }

    public static String sanitizeBodyText(String bodyText) {
        if (bodyText == null) {
            return null;
        }
        return sanitizeOptionalText(bodyText, "bodyText", 10_000);
    }

    public static Map<String, Object> validateSectionProps(PageSectionType type, Map<String, Object> props) {
        if (type == null || props == null) {
            throw validationError("Section type and props are required.");
        }
        Map<String, Object> sanitized = new LinkedHashMap<>();
        switch (type) {
            case ANNOUNCEMENT -> {
                assertOnlyAllowedKeys(props, ANNOUNCEMENT_KEYS, type.name());
                sanitized.put("text", requirePlainText(asString(props.get("text")), "text", 1, 200));
                if (props.containsKey("href") && props.get("href") != null) {
                    sanitized.put("href", requireSafeRelativePath(asString(props.get("href")), "href"));
                }
            }
            case HERO -> {
                assertOnlyAllowedKeys(props, HERO_KEYS, type.name());
                sanitized.put("heading", requirePlainText(asString(props.get("heading")), "heading", 1, 140));
                putOptionalText(props, sanitized, "subheading", 320);
                putOptionalText(props, sanitized, "ctaLabel", 48);
                if (props.containsKey("ctaHref") && props.get("ctaHref") != null) {
                    sanitized.put("ctaHref", requireSafeRelativePath(asString(props.get("ctaHref")), "ctaHref"));
                }
            }
            case FEATURED_COLLECTIONS, NEW_ARRIVALS -> {
                assertOnlyAllowedKeys(props, COLLECTION_AND_ARRIVAL_KEYS, type.name());
                sanitized.put("heading", requirePlainText(asString(props.get("heading")), "heading", 1, 100));
                sanitized.put("maxItems", requireBoundedInt(props.get("maxItems"), 1, 12, "maxItems"));
            }
            case TRUST_POLICY_STRIP -> {
                assertOnlyAllowedKeys(props, TRUST_KEYS, type.name());
                sanitized.put("items", requireStringList(props.get("items"), 6, 80, "items"));
            }
            case FOOTER -> {
                assertOnlyAllowedKeys(props, FOOTER_KEYS, type.name());
                sanitized.put("copyright", requirePlainText(asString(props.get("copyright")), "copyright", 1, 160));
            }
        }
        assertJsonByteLimit(sanitized, MAX_SECTION_PROPS_BYTES, "section.props");
        return Map.copyOf(sanitized);
    }

    public static void validateSections(List<PageSection> sections) {
        if (sections == null || sections.size() > MAX_SECTIONS_PER_PAGE) {
            throw validationError("Page sections exceed maximum of " + MAX_SECTIONS_PER_PAGE);
        }
        Set<Integer> positions = new LinkedHashSet<>();
        for (PageSection section : sections) {
            if (section.position() < 0) {
                throw validationError("Section position must be >= 0.");
            }
            if (!positions.add(section.position())) {
                throw validationError("Duplicate section position: " + section.position());
            }
            if (section.schemaVersion() < 1) {
                throw validationError("Section schemaVersion must be >= 1.");
            }
            validateSectionProps(section.type(), section.props());
        }
    }

    public static String requirePlainText(String value, String fieldName, int minLen, int maxLen) {
        String cleaned = sanitizeOptionalText(value, fieldName, maxLen);
        if (cleaned == null || cleaned.length() < minLen) {
            throw validationError(fieldName + " must have length between " + minLen + " and " + maxLen);
        }
        return cleaned;
    }

    public static String sanitizeOptionalText(String value, String fieldName, int maxLen) {
        if (value == null) {
            return null;
        }
        assertNoControlOrUnsafeMarkup(value, fieldName);
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw validationError(fieldName + " exceeds max length " + maxLen);
        }
        return trimmed;
    }

    public static String requireSafeRelativePath(String path, String fieldName) {
        if (path == null || path.isBlank()) {
            throw validationError(fieldName + " must not be blank.");
        }
        assertNoControlOrUnsafeMarkup(path, fieldName);
        String trimmed = path.trim();
        if (UNSAFE_URI_PATTERN.matcher(trimmed).find()
                || CSS_DELIMITER_PATTERN.matcher(trimmed).find()
                || trimmed.startsWith("//")
                || !trimmed.startsWith("/")) {
            throw validationError(fieldName + " must be a safe storefront relative path starting with '/'.");
        }
        if (trimmed.length() > 240) {
            throw validationError(fieldName + " exceeds max path length.");
        }
        return trimmed;
    }

    private static String requireHexColor(String color, String fieldName) {
        if (color == null || !HEX_COLOR_PATTERN.matcher(color.trim()).matches()) {
            throw validationError(fieldName + " must be a 6-digit hex color (e.g. #171717).");
        }
        return color.trim().toUpperCase(Locale.ROOT);
    }

    private static String requireAllowedEnum(String value, Set<String> allowed, String fieldName) {
        if (value == null || value.isBlank()) {
            throw validationError(fieldName + " is required.");
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw validationError("Unsupported " + fieldName + ": " + normalized);
        }
        return normalized;
    }

    private static void putOptionalText(
            Map<String, Object> source, Map<String, Object> target, String key, int maxLen) {
        if (source.containsKey(key) && source.get(key) != null) {
            String value = sanitizeOptionalText(asString(source.get(key)), key, maxLen);
            if (!value.isEmpty()) {
                target.put(key, value);
            }
        }
    }

    private static int requireBoundedInt(Object raw, int min, int max, String fieldName) {
        if (!(raw instanceof Number num)) {
            throw validationError(fieldName + " must be a number.");
        }
        double d = num.doubleValue();
        int value = num.intValue();
        if (d != value || value < min || value > max) {
            throw validationError(fieldName + " must be an integer between " + min + " and " + max);
        }
        return value;
    }

    private static List<String> requireStringList(Object raw, int maxItems, int maxItemLen, String fieldName) {
        if (!(raw instanceof List<?> list) || list.isEmpty() || list.size() > maxItems) {
            throw validationError(fieldName + " must contain between 1 and " + maxItems + " items.");
        }
        List<String> sanitized = new ArrayList<>(list.size());
        for (Object item : list) {
            sanitized.add(requirePlainText(asString(item), fieldName + "[]", 1, maxItemLen));
        }
        return List.copyOf(sanitized);
    }

    private static void assertOnlyAllowedKeys(Map<String, Object> props, Set<String> allowedKeys, String sectionType) {
        for (String key : props.keySet()) {
            if (!allowedKeys.contains(key)) {
                throw validationError("Unsupported prop '" + key + "' for section type " + sectionType);
            }
        }
    }

    private static String asString(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String str)) {
            throw validationError("Expected string value.");
        }
        return str;
    }

    private static void assertNoControlOrUnsafeMarkup(String value, String fieldName) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')
                    || Character.getType(c) == Character.FORMAT) {
                throw validationError(fieldName + " contains forbidden control or BiDi formatting characters.");
            }
        }
        if (HTML_TAG_PATTERN.matcher(value).find()
                || INLINE_EVENT_PATTERN.matcher(value).find()
                || UNSAFE_URI_PATTERN.matcher(value).find()
                || CSS_INJECTION_PATTERN.matcher(value).find()) {
            throw validationError(fieldName + " contains disallowed markup, CSS expression, or unsafe URI scheme.");
        }
    }

    private static void assertJsonByteLimit(Object value, int maxBytes, String fieldName) {
        try {
            byte[] encoded = JSON.writeValueAsBytes(value);
            if (encoded.length > maxBytes) {
                throw validationError(fieldName + " JSON exceeds maximum size of " + maxBytes + " bytes.");
            }
        } catch (JacksonException ex) {
            throw validationError("Unable to serialize " + fieldName + " as JSON.");
        }
        if (StandardCharsets.UTF_8.name().isEmpty()) {
            throw new IllegalStateException("Unreachable");
        }
    }

    private static CommerceOsException validationError(String message) {
        return CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, message);
    }
}
