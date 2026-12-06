package com.commerceos.tenancy.application;

import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.TenantSettingsRecord;
import com.commerceos.tenancy.application.TenantSettingsDtos.MerchantSettingsResponse;
import com.commerceos.tenancy.application.TenantSettingsDtos.UpdateMerchantSettingsRequest;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Manages tenant-scoped merchant settings and India GST registration configuration with
 * {@code OWNER}-only authorization, {@code If-Match} optimistic concurrency, and audited diffs.
 */
@Service
public class TenantSettingsService {

    private static final Pattern FISCAL_SERIES_PATTERN = Pattern.compile("^[A-Z0-9][A-Z0-9_-]{0,15}$");
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$");

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenancyJdbcRepository tenancyRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public TenantSettingsService(
            MerchantAuthorizationGuard authorizationGuard,
            TenancyJdbcRepository tenancyRepository,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenancyRepository = Objects.requireNonNull(tenancyRepository, "tenancyRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public MerchantSettingsResponse getSettings(AuthenticatedActor actor, UUID tenantId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            TenantSettingsRecord settings = tenancyRepository
                    .findTenantSettings(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant settings were not found."));
            return toResponse(settings);
        });
    }

    public MerchantSettingsResponse updateSettings(
            AuthenticatedActor actor, UUID tenantId, long expectedVersion, UpdateMerchantSettingsRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        boolean touchesTax = touchesTaxConfiguration(request);
        AuthorizedMerchantWorkspace workspace = authorizationGuard.requirePermission(
                actor,
                tenantId,
                touchesTax ? WorkspacePermission.TAX_MANAGE : WorkspacePermission.STORE_SETTINGS_MANAGE);
        if (touchesTax && !workspace.effectivePermissions().contains(WorkspacePermission.STORE_SETTINGS_MANAGE)) {
            throw CommerceOsException.forbidden("Missing required workspace permission.");
        }

        Instant now = clock.instant();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId,
                    workspace.merchantUserId(),
                    touchesTax ? WorkspacePermission.TAX_MANAGE : WorkspacePermission.STORE_SETTINGS_MANAGE);

            TenantSettingsRecord current = tenancyRepository
                    .lockTenantSettings(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant settings were not found."));
            if (current.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Tenant settings ETag mismatch; reload and retry.");
            }

            TenantSettingsRecord candidate = mergeAndValidate(current, request, now);
            int updated = tenancyRepository.updateTenantSettingsWithVersion(candidate, expectedVersion);
            if (updated != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent tenant settings update detected.");
            }

            TenantSettingsRecord persisted = tenancyRepository
                    .findTenantSettings(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant settings were not found."));

            recordAudit(workspace, current, persisted, now);
            return toResponse(persisted);
        });
    }

    private static boolean touchesTaxConfiguration(UpdateMerchantSettingsRequest request) {
        return request.gstRegistrationType() != null
                || request.gstin() != null
                || Boolean.TRUE.equals(request.clearGstin())
                || request.registeredStateCode() != null
                || Boolean.TRUE.equals(request.clearRegisteredStateCode())
                || request.taxInclusivePricing() != null
                || request.fiscalSeries() != null;
    }

    private static TenantSettingsRecord mergeAndValidate(
            TenantSettingsRecord current, UpdateMerchantSettingsRequest request, Instant now) {
        List<FieldViolation> violations = new ArrayList<>();

        String legalName = resolveOptionalSingleLine(
                request.legalName(), current.legalName(), "/legalName", "Legal name", 160, violations);
        String supportEmail = request.supportEmail() != null
                ? normalizeOptionalEmail(request.supportEmail(), "/supportEmail", violations)
                : current.supportEmail();
        String supportPhone = resolveOptionalSingleLine(
                request.supportPhone(), current.supportPhone(), "/supportPhone", "Support phone", 32, violations);
        String grievanceName = resolveOptionalSingleLine(
                request.grievanceOfficerName(),
                current.grievanceOfficerName(),
                "/grievanceOfficerName",
                "Grievance officer name",
                120,
                violations);
        String grievanceContact = resolveOptionalSingleLine(
                request.grievanceOfficerContact(),
                current.grievanceOfficerContact(),
                "/grievanceOfficerContact",
                "Grievance officer contact",
                320,
                violations);

        GstRegistrationType targetMode =
                request.gstRegistrationType() != null ? request.gstRegistrationType() : current.gstRegistrationType();
        String targetGstin = resolveTargetGstin(current, request, targetMode, violations);
        String targetStateCode = resolveTargetStateCode(current, request, targetMode, targetGstin, violations);
        boolean taxInclusive =
                request.taxInclusivePricing() != null ? request.taxInclusivePricing() : current.taxInclusivePricing();
        String fiscalSeries = request.fiscalSeries() != null
                ? normalizeFiscalSeries(request.fiscalSeries(), violations)
                : current.fiscalSeries();
        int reservationTtl =
                resolveReservationTtl(current.reservationTtlMinutes(), request.reservationTtlMinutes(), violations);

        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Tenant settings validation failed.", violations);
        }

        return new TenantSettingsRecord(
                current.id(),
                current.tenantId(),
                legalName,
                supportEmail,
                supportPhone,
                grievanceName,
                grievanceContact,
                targetMode,
                targetGstin,
                targetStateCode,
                taxInclusive,
                fiscalSeries,
                current.shippingSettingsVersion(),
                reservationTtl,
                request.codEnabled() == null ? current.codEnabled() : request.codEnabled(),
                current.version() + 1,
                current.createdAt(),
                now);
    }

    private static String resolveOptionalSingleLine(
            String requested,
            String current,
            String pointer,
            String label,
            int maxLength,
            List<FieldViolation> violations) {
        return requested != null
                ? normalizeOptionalSingleLine(requested, pointer, label, maxLength, violations)
                : current;
    }

    private static int resolveReservationTtl(int currentTtl, Integer requestedTtl, List<FieldViolation> violations) {
        if (requestedTtl == null) {
            return currentTtl;
        }
        if (requestedTtl < 5 || requestedTtl > 30) {
            violations.add(new FieldViolation(
                    "/reservationTtlMinutes", "Reservation TTL must be between 5 and 30 minutes.", "INVALID_TTL"));
            return currentTtl;
        }
        return requestedTtl;
    }

    private static String resolveTargetGstin(
            TenantSettingsRecord current,
            UpdateMerchantSettingsRequest request,
            GstRegistrationType targetMode,
            List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(request.clearGstin()) && request.gstin() != null) {
            violations.add(new FieldViolation(
                    "/gstin", "Cannot provide gstin and clearGstin=true simultaneously.", "CONFLICTING_FIELDS"));
            return null;
        }
        String candidate = Boolean.TRUE.equals(request.clearGstin())
                ? null
                : (request.gstin() != null ? request.gstin() : current.gstin());
        if (targetMode == GstRegistrationType.UNREGISTERED) {
            if (request.gstin() != null && !request.gstin().isBlank()) {
                violations.add(new FieldViolation(
                        "/gstin",
                        "GSTIN cannot be set when gstRegistrationType is UNREGISTERED.",
                        "UNREGISTERED_GSTIN_PROHIBITED"));
                return null;
            }
            return null;
        }
        if (candidate == null || candidate.isBlank()) {
            violations.add(new FieldViolation(
                    "/gstin",
                    "GSTIN is required when gstRegistrationType is " + targetMode.name() + ".",
                    "GSTIN_REQUIRED"));
            return null;
        }
        return GstinValidator.normalizeAndValidate(candidate, "/gstin", violations);
    }

    private static String resolveTargetStateCode(
            TenantSettingsRecord current,
            UpdateMerchantSettingsRequest request,
            GstRegistrationType targetMode,
            String validatedGstin,
            List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(request.clearRegisteredStateCode()) && request.registeredStateCode() != null) {
            violations.add(new FieldViolation(
                    "/registeredStateCode",
                    "Cannot provide registeredStateCode and clearRegisteredStateCode=true simultaneously.",
                    "CONFLICTING_FIELDS"));
            return null;
        }
        String rawState = Boolean.TRUE.equals(request.clearRegisteredStateCode())
                ? null
                : (request.registeredStateCode() != null
                        ? request.registeredStateCode()
                        : current.registeredStateCode());

        if (rawState == null || rawState.isBlank()) {
            if (targetMode != GstRegistrationType.UNREGISTERED) {
                violations.add(new FieldViolation(
                        "/registeredStateCode",
                        "Registered state code is required when gstRegistrationType is " + targetMode.name() + ".",
                        "REGISTERED_STATE_REQUIRED"));
            }
            return null;
        }

        IndiaStateCode state = IndiaStateCode.resolve(rawState).orElse(null);
        if (state == null || state.isOtherTerritory()) {
            violations.add(new FieldViolation(
                    "/registeredStateCode",
                    "Registered state code must be a valid India state or UT code.",
                    "INVALID_STATE_CODE"));
            return null;
        }
        validateStateMatchesGstinPrefix(state, validatedGstin, violations);
        return state.gstCode();
    }

    private static void validateStateMatchesGstinPrefix(
            IndiaStateCode state, String validatedGstin, List<FieldViolation> violations) {
        if (validatedGstin == null || validatedGstin.length() < 2) {
            return;
        }
        String gstinPrefix = validatedGstin.substring(0, 2);
        if (!state.gstCode().equals(gstinPrefix)) {
            violations.add(new FieldViolation(
                    "/registeredStateCode",
                    "Registered state code '"
                            + state.gstCode()
                            + "' does not match GSTIN state prefix '"
                            + gstinPrefix
                            + "'.",
                    "STATE_GSTIN_MISMATCH"));
        }
    }

    private static String normalizeFiscalSeries(String raw, List<FieldViolation> violations) {
        String normalized = normalizeOptionalSingleLine(raw, "/fiscalSeries", "Fiscal series", 16, violations);
        if (normalized == null) {
            violations.add(new FieldViolation("/fiscalSeries", "Fiscal series must not be blank.", "REQUIRED"));
            return null;
        }
        String upper = normalized.toUpperCase(Locale.ROOT);
        if (!FISCAL_SERIES_PATTERN.matcher(upper).matches()) {
            violations.add(new FieldViolation(
                    "/fiscalSeries",
                    "Fiscal series must be 1..16 uppercase alphanumeric, '-' or '_' characters.",
                    "INVALID_FISCAL_SERIES"));
        }
        return upper;
    }

    private static String normalizeOptionalEmail(String raw, String pointer, List<FieldViolation> violations) {
        String scalar = normalizeOptionalSingleLine(raw, pointer, "Support email", 320, violations);
        if (scalar == null) {
            return null;
        }
        String lower = scalar.toLowerCase(Locale.ROOT);
        if (!EMAIL_PATTERN.matcher(lower).matches()) {
            violations.add(new FieldViolation(pointer, "Support email format is invalid.", "INVALID_EMAIL"));
        }
        return lower;
    }

    private static String normalizeOptionalSingleLine(
            String raw, String pointer, String label, int maxLength, List<FieldViolation> violations) {
        if (raw == null) {
            return null;
        }
        String trimmed = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC);
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLength) {
            violations.add(new FieldViolation(
                    pointer, label + " must not exceed " + maxLength + " characters.", "MAX_LENGTH"));
            return trimmed;
        }
        for (int i = 0; i < trimmed.length(); ) {
            int cp = trimmed.codePointAt(i);
            i += Character.charCount(cp);
            if (isDisallowedCodePoint(cp)) {
                violations.add(new FieldViolation(
                        pointer,
                        label + " contains prohibited control or bidirectional formatting characters.",
                        "INVALID_CHARACTERS"));
                break;
            }
        }
        return trimmed;
    }

    private static boolean isDisallowedCodePoint(int cp) {
        if (cp <= 0x1F || (cp >= 0x7F && cp <= 0x9F)) {
            return true;
        }
        if ((cp >= 0x202A && cp <= 0x202E) || (cp >= 0x2066 && cp <= 0x2069)) {
            return true;
        }
        return cp == 0x200E || cp == 0x200F || cp == 0x061C || Character.getType(cp) == Character.FORMAT;
    }

    private void recordAudit(
            AuthorizedMerchantWorkspace workspace,
            TenantSettingsRecord before,
            TenantSettingsRecord after,
            Instant now) {
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("gstRegistrationType", after.gstRegistrationType().name());
        diff.put("priorGstRegistrationType", before.gstRegistrationType().name());
        diff.put("gstinMasked", GstinValidator.maskGstin(after.gstin()));
        diff.put("gstinChanged", !Objects.equals(before.gstin(), after.gstin()));
        diff.put("registeredStateCode", after.registeredStateCode());
        diff.put("taxInclusivePricing", after.taxInclusivePricing());
        diff.put("fiscalSeries", after.fiscalSeries());
        diff.put("reservationTtlMinutes", after.reservationTtlMinutes());
        diff.put("codEnabled", after.codEnabled());
        diff.put("version", after.version());

        auditRecorder.recordTenant(new TenantAuditEntry(
                after.tenantId(),
                workspace.merchantUserId().toString(),
                ActorType.MERCHANT_USER,
                null,
                "TENANT_SETTINGS_UPDATED",
                "tenant_settings:" + after.id(),
                AuditResult.SUCCESS,
                diff,
                now,
                MDC.get("traceId")));
    }

    private static MerchantSettingsResponse toResponse(TenantSettingsRecord s) {
        return new MerchantSettingsResponse(
                s.tenantId(),
                s.legalName(),
                s.supportEmail(),
                s.supportPhone(),
                s.grievanceOfficerName(),
                s.grievanceOfficerContact(),
                s.gstRegistrationType(),
                s.gstin(),
                s.registeredStateCode(),
                s.taxInclusivePricing(),
                s.fiscalSeries(),
                s.shippingSettingsVersion(),
                s.reservationTtlMinutes(),
                s.codEnabled(),
                s.version(),
                s.updatedAt());
    }
}
