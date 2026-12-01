package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonDefinitionResponse;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonValidationSchemaDto;
import com.commerceos.catalog.application.CatalogAddonDtos.ProductAddonBindingResponse;
import com.commerceos.catalog.application.CatalogAddonDtos.ProductAddonConstraintsDto;
import com.commerceos.catalog.domain.AddonDefinition;
import com.commerceos.catalog.domain.AddonInputPolicy;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.AddonValidationSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.ComponentAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.NumberAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.TextAddonSchema;
import com.commerceos.catalog.domain.ProductAddonBinding;
import com.commerceos.catalog.domain.ProductAddonConstraints;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.domain.TextCharacterClass;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository.BoundAddonDetail;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import java.util.List;
import java.util.UUID;

/**
 * Explicit Java conversions and structured schema validation helpers for add-on definitions
 * and product bindings. Avoids reflection and untyped JSON maps.
 */
final class CatalogAddonMapper {

    private CatalogAddonMapper() {}

    static AddonValidationSchema parseSchemaDto(
            AddonType type, AddonValidationSchemaDto dto, String pointer, List<FieldViolation> violations) {
        if (dto == null) {
            return AddonInputPolicy.resolveAndValidateDefinitionSchema(type, null, pointer, violations);
        }
        return switch (type) {
            case TEXT -> parseTextSchemaDto(dto, pointer, violations);
            case NUMBER -> parseNumberSchemaDto(dto, pointer, violations);
            case OPTION_COMPONENT -> parseComponentSchemaDto(dto, pointer, violations);
        };
    }

    static ProductAddonConstraints parseConstraintsDto(ProductAddonConstraintsDto dto) {
        if (dto == null) {
            return ProductAddonConstraints.none();
        }
        return new ProductAddonConstraints(
                Boolean.TRUE.equals(dto.required()),
                dto.maxGraphemesOverride(),
                dto.characterClassOverride(),
                dto.minDigitsOverride(),
                dto.maxDigitsOverride());
    }

    static AddonDefinitionResponse toResponse(AddonDefinition def, String componentSku) {
        return new AddonDefinitionResponse(
                def.id(),
                def.code(),
                def.type(),
                def.label(),
                def.pricePaise(),
                def.currency(),
                toSchemaDto(def.validationSchema()),
                def.componentVariantId(),
                componentSku,
                def.active(),
                def.version(),
                def.createdAt(),
                def.updatedAt());
    }

    static AddonValidationSchemaDto toSchemaDto(AddonValidationSchema schema) {
        return switch (schema) {
            case TextAddonSchema text ->
                new AddonValidationSchemaDto(
                        text.minGraphemes(),
                        text.maxGraphemes(),
                        text.characterClass(),
                        text.uppercaseFold(),
                        null,
                        null);
            case NumberAddonSchema num ->
                new AddonValidationSchemaDto(null, null, null, null, num.minDigits(), num.maxDigits());
            case ComponentAddonSchema ignored -> new AddonValidationSchemaDto(null, null, null, null, null, null);
        };
    }

    static ProductAddonConstraintsDto toConstraintsDto(ProductAddonConstraints c) {
        return new ProductAddonConstraintsDto(
                c.required(),
                c.maxGraphemesOverride(),
                c.characterClassOverride(),
                c.minDigitsOverride(),
                c.maxDigitsOverride());
    }

    static ProductAddonBindingResponse toBindingResponse(BoundAddonDetail detail) {
        ProductAddonBinding b = detail.binding();
        AddonDefinition d = detail.definition();
        return new ProductAddonBindingResponse(
                b.id(),
                d.id(),
                d.code(),
                d.type(),
                d.label(),
                d.pricePaise(),
                d.currency(),
                d.active(),
                d.componentVariantId(),
                detail.componentSku(),
                isComponentAvailable(detail),
                toConstraintsDto(b.constraints()),
                b.position());
    }

    static boolean isVariantEligibleForComponent(ProductVariant v, ProductStatus parentStatus) {
        return v != null
                && v.active()
                && Money.INR.equals(v.currency())
                && v.weightG() > 0
                && v.pricePaise() >= 0L
                && parentStatus != null
                && parentStatus != ProductStatus.ARCHIVED;
    }

    static boolean isComponentAvailable(BoundAddonDetail detail) {
        if (detail.definition().type() != AddonType.OPTION_COMPONENT) {
            return true;
        }
        return detail.componentProductId() != null
                && !detail.componentProductId().equals(detail.binding().productId())
                && detail.componentVariantActive()
                && Money.INR.equals(detail.componentCurrency())
                && detail.componentWeightG() > 0
                && detail.componentPricePaise() >= 0L
                && detail.componentProductStatus() != null
                && detail.componentProductStatus() != ProductStatus.ARCHIVED;
    }

    static String resolveEffectiveComponentSku(UUID componentVariantId, BoundAddonDetail detail) {
        return componentVariantId == null ? null : detail.componentSku();
    }

    private static AddonValidationSchema parseTextSchemaDto(
            AddonValidationSchemaDto dto, String pointer, List<FieldViolation> violations) {
        if (dto.minDigits() != null || dto.maxDigits() != null) {
            violations.add(new FieldViolation(
                    pointer, "Digit fields are not permitted for TEXT add-ons.", "INCOMPATIBLE_SCHEMA_FIELD"));
        }
        int minG = dto.minGraphemes() != null ? dto.minGraphemes() : AddonValidationSchema.DEFAULT_MIN_TEXT_GRAPHEMES;
        int maxG = dto.maxGraphemes() != null ? dto.maxGraphemes() : AddonValidationSchema.DEFAULT_MAX_TEXT_GRAPHEMES;
        TextCharacterClass cc =
                dto.characterClass() != null ? dto.characterClass() : TextCharacterClass.PRINT_LATIN_UPPER_DIGITS;
        boolean fold = Boolean.TRUE.equals(dto.uppercaseFold());
        return AddonInputPolicy.resolveAndValidateDefinitionSchema(
                AddonType.TEXT, new TextAddonSchema(minG, maxG, cc, fold), pointer, violations);
    }

    private static AddonValidationSchema parseNumberSchemaDto(
            AddonValidationSchemaDto dto, String pointer, List<FieldViolation> violations) {
        if (dto.minGraphemes() != null
                || dto.maxGraphemes() != null
                || dto.characterClass() != null
                || dto.uppercaseFold() != null) {
            violations.add(new FieldViolation(
                    pointer, "TEXT schema fields are not permitted for NUMBER add-ons.", "INCOMPATIBLE_SCHEMA_FIELD"));
        }
        int minD = dto.minDigits() != null ? dto.minDigits() : AddonValidationSchema.MIN_NUMBER_DIGITS;
        int maxD = dto.maxDigits() != null ? dto.maxDigits() : AddonValidationSchema.MAX_NUMBER_DIGITS;
        return AddonInputPolicy.resolveAndValidateDefinitionSchema(
                AddonType.NUMBER, new NumberAddonSchema(minD, maxD), pointer, violations);
    }

    private static AddonValidationSchema parseComponentSchemaDto(
            AddonValidationSchemaDto dto, String pointer, List<FieldViolation> violations) {
        if (dto.minGraphemes() != null
                || dto.maxGraphemes() != null
                || dto.characterClass() != null
                || dto.uppercaseFold() != null
                || dto.minDigits() != null
                || dto.maxDigits() != null) {
            violations.add(new FieldViolation(
                    pointer,
                    "TEXT/NUMBER schema fields are not permitted for OPTION_COMPONENT add-ons.",
                    "INCOMPATIBLE_SCHEMA_FIELD"));
        }
        return ComponentAddonSchema.INSTANCE;
    }
}
