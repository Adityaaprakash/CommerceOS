package com.commerceos.tenancy.application;

import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;

/**
 * OpenAPI 3.1 request and response DTOs for merchant workspace and India GST settings ({@code /api/v1/merchant/settings}).
 */
public final class TenantSettingsDtos {

    private TenantSettingsDtos() {}

    @Schema(description = "Tenant-scoped merchant workspace and India GST registration settings.")
    public record MerchantSettingsResponse(
            UUID tenantId,
            String legalName,
            String supportEmail,
            String supportPhone,
            String grievanceOfficerName,
            String grievanceOfficerContact,
            GstRegistrationType gstRegistrationType,
            String gstin,
            String registeredStateCode,
            boolean taxInclusivePricing,
            String fiscalSeries,
            long shippingSettingsVersion,
            int reservationTtlMinutes,
            boolean codEnabled,
            long version,
            Instant updatedAt) {}

    @Schema(description = "Partial update request for merchant workspace and India GST settings (requires If-Match).")
    public record UpdateMerchantSettingsRequest(
            @Size(max = 160, message = "Legal name must not exceed 160 characters.")
            String legalName,

            @Size(max = 320, message = "Support email must not exceed 320 characters.")
            String supportEmail,

            @Size(max = 32, message = "Support phone must not exceed 32 characters.")
            String supportPhone,

            @Size(max = 120, message = "Grievance officer name must not exceed 120 characters.")
            String grievanceOfficerName,

            @Size(max = 320, message = "Grievance officer contact must not exceed 320 characters.")
            String grievanceOfficerContact,

            GstRegistrationType gstRegistrationType,

            @Size(max = 15, message = "GSTIN must not exceed 15 characters.")
            String gstin,

            Boolean clearGstin,

            @Size(max = 8, message = "Registered state code must not exceed 8 characters.")
            String registeredStateCode,

            Boolean clearRegisteredStateCode,

            Boolean taxInclusivePricing,

            @Size(max = 16, message = "Fiscal series must not exceed 16 characters.")
            String fiscalSeries,

            Integer reservationTtlMinutes,
            Boolean codEnabled) {
        public UpdateMerchantSettingsRequest(
                String legalName,
                String supportEmail,
                String supportPhone,
                String grievanceOfficerName,
                String grievanceOfficerContact,
                GstRegistrationType gstRegistrationType,
                String gstin,
                Boolean clearGstin,
                String registeredStateCode,
                Boolean clearRegisteredStateCode,
                Boolean taxInclusivePricing,
                String fiscalSeries,
                Integer reservationTtlMinutes) {
            this(
                    legalName,
                    supportEmail,
                    supportPhone,
                    grievanceOfficerName,
                    grievanceOfficerContact,
                    gstRegistrationType,
                    gstin,
                    clearGstin,
                    registeredStateCode,
                    clearRegisteredStateCode,
                    taxInclusivePricing,
                    fiscalSeries,
                    reservationTtlMinutes,
                    null);
        }
    }
}
