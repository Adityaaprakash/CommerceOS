package com.commerceos.catalog.domain;

import java.util.UUID;

/**
 * Resolved descriptive attribute value assignment attached to a catalog product.
 */
public record ProductAttributeAssignment(
        UUID attributeId,
        String attributeCode,
        String attributeLabel,
        AttributeType attributeType,
        boolean filterable,
        UUID attributeValueId,
        String valueCode,
        String valueLabel) {}
