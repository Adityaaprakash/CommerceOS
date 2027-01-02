package com.commerceos.platformops.application;

import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.platformops.application.MerchantExportDtos.CreateMerchantExportRequest;
import com.commerceos.platformops.application.MerchantExportDtos.MerchantExportDownloadResponse;
import com.commerceos.platformops.application.MerchantExportDtos.MerchantExportFiltersView;
import com.commerceos.platformops.application.MerchantExportDtos.MerchantExportJobResponse;
import com.commerceos.platformops.application.MerchantExportDtos.MerchantExportPageResponse;
import com.commerceos.platformops.internal.analytics.AnalyticsProperties;
import com.commerceos.platformops.internal.analytics.AnalyticsTimezone;
import com.commerceos.platformops.internal.exports.ExportArtifactCleanupStatus;
import com.commerceos.platformops.internal.exports.ExportJobJdbcRepository;
import com.commerceos.platformops.internal.exports.ExportJobProcessor;
import com.commerceos.platformops.internal.exports.ExportJobRecord;
import com.commerceos.platformops.internal.exports.ExportJobStatus;
import com.commerceos.platformops.internal.exports.ExportJobType;
import com.commerceos.platformops.internal.exports.ExportMetrics;
import com.commerceos.platformops.internal.exports.ExportProperties;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoragePort.PresignedUrl;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * RBAC- and Step-Up-MFA-enforced application service managing asynchronous merchant CSV export job
 * creation, idempotency, cursor-paginated listing, and metadata retrieval under {@code FORCE RLS}.
 */
@Service
public class MerchantExportService {

    private static final String CURSOR_SCOPE = "MERCHANT_EXPORT_JOBS";
    private static final int DEFAULT_WINDOW_DAYS = 30;
    private static final int DEFAULT_PAGE_LIMIT = 20;
    private static final int MAX_PAGE_LIMIT = 100;
    private static final int MAX_IDEMPOTENCY_KEY_LEN = 128;
    private static final HexFormat HEX = HexFormat.of();

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ExportJobJdbcRepository exportJobRepository;
    private final InventoryReadFacade inventoryReadFacade;
    private final AnalyticsProperties analyticsProperties;
    private final ExportProperties exportProperties;
    private final StoragePort storagePort;
    private final ExportMetrics exportMetrics;
    private final AuditRecorder auditRecorder;
    private final JsonMapper jsonMapper;
    private final KeysetCursorCodec cursorCodec;
    private final UsageQuotaPort usageQuotaPort;
    private final Clock clock;

    public MerchantExportService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            ExportJobJdbcRepository exportJobRepository,
            InventoryReadFacade inventoryReadFacade,
            AnalyticsProperties analyticsProperties,
            ExportProperties exportProperties,
            StoragePort storagePort,
            ExportMetrics exportMetrics,
            AuditRecorder auditRecorder,
            JsonMapper jsonMapper,
            Environment environment,
            UsageQuotaPort usageQuotaPort,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.exportJobRepository = Objects.requireNonNull(exportJobRepository, "exportJobRepository must not be null");
        this.inventoryReadFacade = Objects.requireNonNull(inventoryReadFacade, "inventoryReadFacade must not be null");
        this.analyticsProperties = Objects.requireNonNull(analyticsProperties, "analyticsProperties must not be null");
        this.exportProperties = Objects.requireNonNull(exportProperties, "exportProperties must not be null");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort must not be null");
        this.exportMetrics = Objects.requireNonNull(exportMetrics, "exportMetrics must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.usageQuotaPort = Objects.requireNonNull(usageQuotaPort, "usageQuotaPort must not be null");
        Objects.requireNonNull(environment, "environment must not be null");
        boolean prodActive = Arrays.asList(environment.getActiveProfiles()).contains("prod");
        this.cursorCodec = KeysetCursorCodec.fromConfiguredOrEphemeral(
                exportProperties.cursorHmacKey(), "commerceos.exports.cursor-hmac-key", prodActive);
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public MerchantExportJobResponse createExportJob(
            AuthenticatedActor actor, UUID tenantId, String idempotencyKey, CreateMerchantExportRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.FINANCE_EXPORT);

        String normalizedIdempKey = validateIdempotencyKey(idempotencyKey);
        ValidatedExportRequest validated = validateCreateRequest(tenantId, request);
        String idempotencyKeyHash = sha256Hex("export-create|" + tenantId + "|" + normalizedIdempKey);
        String requestHash = sha256Hex(validated.canonicalFingerprint());

        record CreateOutcome(ExportJobRecord job, boolean newlyCreated) {}
        CreateOutcome outcome = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.FINANCE_EXPORT);
            usageQuotaPort.enforceCsvExportAllowed(tenantId);
            exportJobRepository.acquireIdempotencyLock(tenantId, idempotencyKeyHash);

            Optional<ExportJobRecord> existing =
                    exportJobRepository.findByIdempotencyKeyHash(tenantId, idempotencyKeyHash);
            if (existing.isPresent()) {
                ExportJobRecord found = existing.get();
                if (!found.requestHash().equals(requestHash)) {
                    throw CommerceOsException.of(
                            ApiErrorCode.IDEMPOTENCY_CONFLICT,
                            "Idempotency-Key was already used with different export parameters.");
                }
                return new CreateOutcome(found, false);
            }

            Instant now = clock.instant();
            ExportJobRecord created = new ExportJobRecord(
                    UUID.randomUUID(),
                    tenantId,
                    workspace.merchantUserId(),
                    validated.type(),
                    validated.filtersJson(),
                    validated.timezone(),
                    validated.startDate(),
                    validated.endDate(),
                    ExportJobStatus.PENDING,
                    idempotencyKeyHash,
                    requestHash,
                    0,
                    now,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    ExportArtifactCleanupStatus.NOT_APPLICABLE,
                    null,
                    null,
                    now,
                    null,
                    null,
                    now,
                    1L);
            exportJobRepository.insert(created);
            recordRequestedAudit(tenantId, workspace.merchantUserId(), created, validated, now);
            return new CreateOutcome(created, true);
        });

        if (outcome.newlyCreated()) {
            exportMetrics.recordRequested(validated.type());
        }
        return toJobResponse(outcome.job(), clock.instant());
    }

    public MerchantExportPageResponse listExportJobs(
            AuthenticatedActor actor,
            UUID tenantId,
            String typeParam,
            String statusParam,
            String cursor,
            Integer limitParam) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.FINANCE_EXPORT);

        ExportJobType typeFilter = parseOptionalTypeFilter(typeParam);
        ExportJobStatus statusFilter = parseOptionalStatusFilter(statusParam);
        int limit = validatePageLimit(limitParam);
        String fingerprint = "type=" + (typeFilter == null ? "*" : typeFilter.name()) + ";status="
                + (statusFilter == null ? "*" : statusFilter.name());
        DecodedCursor decoded = (cursor == null || cursor.isBlank())
                ? null
                : cursorCodec.decodeAndVerify(cursor, tenantId, CURSOR_SCOPE, fingerprint);

        Instant now = clock.instant();
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<ExportJobRecord> fetched = exportJobRepository.listKeyset(
                    tenantId,
                    typeFilter,
                    statusFilter,
                    decoded == null ? null : decoded.timestamp(),
                    decoded == null ? null : decoded.id(),
                    limit + 1);
            boolean hasMore = fetched.size() > limit;
            List<ExportJobRecord> page = hasMore ? fetched.subList(0, limit) : fetched;
            String nextCursor = hasMore
                    ? cursorCodec.encode(
                            tenantId,
                            CURSOR_SCOPE,
                            fingerprint,
                            page.getLast().requestedAt(),
                            page.getLast().id())
                    : null;
            List<MerchantExportJobResponse> items =
                    page.stream().map(j -> toJobResponse(j, now)).toList();
            return new MerchantExportPageResponse(items, nextCursor, hasMore);
        });
    }

    public MerchantExportJobResponse getExportJob(AuthenticatedActor actor, UUID tenantId, UUID exportId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(exportId, "exportId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.FINANCE_EXPORT);

        Instant now = clock.instant();
        ExportJobRecord job = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> exportJobRepository
                        .findById(tenantId, exportId)
                        .orElseThrow(() -> CommerceOsException.notFound("Export job was not found.")));
        return toJobResponse(job, now);
    }

    public MerchantExportDownloadResponse getExportDownload(AuthenticatedActor actor, UUID tenantId, UUID exportId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(exportId, "exportId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.FINANCE_EXPORT);

        ExportJobRecord candidate = requireDownloadCandidate(tenantId, exportId, clock.instant());
        StoredObjectRef objectRef = new StoredObjectRef(StorageBucketPurpose.EXPORTS, candidate.objectKey());
        if (storagePort.headObject(objectRef).isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.MEDIA_STORAGE_UNAVAILABLE, "Export artifact is unavailable in private storage.");
        }

        DownloadAuthorization finalized =
                finalizeDownloadAuthorizationAndAudit(tenantId, workspace.merchantUserId(), exportId);
        PresignedUrl signed = storagePort.createPresignedDownload(
                new StoredObjectRef(
                        StorageBucketPurpose.EXPORTS, finalized.job().objectKey()),
                finalized.effectiveTtl(),
                FormulaSafeCsvSerializer.CSV_CONTENT_TYPE,
                buildAttachmentDisposition(finalized.job().fileName()));
        exportMetrics.recordDownloadIssued(finalized.job().type());

        return new MerchantExportDownloadResponse(
                finalized.job().id(),
                finalized.job().type().name(),
                finalized.job().fileName(),
                FormulaSafeCsvSerializer.CSV_CONTENT_TYPE,
                finalized.job().fileSizeBytes(),
                finalized.job().checksumSha256(),
                signed.url(),
                signed.expiresAt(),
                finalized.job().expiresAt());
    }

    private ExportJobRecord requireDownloadCandidate(UUID tenantId, UUID exportId, Instant now) {
        DownloadCheckResult result = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            ExportJobRecord job =
                    exportJobRepository.lockByIdForUpdate(tenantId, exportId).orElse(null);
            return evaluateDownloadEligibility(tenantId, job, now);
        });
        return unwrapDownloadCheck(result);
    }

    private DownloadAuthorization finalizeDownloadAuthorizationAndAudit(
            UUID tenantId, UUID merchantUserId, UUID exportId) {
        Instant now = clock.instant();
        DownloadCheckResult result = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, merchantUserId, WorkspacePermission.FINANCE_EXPORT);
            ExportJobRecord locked =
                    exportJobRepository.lockByIdForUpdate(tenantId, exportId).orElse(null);
            DownloadCheckResult check = evaluateDownloadEligibility(tenantId, locked, now);
            if (!check.eligible()) {
                return check;
            }
            Duration effectiveTtl = boundDownloadTtl(now, locked.expiresAt(), exportProperties.signedUrlTtl());
            recordDownloadIssuedAudit(tenantId, merchantUserId, locked, effectiveTtl, now);
            return DownloadCheckResult.authorized(locked, effectiveTtl);
        });
        ExportJobRecord authorized = unwrapDownloadCheck(result);
        return new DownloadAuthorization(authorized, result.effectiveTtl());
    }

    private DownloadCheckResult evaluateDownloadEligibility(UUID tenantId, ExportJobRecord job, Instant now) {
        if (job == null) {
            return DownloadCheckResult.missing();
        }
        if (job.status() == ExportJobStatus.EXPIRED
                || job.artifactCleanupStatus() == ExportArtifactCleanupStatus.CLEANUP_PENDING
                || job.artifactCleanupStatus() == ExportArtifactCleanupStatus.CLEANED) {
            return DownloadCheckResult.conflict("Export artifact has expired and is no longer available.");
        }
        if (job.status() != ExportJobStatus.READY) {
            return DownloadCheckResult.conflict("Export job is not ready for download (status: "
                    + job.status().name() + ").");
        }
        if (isExpiredForDownload(job.expiresAt(), now)) {
            if (exportJobRepository.transitionReadyToExpired(tenantId, job.id(), now)) {
                recordExpiredAudit(tenantId, job, now);
            }
            return DownloadCheckResult.conflict("Export artifact has expired and is no longer available.");
        }
        if (!ExportJobProcessor.isOwnedTenantExportObjectKey(tenantId, job.id(), job.objectKey())
                || isUnsafeFileName(job.fileName())) {
            return DownloadCheckResult.conflict("Export artifact reference is invalid or unavailable.");
        }
        return DownloadCheckResult.authorized(job, Duration.ZERO);
    }

    private static ExportJobRecord unwrapDownloadCheck(DownloadCheckResult result) {
        if (result.notFound()) {
            throw CommerceOsException.notFound("Export job was not found.");
        }
        if (!result.eligible()) {
            throw CommerceOsException.conflict(result.conflictMessage());
        }
        return result.job();
    }

    private static boolean isExpiredForDownload(Instant expiresAt, Instant now) {
        return expiresAt == null
                || !expiresAt.isAfter(now)
                || Duration.between(now, expiresAt).compareTo(Duration.ofSeconds(1)) < 0;
    }

    private static boolean isUnsafeFileName(String fileName) {
        return fileName == null
                || fileName.isBlank()
                || fileName.contains("\"")
                || fileName.contains("\r")
                || fileName.contains("\n")
                || fileName.contains("/");
    }

    private static Duration boundDownloadTtl(Instant now, Instant artifactExpiresAt, Duration configuredTtl) {
        Duration remaining = Duration.between(now, artifactExpiresAt);
        return remaining.compareTo(configuredTtl) < 0 ? remaining : configuredTtl;
    }

    private static String buildAttachmentDisposition(String fileName) {
        return "attachment; filename=\"" + fileName + "\"";
    }

    private void recordDownloadIssuedAudit(
            UUID tenantId, UUID merchantUserId, ExportJobRecord job, Duration signedTtl, Instant now) {
        Map<String, Object> safeMeta = new LinkedHashMap<>();
        safeMeta.put("exportType", job.type().name());
        safeMeta.put("fileName", job.fileName());
        safeMeta.put("signedTtlSeconds", signedTtl.toSeconds());
        safeMeta.put("artifactExpiresAt", job.expiresAt().toString());
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                merchantUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                "exports.download_issued",
                "export_job:" + job.id(),
                AuditResult.SUCCESS,
                safeMeta,
                now,
                MDC.get("traceId")));
    }

    private void recordExpiredAudit(UUID tenantId, ExportJobRecord job, Instant now) {
        Map<String, Object> safeMeta = new LinkedHashMap<>();
        safeMeta.put("exportType", job.type().name());
        if (job.expiresAt() != null) {
            safeMeta.put("expiredAt", job.expiresAt().toString());
        }
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "export-lifecycle",
                ActorType.SYSTEM,
                null,
                "exports.artifact_expired",
                "export_job:" + job.id(),
                AuditResult.SUCCESS,
                safeMeta,
                now,
                MDC.get("traceId")));
    }

    private record DownloadAuthorization(ExportJobRecord job, Duration effectiveTtl) {}

    private record DownloadCheckResult(
            boolean eligible, boolean notFound, String conflictMessage, ExportJobRecord job, Duration effectiveTtl) {

        static DownloadCheckResult authorized(ExportJobRecord job, Duration effectiveTtl) {
            return new DownloadCheckResult(true, false, null, job, effectiveTtl);
        }

        static DownloadCheckResult missing() {
            return new DownloadCheckResult(false, true, null, null, null);
        }

        static DownloadCheckResult conflict(String message) {
            return new DownloadCheckResult(false, false, message, null, null);
        }
    }

    private ValidatedExportRequest validateCreateRequest(UUID tenantId, CreateMerchantExportRequest request) {
        if (request == null) {
            throw CommerceOsException.badRequest("Export request body is required.");
        }
        ExportJobType type = validateExportType(request.type());
        AnalyticsTimezone timezone = validateTimezone(request.timezone());

        if (type.requiresDateRange()) {
            if (request.locationId() != null || request.lowStockOnly() != null) {
                throw CommerceOsException.validationFailed(
                        "Unsupported filter parameter for export type.",
                        List.of(new FieldViolation(
                                "/filters",
                                "locationId and lowStockOnly are only supported for INVENTORY exports.",
                                "UNSUPPORTED_FILTER")));
            }
            DateWindow window = validateDateWindow(request.startDate(), request.endDate(), timezone);
            Map<String, Object> filtersMap = new LinkedHashMap<>();
            filtersMap.put("startDate", window.startDate().toString());
            filtersMap.put("endDate", window.endDate().toString());
            filtersMap.put("timezone", timezone.zoneName());
            String filtersJson = jsonMapper.writeValueAsString(filtersMap);
            String fingerprint =
                    type.name() + "|" + timezone.zoneName() + "|" + window.startDate() + "|" + window.endDate();
            return new ValidatedExportRequest(
                    type, timezone, window.startDate(), window.endDate(), null, null, filtersJson, fingerprint);
        }

        if (request.startDate() != null || request.endDate() != null) {
            throw CommerceOsException.validationFailed(
                    "Unsupported date range for INVENTORY snapshot export.",
                    List.of(new FieldViolation(
                            "/startDate",
                            "INVENTORY snapshot exports do not accept startDate or endDate filters.",
                            "UNSUPPORTED_FILTER")));
        }
        if (request.locationId() != null
                && inventoryReadFacade
                        .findStockLocationAddress(tenantId, request.locationId())
                        .isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock location filter.",
                    List.of(new FieldViolation(
                            "/locationId", "Stock location was not found in active workspace.", "UNKNOWN_LOCATION")));
        }
        Map<String, Object> filtersMap = new LinkedHashMap<>();
        filtersMap.put("timezone", timezone.zoneName());
        if (request.locationId() != null) {
            filtersMap.put("locationId", request.locationId().toString());
        }
        if (request.lowStockOnly() != null) {
            filtersMap.put("lowStockOnly", request.lowStockOnly());
        }
        String filtersJson = jsonMapper.writeValueAsString(filtersMap);
        String fingerprint = type.name()
                + "|"
                + timezone.zoneName()
                + "|loc="
                + request.locationId()
                + "|low="
                + request.lowStockOnly();
        return new ValidatedExportRequest(
                type, timezone, null, null, request.locationId(), request.lowStockOnly(), filtersJson, fingerprint);
    }

    private ExportJobType validateExportType(String rawType) {
        try {
            return ExportJobType.fromParam(rawType);
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.validationFailed(
                    "Unsupported export type.",
                    List.of(new FieldViolation("/type", ex.getMessage(), "UNSUPPORTED_EXPORT_TYPE")));
        }
    }

    private AnalyticsTimezone validateTimezone(String rawTimezone) {
        try {
            return AnalyticsTimezone.fromZoneName(rawTimezone);
        } catch (CommerceOsException ex) {
            throw CommerceOsException.validationFailed(
                    "Invalid export timezone.",
                    List.of(new FieldViolation("/timezone", ex.getMessage(), "UNSUPPORTED_TIMEZONE")));
        }
    }

    private DateWindow validateDateWindow(LocalDate startDate, LocalDate endDate, AnalyticsTimezone timezone) {
        LocalDate resolvedEnd = endDate != null ? endDate : timezone.dayOf(clock.instant());
        LocalDate resolvedStart = startDate != null ? startDate : resolvedEnd.minusDays(DEFAULT_WINDOW_DAYS - 1L);
        if (resolvedStart.isAfter(resolvedEnd)) {
            throw CommerceOsException.validationFailed(
                    "Invalid export date range.",
                    List.of(new FieldViolation("/startDate", "startDate must not be after endDate.", "INVALID_RANGE")));
        }
        long inclusiveDays = ChronoUnit.DAYS.between(resolvedStart, resolvedEnd) + 1L;
        if (inclusiveDays > analyticsProperties.maxQueryDays()) {
            throw CommerceOsException.validationFailed(
                    "Export date window exceeds limit.",
                    List.of(new FieldViolation(
                            "/endDate",
                            "Date range exceeds maximum allowed window of "
                                    + analyticsProperties.maxQueryDays()
                                    + " days.",
                            "RANGE_TOO_LARGE")));
        }
        return new DateWindow(resolvedStart, resolvedEnd);
    }

    private static ExportJobType parseOptionalTypeFilter(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return null;
        }
        try {
            return ExportJobType.fromParam(rawType);
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.validationFailed(
                    "Invalid export type filter.",
                    List.of(new FieldViolation("/type", ex.getMessage(), "UNSUPPORTED_EXPORT_TYPE")));
        }
    }

    private static ExportJobStatus parseOptionalStatusFilter(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return null;
        }
        try {
            return ExportJobStatus.fromParam(rawStatus);
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.validationFailed(
                    "Invalid export status filter.",
                    List.of(new FieldViolation("/status", ex.getMessage(), "UNSUPPORTED_EXPORT_STATUS")));
        }
    }

    private static int validatePageLimit(Integer limitParam) {
        if (limitParam == null) {
            return DEFAULT_PAGE_LIMIT;
        }
        if (limitParam < 1 || limitParam > MAX_PAGE_LIMIT) {
            throw CommerceOsException.validationFailed(
                    "Page limit is out of bounds.",
                    List.of(new FieldViolation(
                            "/limit", "limit must be between 1 and " + MAX_PAGE_LIMIT + ".", "OUT_OF_RANGE")));
        }
        return limitParam;
    }

    private static String validateIdempotencyKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw CommerceOsException.badRequest("Idempotency-Key header is required.");
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LEN) {
            throw CommerceOsException.badRequest("Idempotency-Key header exceeds 128 characters.");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw CommerceOsException.badRequest("Idempotency-Key header contains invalid characters.");
            }
        }
        return trimmed;
    }

    private void recordRequestedAudit(
            UUID tenantId, UUID requesterId, ExportJobRecord job, ValidatedExportRequest validated, Instant now) {
        Map<String, Object> safeMeta = new LinkedHashMap<>();
        safeMeta.put("exportType", job.type().name());
        safeMeta.put("timezone", job.timezone().zoneName());
        if (validated.startDate() != null) {
            safeMeta.put("startDate", validated.startDate().toString());
            safeMeta.put("endDate", validated.endDate().toString());
        }
        if (validated.locationId() != null) {
            safeMeta.put("locationId", validated.locationId().toString());
        }
        if (validated.lowStockOnly() != null) {
            safeMeta.put("lowStockOnly", validated.lowStockOnly());
        }
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                requesterId.toString(),
                ActorType.MERCHANT_USER,
                null,
                "exports.job_requested",
                "export_job:" + job.id(),
                AuditResult.SUCCESS,
                safeMeta,
                now,
                MDC.get("traceId")));
    }

    MerchantExportJobResponse toJobResponse(ExportJobRecord job, Instant now) {
        boolean available = job.isArtifactAvailable(now);
        String effectiveStatus = (job.status() == ExportJobStatus.READY
                        && job.expiresAt() != null
                        && !job.expiresAt().isAfter(now))
                ? ExportJobStatus.EXPIRED.name()
                : job.status().name();
        MerchantExportFiltersView filtersView = parseFiltersView(job);
        return new MerchantExportJobResponse(
                job.id(),
                job.tenantId(),
                job.requesterId(),
                job.type().name(),
                effectiveStatus,
                filtersView,
                job.attemptCount(),
                job.snapshotAt(),
                available,
                job.fileName(),
                job.contentType(),
                job.rowCount(),
                job.fileSizeBytes(),
                job.checksumSha256(),
                job.expiresAt(),
                job.safeError(),
                job.requestedAt(),
                job.startedAt(),
                job.completedAt(),
                job.updatedAt());
    }

    private MerchantExportFiltersView parseFiltersView(ExportJobRecord job) {
        UUID locationId = null;
        Boolean lowStockOnly = null;
        try {
            JsonNode root = jsonMapper.readTree(job.filtersJson());
            if (root.hasNonNull("locationId")) {
                locationId = UUID.fromString(root.get("locationId").asString());
            }
            if (root.hasNonNull("lowStockOnly")) {
                lowStockOnly = root.get("lowStockOnly").asBoolean();
            }
        } catch (RuntimeException ignored) {
            // Validated JSON object stored at creation; fall back safely to null optional fields.
        }
        return new MerchantExportFiltersView(
                job.rangeStartDate(), job.rangeEndDate(), job.timezone().zoneName(), locationId, lowStockOnly);
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record DateWindow(LocalDate startDate, LocalDate endDate) {}

    private record ValidatedExportRequest(
            ExportJobType type,
            AnalyticsTimezone timezone,
            LocalDate startDate,
            LocalDate endDate,
            UUID locationId,
            Boolean lowStockOnly,
            String filtersJson,
            String canonicalFingerprint) {}
}
