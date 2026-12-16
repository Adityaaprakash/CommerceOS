package com.commerceos.platformops.api.web;

import com.commerceos.platformops.application.MerchantAnalyticsDtos.MerchantAnalyticsResponse;
import com.commerceos.platformops.application.MerchantAnalyticsQueryService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * RBAC-enforced merchant REST endpoints providing PII-free KPI summaries and materialized daily
 * rollups under {@code /api/v1/merchant/analytics}.
 */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Analytics",
        description = "Tenant-scoped integer-paise financial KPI summaries and UTC/Asia-Kolkata daily trends")
public class MerchantAnalyticsController {

    private final MerchantAnalyticsQueryService analyticsQueryService;

    public MerchantAnalyticsController(MerchantAnalyticsQueryService analyticsQueryService) {
        this.analyticsQueryService =
                Objects.requireNonNull(analyticsQueryService, "analyticsQueryService must not be null");
    }

    @GetMapping("/analytics")
    @Operation(
            summary =
                    "Retrieve merchant KPI summary and materialized daily trend over a bounded UTC or Asia/Kolkata window (FINANCE_EXPORT)")
    public ResponseEntity<MerchantAnalyticsResponse> getAnalytics(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(
                            description =
                                    "Inclusive start date (YYYY-MM-DD) in selected timezone; defaults to endDate - 29 days")
                    @RequestParam(value = "startDate", required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate startDate,
            @Parameter(
                            description =
                                    "Inclusive end date (YYYY-MM-DD) in selected timezone; defaults to today in timezone")
                    @RequestParam(value = "endDate", required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate endDate,
            @Parameter(description = "Reporting rollup timezone: UTC (default) or Asia/Kolkata")
                    @RequestParam(value = "timezone", required = false)
                    String timezone,
            @Parameter(description = "Reporting currency: INR (default)")
                    @RequestParam(value = "currency", required = false)
                    String currency,
            @Parameter(description = "Optional KPI focus filter (ALL default)")
                    @RequestParam(value = "metric", required = false)
                    String metric) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantAnalyticsResponse response = analyticsQueryService.getMerchantAnalytics(
                actor, activeTenantId, startDate, endDate, timezone, currency, metric);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
