package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.catalog.domain.CatalogInputPolicy;
import com.commerceos.catalog.domain.MeasurementUnit;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductPublicationReadiness.ReadinessEvidence;
import com.commerceos.catalog.domain.ProductPublicationValidator;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.catalog.domain.SizeGuide;
import com.commerceos.catalog.domain.SizeGuideMeasurements;
import com.commerceos.catalog.domain.SizeGuideMeasurements.MeasurementColumn;
import com.commerceos.catalog.domain.SizeGuideMeasurements.MeasurementRow;
import com.commerceos.catalog.domain.SizeGuideOverride;
import com.commerceos.catalog.domain.SizeGuideOverride.ResolvedSizeGuide;
import com.commerceos.catalog.internal.config.CatalogProperties;
import com.commerceos.catalog.internal.config.CatalogStartupValidator;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class CatalogDomainAndValidationUnitTests {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-01T06:00:00Z");

    @Test
    void slugNormalizationAndRejectionPolicyEnforcesCanonicalSafeSlugs() {
        List<FieldViolation> validViolations = new ArrayList<>();
        assertThat(CatalogInputPolicy.normalizeSlug("  Kitroom-Home-26  ", "/slug", validViolations))
                .isEqualTo("kitroom-home-26");
        assertThat(CatalogInputPolicy.normalizeSlug("ab", "/slug", validViolations))
                .isEqualTo("ab");
        assertThat(validViolations).isEmpty();

        List<String> invalidSlugs = List.of(
                "",
                " ",
                "a",
                "x".repeat(161),
                "../secret",
                "foo/bar",
                "foo%20bar",
                "foo bar",
                "-leading",
                "trailing-",
                "double--hyphen",
                "café-mug");
        for (String bad : invalidSlugs) {
            List<FieldViolation> v = new ArrayList<>();
            CatalogInputPolicy.normalizeSlug(bad, "/slug", v);
            assertThat(v).as("Expected slug rejection for: %s", bad).isNotEmpty();
        }
    }

    @Test
    void textHsnAndCountryValidationPreserveUnicodeAndLeadingZerosWhileRejectingControls() {
        List<FieldViolation> ok = new ArrayList<>();
        String title = CatalogInputPolicy.normalizeSingleLineText(
                "  Handloom Kurta — कॉटन 100%  ", "/title", "Title", 200, true, ok);
        String desc = CatalogInputPolicy.normalizeMultiLineText(
                "Line 1\r\nLine 2\tTabbed", "/description", "Description", 10_000, ok);
        String hsn = CatalogInputPolicy.normalizeHsnCode(" 01012100 ", "/hsnCode", ok);
        String country = CatalogInputPolicy.normalizeCountryOfOrigin(" jp ", "/countryOfOrigin", ok);

        assertThat(ok).isEmpty();
        assertThat(title).isEqualTo("Handloom Kurta — कॉटन 100%");
        assertThat(desc).isEqualTo("Line 1\nLine 2\tTabbed");
        assertThat(hsn).isEqualTo("01012100");
        assertThat(country).isEqualTo("JP");

        List<FieldViolation> bad = new ArrayList<>();
        CatalogInputPolicy.normalizeSingleLineText("Bad\u202ETitle", "/title", "Title", 200, true, bad);
        CatalogInputPolicy.normalizeMultiLineText("Null\u0000Byte", "/description", "Description", 10_000, bad);
        CatalogInputPolicy.normalizeHsnCode("123", "/hsnCode", bad);
        CatalogInputPolicy.normalizeHsnCode("6109A0", "/hsnCode", bad);
        CatalogInputPolicy.normalizeCountryOfOrigin("ZZ", "/countryOfOrigin", bad);
        CatalogInputPolicy.normalizeCountryOfOrigin("IND", "/countryOfOrigin", bad);
        assertThat(bad).hasSize(6);
    }

    @Test
    void measurementUnitConversionUsesExactBigDecimalWithoutCumulativeDrift() {
        BigDecimal inches = new BigDecimal("10.00");
        BigDecimal cm = MeasurementUnit.IN.convertTo(inches, MeasurementUnit.CM);
        assertThat(cm).isEqualByComparingTo("25.40");
        assertThat(MeasurementUnit.CM.convertTo(cm, MeasurementUnit.IN)).isEqualByComparingTo("10.00");
        assertThat(MeasurementUnit.CM.convertTo(new BigDecimal("94"), MeasurementUnit.CM))
                .isEqualByComparingTo("94");
    }

    @Test
    void sizeGuideMeasurementsValidateDomainNeutralSchemaAndRejectMalformedStructures() {
        List<FieldViolation> ok = new ArrayList<>();
        SizeGuideMeasurements ceramicPlanter = SizeGuideMeasurements.normalizeAndValidate(
                new SizeGuideMeasurements(
                        List.of(
                                new MeasurementColumn("rim_diameter", "Rim Diameter"),
                                new MeasurementColumn("height", "Height")),
                        List.of(
                                new MeasurementRow(
                                        "12-cm Pot",
                                        Map.of(
                                                "rim_diameter", new BigDecimal("12.5"),
                                                "height", new BigDecimal("11.0"))),
                                new MeasurementRow(
                                        "18-cm Pot",
                                        Map.of(
                                                "rim_diameter", new BigDecimal("18.0"),
                                                "height", new BigDecimal("16.5"))))),
                "/measurements",
                ok);
        assertThat(ok).isEmpty();
        assertThat(ceramicPlanter.rows()).hasSize(2);

        // Duplicate column key
        List<FieldViolation> dupCol = new ArrayList<>();
        SizeGuideMeasurements.normalizeAndValidate(
                new SizeGuideMeasurements(
                        List.of(new MeasurementColumn("w", "W1"), new MeasurementColumn("W", "W2")),
                        List.of(new MeasurementRow("One", Map.of("w", BigDecimal.TEN)))),
                "/measurements",
                dupCol);
        assertThat(dupCol).anyMatch(v -> "DUPLICATE_COLUMN".equals(v.code()));

        // Case-insensitive duplicate row label
        List<FieldViolation> dupRow = new ArrayList<>();
        SizeGuideMeasurements.normalizeAndValidate(
                new SizeGuideMeasurements(
                        List.of(new MeasurementColumn("w", "Width")),
                        List.of(
                                new MeasurementRow("Small", Map.of("w", BigDecimal.TEN)),
                                new MeasurementRow(" small ", Map.of("w", BigDecimal.ONE)))),
                "/measurements",
                dupRow);
        assertThat(dupRow).anyMatch(v -> "DUPLICATE_ROW_LABEL".equals(v.code()));

        // Missing value + unknown column + negative value
        List<FieldViolation> badVals = new ArrayList<>();
        SizeGuideMeasurements.normalizeAndValidate(
                new SizeGuideMeasurements(
                        List.of(new MeasurementColumn("w", "Width"), new MeasurementColumn("h", "Height")),
                        List.of(new MeasurementRow("One", Map.of("w", new BigDecimal("-1"), "x", BigDecimal.ONE)))),
                "/measurements",
                badVals);
        assertThat(badVals)
                .extracting(FieldViolation::code)
                .contains("INVALID_MEASUREMENT_VALUE", "UNKNOWN_COLUMN_KEY", "MISSING_MEASUREMENT_VALUE");

        // Oversized columns (> 20)
        List<MeasurementColumn> tooManyCols = new ArrayList<>();
        Map<String, BigDecimal> vals = new LinkedHashMap<>();
        for (int i = 0; i < 21; i++) {
            tooManyCols.add(new MeasurementColumn("c" + i, "Col " + i));
            vals.put("c" + i, BigDecimal.ONE);
        }
        List<FieldViolation> maxCol = new ArrayList<>();
        SizeGuideMeasurements.normalizeAndValidate(
                new SizeGuideMeasurements(tooManyCols, List.of(new MeasurementRow("R1", vals))),
                "/measurements",
                maxCol);
        assertThat(maxCol).anyMatch(v -> "MAX_ITEMS".equals(v.code()));
    }

    @Test
    void sizeGuideOverrideValidationAndDeterministicResolution() {
        SizeGuide template = new SizeGuide(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "ceramic-pots",
                "Ceramic Pots",
                MeasurementUnit.CM,
                new SizeGuideMeasurements(
                        List.of(new MeasurementColumn("width", "Width")),
                        List.of(new MeasurementRow("Std", Map.of("width", new BigDecimal("15"))))),
                "Handmade tolerance +/- 3mm.",
                true,
                1L,
                FIXED_NOW,
                FIXED_NOW);

        // Partial override on template (fitNotes only)
        List<FieldViolation> partialOk = new ArrayList<>();
        SizeGuideOverride fitOnly = SizeGuideOverride.normalizeAndValidate(
                new SizeGuideOverride(null, null, "Kiln batch B fits slightly wider."),
                true,
                "/sizeGuideOverride",
                partialOk);
        assertThat(partialOk).isEmpty();
        ResolvedSizeGuide resolved = SizeGuideOverride.resolve(template, fitOnly);
        assertThat(resolved.unitDefault()).isEqualTo(MeasurementUnit.CM);
        assertThat(resolved.measurements()).isEqualTo(template.measurements());
        assertThat(resolved.fitNotes()).isEqualTo("Kiln batch B fits slightly wider.");

        // Standalone override without template requires unitDefault and measurements
        List<FieldViolation> incompleteStandalone = new ArrayList<>();
        SizeGuideOverride.normalizeAndValidate(
                new SizeGuideOverride(null, null, "Only notes"), false, "/sizeGuideOverride", incompleteStandalone);
        assertThat(incompleteStandalone).anyMatch(v -> "INCOMPLETE_STANDALONE_OVERRIDE".equals(v.code()));

        // Empty override rejected
        List<FieldViolation> emptyOverride = new ArrayList<>();
        SizeGuideOverride.normalizeAndValidate(
                new SizeGuideOverride(null, null, "   "), true, "/sizeGuideOverride", emptyOverride);
        assertThat(emptyOverride).anyMatch(v -> "EMPTY_OVERRIDE".equals(v.code()));

        // Unit-only override CM -> IN dynamically converts inherited measurements (100 CM -> 39.37 IN)
        // without corrupting or re-interpreting the template's persisted 100 CM values.
        SizeGuide hundredCmTemplate = new SizeGuide(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "chest-cm",
                "Chest Chart",
                MeasurementUnit.CM,
                new SizeGuideMeasurements(
                        List.of(new MeasurementColumn("chest", "Chest")),
                        List.of(new MeasurementRow("Large", Map.of("chest", new BigDecimal("100"))))),
                "Measured flat",
                true,
                1L,
                FIXED_NOW,
                FIXED_NOW);
        List<FieldViolation> unitOnlyViolations = new ArrayList<>();
        SizeGuideOverride unitOnlyOverride = SizeGuideOverride.normalizeAndValidate(
                new SizeGuideOverride(MeasurementUnit.IN, null, null), true, "/sizeGuideOverride", unitOnlyViolations);
        assertThat(unitOnlyViolations).isEmpty();
        ResolvedSizeGuide converted = SizeGuideOverride.resolve(hundredCmTemplate, unitOnlyOverride);
        assertThat(converted.unitDefault()).isEqualTo(MeasurementUnit.IN);
        assertThat(converted.measurements().rows().getFirst().values().get("chest"))
                .isEqualByComparingTo("39.37");
        assertThat(hundredCmTemplate.measurements().rows().getFirst().values().get("chest"))
                .isEqualByComparingTo("100");

        // Supplying measurements without unitDefault on a template override is rejected to keep unit explicit.
        List<FieldViolation> missingUnitWithTable = new ArrayList<>();
        SizeGuideOverride.normalizeAndValidate(
                new SizeGuideOverride(
                        null,
                        new SizeGuideMeasurements(
                                List.of(new MeasurementColumn("chest", "Chest")),
                                List.of(new MeasurementRow("Large", Map.of("chest", new BigDecimal("100"))))),
                        null),
                true,
                "/sizeGuideOverride",
                missingUnitWithTable);
        assertThat(missingUnitWithTable).anyMatch(v -> "UNIT_REQUIRED_FOR_MEASUREMENTS".equals(v.code()));
    }

    @Test
    void cursorStartupValidationFailsClosedInProdAndCodecValidatesAcrossSharedInstances() {
        MockEnvironment prodEnv = new MockEnvironment().withProperty("ignored", "1");
        prodEnv.setActiveProfiles("prod");
        MockEnvironment localEnv = new MockEnvironment();
        localEnv.setActiveProfiles("local");

        assertThatThrownBy(() ->
                        new CatalogStartupValidator(new CatalogProperties(false, ""), prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cursor-hmac-key");

        String shortKey = Base64.getEncoder().encodeToString("too-short".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new CatalogStartupValidator(new CatalogProperties(false, shortKey), prodEnv)
                        .afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");

        byte[] rawKey = new byte[32];
        new SecureRandom().nextBytes(rawKey);
        String validKey = Base64.getEncoder().encodeToString(rawKey);

        assertThatThrownBy(() -> new CatalogStartupValidator(new CatalogProperties(true, validKey), prodEnv)
                        .afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("seed-demo-catalog");

        new CatalogStartupValidator(new CatalogProperties(false, validKey), prodEnv).afterPropertiesSet();
        new CatalogStartupValidator(new CatalogProperties(false, ""), localEnv).afterPropertiesSet();

        assertThatThrownBy(() -> new CatalogCursorCodec(null, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cursor-hmac-key");

        // Multi-instance production validation: node A encodes, node B with identical key decodes.
        CatalogCursorCodec nodeA = new CatalogCursorCodec(validKey, true);
        CatalogCursorCodec nodeB = new CatalogCursorCodec(validKey, true);
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID rowId = UUID.randomUUID();
        String cursor = nodeA.encode(tenantA, "PRODUCTS", "status=DRAFT", FIXED_NOW, rowId);

        CatalogCursorCodec.DecodedCursor decoded = nodeB.decodeAndVerify(cursor, tenantA, "PRODUCTS", "status=DRAFT");
        assertThat(decoded.createdAt()).isEqualTo(FIXED_NOW);
        assertThat(decoded.id()).isEqualTo(rowId);

        // Adversarial cursor inputs rejected cleanly (400 BAD_REQUEST)
        assertThatThrownBy(() -> nodeB.decodeAndVerify(cursor, tenantB, "PRODUCTS", "status=DRAFT"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> nodeB.decodeAndVerify(cursor, tenantA, "SIZE_GUIDES", "status=DRAFT"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> nodeB.decodeAndVerify(cursor, tenantA, "PRODUCTS", "status=PUBLISHED"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> nodeB.decodeAndVerify("not!base64.sig", tenantA, "PRODUCTS", "status=DRAFT"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> nodeB.decodeAndVerify("a".repeat(600), tenantA, "PRODUCTS", "status=DRAFT"))
                .isInstanceOf(CommerceOsException.class);
        String badTimePayload = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                        ("PRODUCTS|" + tenantA + "|status=DRAFT|not-a-ts|0|" + rowId).getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> nodeB.decodeAndVerify(badTimePayload + ".abc", tenantA, "PRODUCTS", "status=DRAFT"))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void publicationValidatorEnforcesMetadataTaxPolicyReadinessAndTenantStatus() {
        UUID tenantId = UUID.randomUUID();
        UUID guideId = UUID.randomUUID();
        SizeGuide activeGuide = new SizeGuide(
                guideId,
                tenantId,
                "enclosure-dims",
                "Enclosure Dimensions",
                MeasurementUnit.CM,
                new SizeGuideMeasurements(
                        List.of(new MeasurementColumn("depth", "Depth")),
                        List.of(new MeasurementRow("1U", Map.of("depth", new BigDecimal("45"))))),
                null,
                true,
                1L,
                FIXED_NOW,
                FIXED_NOW);

        Product complete = new Product(
                UUID.randomUUID(),
                tenantId,
                "Rackmount Enclosure",
                "rackmount-enclosure",
                "Powder-coated steel chassis",
                ProductStatus.DRAFT,
                ProductTaxClass.STANDARD,
                "85381010",
                "DE",
                true,
                guideId,
                null,
                null,
                1L,
                FIXED_NOW,
                FIXED_NOW);

        // Fails closed when readiness unavailable (Phase 3B dependency)
        assertThatThrownBy(() -> ProductPublicationValidator.validateForPublish(
                        complete,
                        TenantStatus.ACTIVE,
                        GstRegistrationType.REGULAR,
                        activeGuide,
                        ReadinessEvidence.unavailable()))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> {
                    CommerceOsException cex = (CommerceOsException) ex;
                    assertThat(cex.errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED);
                    assertThat(cex.violations())
                            .extracting(FieldViolation::code)
                            .containsExactlyInAnyOrder("ACTIVE_VARIANT_REQUIRED", "APPROVED_IMAGE_ALT_TEXT_REQUIRED");
                });

        // Passes when test readiness fixture provides SKU + price + weight + safe image
        ProductPublicationValidator.validateForPublish(
                complete, TenantStatus.ACTIVE, GstRegistrationType.REGULAR, activeGuide, ReadinessEvidence.ready());

        // REGULAR GST requires HSN code; UNREGISTERED allows null HSN code
        Product withoutHsnOrOrigin = new Product(
                UUID.randomUUID(),
                tenantId,
                "Unfinished Draft",
                "unfinished-draft",
                null,
                ProductStatus.DRAFT,
                null,
                null,
                null,
                false,
                null,
                null,
                null,
                1L,
                FIXED_NOW,
                FIXED_NOW);
        assertThatThrownBy(() -> ProductPublicationValidator.validateForPublish(
                        withoutHsnOrOrigin,
                        TenantStatus.ACTIVE,
                        GstRegistrationType.REGULAR,
                        null,
                        ReadinessEvidence.ready()))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).violations())
                        .extracting(FieldViolation::pointer)
                        .containsExactlyInAnyOrder("/taxClass", "/countryOfOrigin", "/hsnCode"));

        Product noHsnWithOrigin = new Product(
                UUID.randomUUID(),
                tenantId,
                "Craft Soap",
                "craft-soap",
                null,
                ProductStatus.DRAFT,
                ProductTaxClass.EXEMPT,
                null,
                "IN",
                false,
                null,
                null,
                null,
                1L,
                FIXED_NOW,
                FIXED_NOW);
        ProductPublicationValidator.validateForPublish(
                noHsnWithOrigin,
                TenantStatus.ACTIVE,
                GstRegistrationType.UNREGISTERED,
                null,
                ReadinessEvidence.ready());

        // RESTRICTED tenant blocked from publishing
        assertThatThrownBy(() -> ProductPublicationValidator.validateForPublish(
                        complete,
                        TenantStatus.RESTRICTED,
                        GstRegistrationType.REGULAR,
                        activeGuide,
                        ReadinessEvidence.ready()))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.FORBIDDEN));

        // Inactive size guide blocks initial publish, while published update preserving unchanged guide is permitted
        SizeGuide inactiveGuide = new SizeGuide(
                guideId,
                tenantId,
                activeGuide.code(),
                activeGuide.title(),
                activeGuide.unitDefault(),
                activeGuide.measurements(),
                activeGuide.fitNotes(),
                false,
                2L,
                FIXED_NOW,
                FIXED_NOW);
        assertThatThrownBy(() -> ProductPublicationValidator.validateForPublish(
                        complete,
                        TenantStatus.ACTIVE,
                        GstRegistrationType.REGULAR,
                        inactiveGuide,
                        ReadinessEvidence.ready()))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).violations())
                        .anyMatch(v -> "SIZE_GUIDE_INACTIVE".equals(v.code())));

        ProductPublicationValidator.validatePublishedUpdate(
                complete, GstRegistrationType.REGULAR, inactiveGuide, false, ReadinessEvidence.ready());
    }
}
