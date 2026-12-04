package com.commerceos.checkout.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.tenancy.application.IndiaStateCode;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.TenantTaxSettings;
import java.util.List;
import java.util.Objects;

/**
 * Authoritative v1 India GST Place-of-Supply classifier using trusted merchant registration
 * settings, active stock-location origin state, and destination state.
 */
public final class PlaceOfSupplyPolicy {

    private PlaceOfSupplyPolicy() {}

    public enum SupplyType {
        INTRA_STATE,
        INTER_STATE,
        NOT_APPLICABLE
    }

    public enum StateTaxComponentType {
        NONE,
        SGST,
        UTGST
    }

    public record PlaceOfSupplyOutcome(
            SupplyType supplyType,
            StateTaxComponentType stateComponentType,
            String originGstStateCode,
            String destinationGstStateCode,
            boolean destinationResolved,
            boolean estimated) {}

    public static PlaceOfSupplyOutcome determine(
            TenantTaxSettings taxSettings,
            String originStateCode,
            String destinationStateCode,
            boolean requireDestination) {
        Objects.requireNonNull(taxSettings, "taxSettings must not be null");
        GstRegistrationType mode = taxSettings.gstRegistrationType();
        if (mode == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.TAX_CONFIGURATION_MISSING, "Tenant GST registration type is missing.");
        }
        if (mode == GstRegistrationType.UNREGISTERED) {
            return handleUnregistered(destinationStateCode, requireDestination);
        }
        IndiaStateCode origin = requireOriginAndRegistrationConsistency(taxSettings, originStateCode);
        if (mode == GstRegistrationType.COMPOSITION) {
            return handleComposition(origin, destinationStateCode, requireDestination);
        }
        return handleRegular(origin, destinationStateCode, requireDestination);
    }

    private static PlaceOfSupplyOutcome handleUnregistered(String destinationStateCode, boolean requireDestination) {
        if (destinationStateCode == null || destinationStateCode.isBlank()) {
            if (requireDestination) {
                throw CommerceOsException.validationFailed(
                        "Destination state code is required.",
                        List.of(new FieldViolation(
                                "/destinationStateCode", "Destination state is required.", "REQUIRED")));
            }
            return new PlaceOfSupplyOutcome(
                    SupplyType.NOT_APPLICABLE, StateTaxComponentType.NONE, null, null, false, false);
        }
        IndiaStateCode dest = resolveSupportedState(destinationStateCode, "/destinationStateCode");
        return new PlaceOfSupplyOutcome(
                SupplyType.NOT_APPLICABLE, StateTaxComponentType.NONE, null, dest.gstCode(), true, false);
    }

    private static PlaceOfSupplyOutcome handleComposition(
            IndiaStateCode origin, String destinationStateCode, boolean requireDestination) {
        if (destinationStateCode == null || destinationStateCode.isBlank()) {
            if (requireDestination) {
                throw CommerceOsException.validationFailed(
                        "Destination state code is required for checkout calculation.",
                        List.of(new FieldViolation(
                                "/destinationStateCode", "Destination state is required.", "REQUIRED")));
            }
            return new PlaceOfSupplyOutcome(
                    SupplyType.INTRA_STATE, StateTaxComponentType.NONE, origin.gstCode(), null, false, false);
        }
        IndiaStateCode dest = resolveSupportedState(destinationStateCode, "/destinationStateCode");
        if (!origin.gstCode().equals(dest.gstCode())) {
            throw CommerceOsException.of(
                    ApiErrorCode.UNSUPPORTED_TAX_SCENARIO,
                    "Inter-state outward goods supply is not supported for COMPOSITION GST merchants in v1.");
        }
        return new PlaceOfSupplyOutcome(
                SupplyType.INTRA_STATE, StateTaxComponentType.NONE, origin.gstCode(), dest.gstCode(), true, false);
    }

    private static PlaceOfSupplyOutcome handleRegular(
            IndiaStateCode origin, String destinationStateCode, boolean requireDestination) {
        if (destinationStateCode == null || destinationStateCode.isBlank()) {
            if (requireDestination) {
                throw CommerceOsException.validationFailed(
                        "Destination state code is required for authoritative REGULAR GST calculation.",
                        List.of(new FieldViolation(
                                "/destinationStateCode", "Destination state is required.", "REQUIRED")));
            }
            StateTaxComponentType previewStateComp =
                    origin.isUtgstJurisdiction() ? StateTaxComponentType.UTGST : StateTaxComponentType.SGST;
            return new PlaceOfSupplyOutcome(
                    SupplyType.INTRA_STATE, previewStateComp, origin.gstCode(), null, false, true);
        }
        IndiaStateCode dest = resolveSupportedState(destinationStateCode, "/destinationStateCode");
        if (origin.gstCode().equals(dest.gstCode())) {
            StateTaxComponentType componentType =
                    dest.isUtgstJurisdiction() ? StateTaxComponentType.UTGST : StateTaxComponentType.SGST;
            return new PlaceOfSupplyOutcome(
                    SupplyType.INTRA_STATE, componentType, origin.gstCode(), dest.gstCode(), true, false);
        }
        return new PlaceOfSupplyOutcome(
                SupplyType.INTER_STATE, StateTaxComponentType.NONE, origin.gstCode(), dest.gstCode(), true, false);
    }

    private static IndiaStateCode requireOriginAndRegistrationConsistency(
            TenantTaxSettings taxSettings, String originStateCode) {
        if (taxSettings.gstin() == null || taxSettings.gstin().isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TAX_CONFIGURATION_MISSING,
                    "Merchant GSTIN must be configured for " + taxSettings.gstRegistrationType() + " mode.");
        }
        if (taxSettings.registeredStateCode() == null
                || taxSettings.registeredStateCode().isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TAX_CONFIGURATION_MISSING,
                    "Merchant registered state code must be configured for " + taxSettings.gstRegistrationType()
                            + " mode.");
        }
        if (originStateCode == null || originStateCode.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TAX_CONFIGURATION_MISSING,
                    "Active stock location origin state is required for GST calculation.");
        }
        IndiaStateCode registered = resolveSupportedState(taxSettings.registeredStateCode(), "/registeredStateCode");
        IndiaStateCode origin = resolveSupportedState(originStateCode, "/originStateCode");
        if (!origin.gstCode().equals(registered.gstCode())) {
            throw CommerceOsException.of(
                    ApiErrorCode.UNSUPPORTED_TAX_SCENARIO,
                    "Stock origin state differs from merchant registered GST state; multi-state GSTIN is unsupported in v1.");
        }
        return origin;
    }

    private static IndiaStateCode resolveSupportedState(String rawCode, String pointer) {
        IndiaStateCode state = IndiaStateCode.resolve(rawCode).orElse(null);
        if (state == null) {
            throw CommerceOsException.validationFailed(
                    "Invalid India state or UT code.",
                    List.of(new FieldViolation(
                            pointer, "Unsupported or invalid India state code.", "INVALID_STATE_CODE")));
        }
        if (state.isOtherTerritory()) {
            throw CommerceOsException.of(
                    ApiErrorCode.UNSUPPORTED_TAX_SCENARIO,
                    "Other Territory (97) GST place-of-supply treatment is unsupported in v1.");
        }
        return state;
    }
}
