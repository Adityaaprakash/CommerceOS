package com.commerceos.catalog.domain;

import com.commerceos.shared.error.FieldViolation;
import java.util.List;

/**
 * Validation limits and normalization helpers for categories, collections, and catalog assignments.
 */
public final class CategoryInputPolicy {

    public static final int MAX_TITLE_LENGTH = 160;
    public static final int MAX_TREE_DEPTH = 10;
    public static final int MAX_CATEGORIES_PER_PRODUCT = 20;
    public static final int MAX_COLLECTION_TITLE_LENGTH = 200;
    public static final int MAX_COLLECTION_DESCRIPTION_LENGTH = 2000;
    public static final int MAX_PRODUCTS_PER_COLLECTION = 200;
    public static final int MAX_SEARCH_QUERY_LENGTH = 120;
    public static final int MIN_SUGGESTION_QUERY_LENGTH = 2;
    public static final int MAX_SUGGESTION_QUERY_LENGTH = 80;
    public static final int MAX_SEARCH_TOKENS = 8;
    public static final int MAX_FILTER_ATTRIBUTES = 10;
    public static final int MAX_TOTAL_FILTER_VALUES = 20;

    private CategoryInputPolicy() {}

    public static String normalizeCategoryTitle(String raw, String pointer, List<FieldViolation> violations) {
        return CatalogInputPolicy.normalizeSingleLineText(
                raw, pointer, "Category title", MAX_TITLE_LENGTH, true, violations);
    }

    public static String normalizeCategorySlug(String raw, String pointer, List<FieldViolation> violations) {
        return CatalogInputPolicy.normalizeSlug(raw, pointer, "Category slug", violations);
    }

    public static String normalizeCollectionTitle(String raw, String pointer, List<FieldViolation> violations) {
        return CatalogInputPolicy.normalizeSingleLineText(
                raw, pointer, "Collection title", MAX_COLLECTION_TITLE_LENGTH, true, violations);
    }

    public static String normalizeCollectionSlug(String raw, String pointer, List<FieldViolation> violations) {
        return CatalogInputPolicy.normalizeSlug(raw, pointer, "Collection slug", violations);
    }

    public static String normalizeCollectionDescription(String raw, String pointer, List<FieldViolation> violations) {
        return CatalogInputPolicy.normalizeMultiLineText(
                raw, pointer, "Collection description", MAX_COLLECTION_DESCRIPTION_LENGTH, violations);
    }
}
