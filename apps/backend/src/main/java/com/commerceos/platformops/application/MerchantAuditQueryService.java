package com.commerceos.platformops.application;

import com.commerceos.platformops.application.MerchantAuditDtos.MerchantAuditEntryView;
import com.commerceos.platformops.application.MerchantAuditDtos.MerchantAuditPageResponse;
import com.commerceos.platformops.internal.exports.ExportProperties;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strictly read-only, tenant-scoped merchant audit query service backed by {@code public.audit_logs}
 * under {@code FORCE RLS}, HMAC-signed keyset pagination, {@code AUDIT_VIEW_FULL} vs.
 * {@code AUDIT_VIEW_SCOPED} visibility filtering, and an explicit {@code safe_diff} field allowlist.
 */
@Service
public class MerchantAuditQueryService {

    private static final String CURSOR_SCOPE = "MERCHANT_AUDIT_LOGS";
    private static final int DEFAULT_LIMIT = 25;
    private static final int MAX_LIMIT = 100;
    private static final int MAX_SUMMARY_VALUE_LENGTH = 160;
    private static final int MAX_FILTER_LENGTH = 128;
    private static final Pattern ACTION_PATTERN = Pattern.compile("^[A-Z0-9_]{1,128}$");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final Set<String> ALLOWED_SUMMARY_KEYS = Set.of(
            "role",
            "fromRole",
            "toRole",
            "previousRole",
            "extraPermissions",
            "recipientMasked",
            "gstinMasked",
            "gstRegistrationType",
            "registeredStateCode",
            "codEnabled",
            "fiscalSeries",
            "provider",
            "mode",
            "status",
            "validationStatus",
            "connectionRef",
            "externalAccountId",
            "keyIdMasked",
            "emailMasked",
            "version",
            "credentialVersion",
            "orderNumber",
            "refundNumber",
            "creditNoteNumber",
            "shipmentNumber",
            "code",
            "amountPaise",
            "reason",
            "targetMerchantUserId",
            "targetMembershipId",
            "membershipId",
            "zoneName",
            "expiresAt",
            "primaryHost",
            "slug",
            "exportType",
            "format",
            "rowCount",
            "hsnCode",
            "taxClass",
            "gstRateBps",
            "previousStatus",
            "newStatus",
            "testOrder");

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JdbcClient jdbcClient;
    private final JsonMapper jsonMapper;
    private final KeysetCursorCodec cursorCodec;

    public MerchantAuditQueryService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            JdbcClient jdbcClient,
            JsonMapper jsonMapper,
            ExportProperties exportProperties,
            Environment environment) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        boolean prodActive = Arrays.asList(environment.getActiveProfiles()).contains("prod");
        this.cursorCodec = KeysetCursorCodec.fromConfiguredOrEphemeral(
                exportProperties.cursorHmacKey(), "commerceos.exports.cursor-hmac-key", prodActive);
    }

    public MerchantAuditPageResponse listAuditLogs(
            AuthenticatedActor actor,
            UUID tenantId,
            Instant from,
            Instant to,
            String rawAction,
            String rawActorId,
            String rawResource,
            String rawResult,
            String rawCursor,
            Integer rawLimit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        AuthorizedMerchantWorkspace workspace = authorizationGuard.authorizeWorkspaceAccess(actor, tenantId);
        Set<WorkspacePermission> perms = workspace.effectivePermissions();
        boolean fullAccess = perms.contains(WorkspacePermission.AUDIT_VIEW_FULL);
        boolean scopedAccess = perms.contains(WorkspacePermission.AUDIT_VIEW_SCOPED);
        if (!fullAccess && !scopedAccess) {
            throw CommerceOsException.forbidden(
                    "Missing required workspace permission: AUDIT_VIEW_FULL or AUDIT_VIEW_SCOPED.");
        }
        String viewScope = fullAccess ? "FULL" : "SCOPED";

        if (from != null && to != null && from.isAfter(to)) {
            throw CommerceOsException.validationFailed(
                    "Invalid audit date range.",
                    List.of(new FieldViolation("/from", "from must not be after to.", "INVALID_RANGE")));
        }

        String actionFilter = normalizeAction(rawAction);
        String actorIdFilter = normalizeFilterText(rawActorId, "/actorId");
        String resourcePrefix = normalizeFilterText(rawResource, "/resource");
        AuditResult resultFilter = normalizeResult(rawResult);
        int limit = validateLimit(rawLimit);

        String fingerprint =
                buildFilterFingerprint(viewScope, from, to, actionFilter, actorIdFilter, resourcePrefix, resultFilter);
        DecodedCursor decoded = (rawCursor == null || rawCursor.isBlank())
                ? null
                : cursorCodec.decodeAndVerify(rawCursor, tenantId, CURSOR_SCOPE, fingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<AuditRow> rows = queryRows(
                    tenantId,
                    fullAccess,
                    from,
                    to,
                    actionFilter,
                    actorIdFilter,
                    resourcePrefix,
                    resultFilter,
                    decoded,
                    limit + 1);
            boolean hasMore = rows.size() > limit;
            List<AuditRow> pageRows = hasMore ? rows.subList(0, limit) : rows;
            List<MerchantAuditEntryView> items =
                    pageRows.stream().map(this::toEntryView).toList();
            String nextCursor = hasMore
                    ? cursorCodec.encode(
                            tenantId,
                            CURSOR_SCOPE,
                            fingerprint,
                            pageRows.getLast().occurredAt(),
                            pageRows.getLast().id())
                    : null;
            return new MerchantAuditPageResponse(items, nextCursor, hasMore, viewScope);
        });
    }

    private List<AuditRow> queryRows(
            UUID tenantId,
            boolean fullAccess,
            Instant from,
            Instant to,
            String actionFilter,
            String actorIdFilter,
            String resourcePrefix,
            AuditResult resultFilter,
            DecodedCursor cursor,
            int fetchLimit) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, actor_id, actor_type, support_grant_id, action, resource,
                       result, safe_diff::text AS safe_diff_text, occurred_at, correlation_id
                FROM public.audit_logs
                WHERE tenant_id = :tenantId
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("tenantId", tenantId);

        if (!fullAccess) {
            sql.append("""
                      AND actor_type <> 'PLATFORM_USER'
                      AND support_grant_id IS NULL
                      AND action NOT LIKE 'STAFF\\_%' ESCAPE '\\'
                      AND action NOT LIKE 'PAYMENT\\_CONNECTION\\_%' ESCAPE '\\'
                      AND action NOT LIKE 'SHIPPING\\_CONNECTION\\_%' ESCAPE '\\'
                      AND action NOT LIKE 'MFA\\_%' ESCAPE '\\'
                      AND action NOT LIKE 'TENANT\\_SETTINGS\\_%' ESCAPE '\\'
                      AND action NOT LIKE 'SUPPORT\\_GRANT\\_%' ESCAPE '\\'
                      AND action NOT LIKE 'WORKSPACE\\_ACCESS\\_%' ESCAPE '\\'
                      AND action NOT LIKE 'WORKSPACE\\_MFA\\_%' ESCAPE '\\'
                      AND action NOT IN (
                        'TENANT_INITIALIZED',
                        'STOREFRONT_PUBLISHED',
                        'LAST_OWNER_DEMOTION_BLOCKED',
                        'LAST_OWNER_REVOCATION_BLOCKED'
                      )
                    """);
        }
        if (from != null) {
            sql.append(" AND occurred_at >= :from");
            params.put("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC));
        }
        if (to != null) {
            sql.append(" AND occurred_at <= :to");
            params.put("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC));
        }
        if (actionFilter != null) {
            sql.append(" AND action = :action");
            params.put("action", actionFilter);
        }
        if (actorIdFilter != null) {
            sql.append(" AND actor_id = :actorId");
            params.put("actorId", actorIdFilter);
        }
        if (resourcePrefix != null) {
            sql.append(" AND resource LIKE :resourcePrefix ESCAPE '\\'");
            params.put("resourcePrefix", escapeLikePrefix(resourcePrefix) + "%");
        }
        if (resultFilter != null) {
            sql.append(" AND result = :result");
            params.put("result", resultFilter.name());
        }
        if (cursor != null) {
            sql.append(" AND (occurred_at < :cursorAt OR (occurred_at = :cursorAt AND id < :cursorId))");
            params.put("cursorAt", OffsetDateTime.ofInstant(cursor.timestamp(), ZoneOffset.UTC));
            params.put("cursorId", cursor.id());
        }

        sql.append(" ORDER BY occurred_at DESC, id DESC LIMIT :limit");
        params.put("limit", fetchLimit);

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query((rs, rowNum) -> new AuditRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("actor_id"),
                        rs.getString("actor_type"),
                        rs.getObject("support_grant_id", UUID.class) != null,
                        rs.getString("action"),
                        rs.getString("resource"),
                        rs.getString("result"),
                        rs.getString("safe_diff_text"),
                        rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                        rs.getString("correlation_id")))
                .list();
    }

    private MerchantAuditEntryView toEntryView(AuditRow row) {
        return new MerchantAuditEntryView(
                row.id(),
                row.occurredAt(),
                row.action(),
                SafeMetadataSanitizer.sanitizeSummary(row.resource(), 255),
                row.actorId() != null ? SafeMetadataSanitizer.sanitizeSummary(row.actorId(), 128) : null,
                row.actorType(),
                row.result(),
                row.correlationId() != null ? SafeMetadataSanitizer.sanitizeSummary(row.correlationId(), 128) : null,
                row.supportAccessUsed(),
                projectAllowlistedSummary(row.safeDiffText()));
    }

    private Map<String, String> projectAllowlistedSummary(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Map.of();
        }
        final Map<String, Object> parsed;
        try {
            parsed = jsonMapper.readValue(rawJson, MAP_TYPE);
        } catch (RuntimeException ex) {
            return Map.of();
        }
        if (parsed == null || parsed.isEmpty()) {
            return Map.of();
        }
        Map<String, String> safe = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : parsed.entrySet()) {
            String key = entry.getKey();
            if (key == null || !ALLOWED_SUMMARY_KEYS.contains(key)) {
                continue;
            }
            String formatted = formatSummaryValue(entry.getValue());
            if (!formatted.isEmpty()) {
                safe.put(key, formatted);
            }
        }
        return safe;
    }

    private static String formatSummaryValue(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof List<?> list) {
            String joined = list.stream()
                    .filter(Objects::nonNull)
                    .map(String::valueOf)
                    .map(s -> SafeMetadataSanitizer.sanitizeSummary(s, 64))
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.joining(", "));
            return SafeMetadataSanitizer.sanitizeSummary(joined, MAX_SUMMARY_VALUE_LENGTH);
        }
        if (value instanceof Map<?, ?>) {
            return "";
        }
        return SafeMetadataSanitizer.sanitizeSummary(String.valueOf(value), MAX_SUMMARY_VALUE_LENGTH);
    }

    private String buildFilterFingerprint(
            String viewScope,
            Instant from,
            Instant to,
            String action,
            String actorId,
            String resourcePrefix,
            AuditResult result) {
        String raw = String.join(
                "|",
                viewScope,
                from == null ? "" : from.toString(),
                to == null ? "" : to.toString(),
                action == null ? "" : action,
                actorId == null ? "" : actorId,
                resourcePrefix == null ? "" : resourcePrefix,
                result == null ? "" : result.name());
        return cursorCodec.hmacSha256Hex(raw).substring(0, 24);
    }

    private static String normalizeAction(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!ACTION_PATTERN.matcher(normalized).matches()) {
            throw CommerceOsException.validationFailed(
                    "Invalid audit action filter.",
                    List.of(new FieldViolation(
                            "/action",
                            "Action must contain only uppercase letters, digits, or underscores.",
                            "INVALID_FORMAT")));
        }
        return normalized;
    }

    private static String normalizeFilterText(String raw, String pointer) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_FILTER_LENGTH) {
            throw CommerceOsException.validationFailed(
                    "Audit filter value exceeds maximum length.",
                    List.of(new FieldViolation(pointer, "Filter must not exceed 128 characters.", "MAX_LENGTH")));
        }
        return trimmed;
    }

    private static AuditResult normalizeResult(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return AuditResult.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.validationFailed(
                    "Invalid audit result filter.",
                    List.of(new FieldViolation(
                            "/result", "Allowed values: SUCCESS, FAILURE, DENIED.", "INVALID_ENUM")));
        }
    }

    private static int validateLimit(Integer rawLimit) {
        if (rawLimit == null) {
            return DEFAULT_LIMIT;
        }
        if (rawLimit < 1 || rawLimit > MAX_LIMIT) {
            throw CommerceOsException.validationFailed(
                    "Invalid page limit.",
                    List.of(new FieldViolation("/limit", "Limit must be between 1 and 100.", "OUT_OF_RANGE")));
        }
        return rawLimit;
    }

    private static String escapeLikePrefix(String input) {
        return input.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private record AuditRow(
            UUID id,
            String actorId,
            String actorType,
            boolean supportAccessUsed,
            String action,
            String resource,
            String result,
            String safeDiffText,
            Instant occurredAt,
            String correlationId) {}
}
