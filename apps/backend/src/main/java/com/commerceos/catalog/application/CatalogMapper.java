package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogDtos.MeasurementColumnDto;
import com.commerceos.catalog.application.CatalogDtos.MeasurementRowDto;
import com.commerceos.catalog.application.CatalogDtos.ProductResponse;
import com.commerceos.catalog.application.CatalogDtos.ProductSummaryResponse;
import com.commerceos.catalog.application.CatalogDtos.ResolvedSizeGuideDto;
import com.commerceos.catalog.application.CatalogDtos.SizeGuideMeasurementsDto;
import com.commerceos.catalog.application.CatalogDtos.SizeGuideOverrideDto;
import com.commerceos.catalog.application.CatalogDtos.SizeGuideResponse;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.SizeGuide;
import com.commerceos.catalog.domain.SizeGuideMeasurements;
import com.commerceos.catalog.domain.SizeGuideMeasurements.MeasurementColumn;
import com.commerceos.catalog.domain.SizeGuideMeasurements.MeasurementRow;
import com.commerceos.catalog.domain.SizeGuideOverride;
import com.commerceos.catalog.domain.SizeGuideOverride.ResolvedSizeGuide;

/**
 * Explicit compile-checked Java mappers between catalog domain models and HTTP DTOs (ADR-008).
 */
final class CatalogMapper {

    private CatalogMapper() {}

    static SizeGuideMeasurements toDomainMeasurements(SizeGuideMeasurementsDto dto) {
        if (dto == null) {
            return null;
        }
        return new SizeGuideMeasurements(
                dto.columns() == null
                        ? null
                        : dto.columns().stream()
                                .map(c -> c == null ? null : new MeasurementColumn(c.key(), c.label()))
                                .toList(),
                dto.rows() == null
                        ? null
                        : dto.rows().stream()
                                .map(r -> r == null ? null : new MeasurementRow(r.label(), r.values()))
                                .toList());
    }

    static SizeGuideMeasurementsDto toMeasurementsDto(SizeGuideMeasurements domain) {
        if (domain == null) {
            return null;
        }
        return new SizeGuideMeasurementsDto(
                domain.columns().stream()
                        .map(c -> new MeasurementColumnDto(c.key(), c.label()))
                        .toList(),
                domain.rows().stream()
                        .map(r -> new MeasurementRowDto(r.label(), r.values()))
                        .toList());
    }

    static SizeGuideOverride toDomainOverride(SizeGuideOverrideDto dto) {
        if (dto == null) {
            return null;
        }
        return new SizeGuideOverride(dto.unitDefault(), toDomainMeasurements(dto.measurements()), dto.fitNotes());
    }

    static SizeGuideOverrideDto toOverrideDto(SizeGuideOverride domain) {
        if (domain == null) {
            return null;
        }
        return new SizeGuideOverrideDto(
                domain.unitDefault(), toMeasurementsDto(domain.measurements()), domain.fitNotes());
    }

    static ResolvedSizeGuideDto toResolvedDto(ResolvedSizeGuide resolved) {
        if (resolved == null) {
            return null;
        }
        return new ResolvedSizeGuideDto(
                resolved.unitDefault(), toMeasurementsDto(resolved.measurements()), resolved.fitNotes());
    }

    static SizeGuideResponse toSizeGuideResponse(SizeGuide guide) {
        return new SizeGuideResponse(
                guide.id(),
                guide.code(),
                guide.title(),
                guide.unitDefault(),
                toMeasurementsDto(guide.measurements()),
                guide.fitNotes(),
                guide.active(),
                guide.version(),
                guide.createdAt(),
                guide.updatedAt());
    }

    static ProductResponse toProductResponse(Product product, SizeGuide referencedTemplate) {
        ResolvedSizeGuide resolved = SizeGuideOverride.resolve(referencedTemplate, product.sizeGuideOverride());
        return new ProductResponse(
                product.id(),
                product.title(),
                product.slug(),
                product.description(),
                product.status(),
                product.taxClass(),
                product.hsnCode(),
                product.countryOfOrigin(),
                product.codAllowed(),
                product.sizeGuideId(),
                toOverrideDto(product.sizeGuideOverride()),
                toResolvedDto(resolved),
                product.publishedAt(),
                product.version(),
                product.createdAt(),
                product.updatedAt());
    }

    static ProductSummaryResponse toProductSummary(Product product) {
        return new ProductSummaryResponse(
                product.id(),
                product.title(),
                product.slug(),
                product.status(),
                product.taxClass(),
                product.hsnCode(),
                product.countryOfOrigin(),
                product.codAllowed(),
                product.sizeGuideId(),
                product.sizeGuideOverride() != null,
                product.publishedAt(),
                product.version(),
                product.createdAt(),
                product.updatedAt());
    }
}
