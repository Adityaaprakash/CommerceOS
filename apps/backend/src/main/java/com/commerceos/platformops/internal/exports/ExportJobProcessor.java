package com.commerceos.platformops.internal.exports;

import com.commerceos.platformops.internal.exports.ExportCsvReportGenerator.GeneratedExportReport;
import com.commerceos.platformops.internal.exports.ExportJobJdbcRepository.ReadyArtifactMetadata;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.ExportLimitExceededException;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.SerializedCsvArtifact;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoragePort.StorageUnavailableException;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

/**
 * Bounded asynchronous merchant CSV export worker executing short PostgreSQL {@code FOR UPDATE SKIP LOCKED}
 * claim transactions, off-transaction streaming CSV generation and private S3 storage upload with
 * attempt-fenced object keys, and claim-token-fenced finalization with automatic orphan cleanup on
 * stale-claim rejection or database rollback.
 */
@Service
@EnableConfigurationProperties(ExportProperties.class)
public class ExportJobProcessor {

    private static final Logger LOG = LoggerFactory.getLogger(ExportJobProcessor.class);
    public static final String EXPORT_KEY_PREFIX = "tenants/";

    private final ExportProperties properties;
    private final TenantDirectory tenantDirectory;
    private final ExportJobJdbcRepository repository;
    private final ExportCsvReportGenerator reportGenerator;
    private final StoragePort storagePort;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final ExportMetrics metrics;
    private final Clock clock;
    private final AtomicReference<UUID> lastTenantCursor = new AtomicReference<>();
    private final AtomicBoolean cycleInProgress = new AtomicBoolean(false);

    public ExportJobProcessor(
            ExportProperties properties,
            TenantDirectory tenantDirectory,
            ExportJobJdbcRepository repository,
            ExportCsvReportGenerator reportGenerator,
            StoragePort storagePort,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            ExportMetrics metrics,
            Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.reportGenerator = Objects.requireNonNull(reportGenerator, "reportGenerator must not be null");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public record ExportCycleOutcome(
            boolean executed, int tenantsVisited, int jobsCompleted, int jobsRetried, int jobsFailed) {

        public static ExportCycleOutcome skipped() {
            return new ExportCycleOutcome(false, 0, 0, 0, 0);
        }
    }

    public record TenantExportBatchOutcome(int jobsClaimed, int jobsCompleted, int jobsRetried, int jobsFailed) {}

    public ExportCycleOutcome runBoundedCycle() {
        if (!properties.enabled() || !cycleInProgress.compareAndSet(false, true)) {
            return ExportCycleOutcome.skipped();
        }
        try {
            UUID cursor = lastTenantCursor.get();
            List<UUID> tenants = tenantDirectory.findContinuityTenantIds(properties.maxTenantsPerCycle(), cursor);
            if (tenants.isEmpty() && cursor != null) {
                lastTenantCursor.set(null);
                tenants = tenantDirectory.findContinuityTenantIds(properties.maxTenantsPerCycle(), null);
            }
            if (tenants.isEmpty()) {
                return new ExportCycleOutcome(true, 0, 0, 0, 0);
            }
            int completed = 0;
            int retried = 0;
            int failed = 0;
            for (UUID tenantId : tenants) {
                try {
                    TenantExportBatchOutcome out = processTenantBatch(tenantId);
                    completed += out.jobsCompleted();
                    retried += out.jobsRetried();
                    failed += out.jobsFailed();
                } catch (RuntimeException ex) {
                    LOG.warn(
                            "Export worker tenant batch failed for tenant={}: {}",
                            tenantId,
                            ex.getClass().getSimpleName());
                }
            }
            lastTenantCursor.set(tenants.size() < properties.maxTenantsPerCycle() ? null : tenants.getLast());
            return new ExportCycleOutcome(true, tenants.size(), completed, retried, failed);
        } finally {
            cycleInProgress.set(false);
        }
    }

    public TenantExportBatchOutcome processTenantBatch(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Instant claimNow = clock.instant();
        Instant leaseUntil = claimNow.plus(properties.leaseDuration());

        record ClaimResult(int exhaustedFailures, List<ExportJobRecord> claimed) {}
        ClaimResult claimResult = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            int exhausted = repository.failExhaustedExpiredLeases(tenantId, properties.maxAttempts(), claimNow);
            List<ExportJobRecord> claimedJobs = repository.claimDueJobs(
                    tenantId, properties.maxAttempts(), properties.batchSize(), leaseUntil, claimNow);
            return new ClaimResult(exhausted, claimedJobs);
        });

        int completed = 0;
        int retried = 0;
        int failed = claimResult.exhaustedFailures();
        for (ExportJobRecord claimed : claimResult.claimed()) {
            SingleJobOutcome outcome = executeClaimedJob(claimed);
            switch (outcome) {
                case COMPLETED -> completed++;
                case RETRIED -> retried++;
                case FAILED -> failed++;
                case STALE_IGNORED -> {
                    // Superseded by newer claim; orphan storage object cleaned up safely.
                }
            }
        }
        return new TenantExportBatchOutcome(claimResult.claimed().size(), completed, retried, failed);
    }

    public SingleJobOutcome executeClaimedJob(ExportJobRecord claimed) {
        Objects.requireNonNull(claimed, "claimed must not be null");
        UUID claimToken = Objects.requireNonNull(claimed.claimToken(), "claimed job requires claimToken");
        Instant started = clock.instant();
        String fileName = deriveSafeFileName(claimed);
        String objectKey =
                deriveAttemptScopedObjectKey(claimed.tenantId(), claimed.id(), claimed.attemptCount(), fileName);
        StoredObjectRef objectRef = new StoredObjectRef(StorageBucketPurpose.EXPORTS, objectKey);

        boolean uploadedToStorage = false;
        try {
            GeneratedExportReport generated =
                    reportGenerator.generate(claimed, started, properties.maxRows(), properties.maxBytes());
            SerializedCsvArtifact artifact = generated.artifact();
            storagePort.putTrustedBytes(objectRef, FormulaSafeCsvSerializer.CSV_CONTENT_TYPE, artifact.utf8Bytes());
            uploadedToStorage = true;

            Instant completedAt = clock.instant();
            Instant expiresAt = completedAt.plus(properties.artifactTtl());
            ReadyArtifactMetadata meta = new ReadyArtifactMetadata(
                    generated.sourceWatermarkSeq(),
                    generated.snapshotAt(),
                    objectKey,
                    fileName,
                    FormulaSafeCsvSerializer.CSV_CONTENT_TYPE,
                    artifact.dataRowCount(),
                    artifact.byteSize(),
                    artifact.sha256Hex(),
                    expiresAt);

            boolean finalized = finalizeReadyInTransaction(claimed, claimToken, meta, completedAt);
            if (!finalized) {
                deleteAttemptObjectQuietly(objectRef);
                return SingleJobOutcome.STALE_IGNORED;
            }
            metrics.recordCompleted(
                    claimed.type(),
                    artifact.dataRowCount(),
                    artifact.byteSize(),
                    Duration.between(started, completedAt));
            return SingleJobOutcome.COMPLETED;
        } catch (ExportLimitExceededException ex) {
            if (uploadedToStorage) {
                deleteAttemptObjectQuietly(objectRef);
            }
            return handlePermanentFailure(claimed, claimToken, ex.errorCode());
        } catch (StorageUnavailableException ex) {
            if (uploadedToStorage) {
                deleteAttemptObjectQuietly(objectRef);
            }
            return handleTransientOrTerminalFailure(claimed, claimToken, "STORAGE_UNAVAILABLE");
        } catch (RuntimeException ex) {
            if (uploadedToStorage) {
                deleteAttemptObjectQuietly(objectRef);
            }
            return handleTransientOrTerminalFailure(claimed, claimToken, "EXPORT_GENERATION_FAILED");
        }
    }

    private boolean finalizeReadyInTransaction(
            ExportJobRecord claimed, UUID claimToken, ReadyArtifactMetadata meta, Instant completedAt) {
        return tenantTxExecutor.executeInTenantTransaction(claimed.tenantId(), () -> {
            boolean updated =
                    repository.markReadyFenced(claimed.tenantId(), claimed.id(), claimToken, meta, completedAt);
            if (updated) {
                Map<String, Object> auditMeta = new LinkedHashMap<>();
                auditMeta.put("exportType", claimed.type().name());
                auditMeta.put("timezone", claimed.timezone().zoneName());
                auditMeta.put("attemptCount", claimed.attemptCount());
                auditMeta.put("rowCount", meta.rowCount());
                auditMeta.put("fileSizeBytes", meta.fileSizeBytes());
                auditMeta.put("expiresAt", meta.expiresAt().toString());
                auditRecorder.recordTenant(new TenantAuditEntry(
                        claimed.tenantId(),
                        "export-worker",
                        ActorType.SYSTEM,
                        null,
                        "exports.job_completed",
                        "export_job:" + claimed.id(),
                        AuditResult.SUCCESS,
                        auditMeta,
                        completedAt,
                        null));
            }
            return updated;
        });
    }

    private SingleJobOutcome handlePermanentFailure(ExportJobRecord claimed, UUID claimToken, String errorCode) {
        Instant now = clock.instant();
        boolean updated = tenantTxExecutor.executeInTenantTransaction(claimed.tenantId(), () -> {
            boolean marked = repository.markFailedFenced(claimed.tenantId(), claimed.id(), claimToken, errorCode, now);
            if (marked) {
                recordFailureAudit(claimed, errorCode, now);
            }
            return marked;
        });
        if (!updated) {
            return SingleJobOutcome.STALE_IGNORED;
        }
        metrics.recordFailed(claimed.type(), errorCode);
        return SingleJobOutcome.FAILED;
    }

    private SingleJobOutcome handleTransientOrTerminalFailure(
            ExportJobRecord claimed, UUID claimToken, String errorCode) {
        Instant now = clock.instant();
        if (claimed.attemptCount() < properties.maxAttempts()) {
            Instant nextAttemptAt = now.plus(computeBackoffDelay(claimed.attemptCount()));
            boolean updated = tenantTxExecutor.executeInTenantTransaction(
                    claimed.tenantId(),
                    () -> repository.markRetryFenced(
                            claimed.tenantId(), claimed.id(), claimToken, nextAttemptAt, errorCode, now));
            if (!updated) {
                return SingleJobOutcome.STALE_IGNORED;
            }
            metrics.recordRetried(claimed.type(), errorCode);
            return SingleJobOutcome.RETRIED;
        }
        return handlePermanentFailure(claimed, claimToken, errorCode);
    }

    private void recordFailureAudit(ExportJobRecord claimed, String errorCode, Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                claimed.tenantId(),
                "export-worker",
                ActorType.SYSTEM,
                null,
                "exports.job_failed",
                "export_job:" + claimed.id(),
                AuditResult.FAILURE,
                Map.of(
                        "exportType", claimed.type().name(),
                        "attemptCount", claimed.attemptCount(),
                        "safeError", errorCode),
                now,
                null));
    }

    private Duration computeBackoffDelay(int attemptCount) {
        long baseMillis = Math.max(100L, properties.baseRetryDelay().toMillis());
        long maxMillis = Math.max(baseMillis, properties.maxRetryDelay().toMillis());
        int shift = Math.max(0, Math.min(attemptCount - 1, 10));
        long candidate = baseMillis * (1L << shift);
        return Duration.ofMillis(Math.min(candidate, maxMillis));
    }

    private void deleteAttemptObjectQuietly(StoredObjectRef objectRef) {
        try {
            storagePort.deleteObject(objectRef);
        } catch (RuntimeException ex) {
            LOG.warn(
                    "Best-effort orphan export artifact cleanup failed: {}",
                    ex.getClass().getSimpleName());
        }
    }

    public static String deriveSafeFileName(ExportJobRecord job) {
        String shortId = job.id().toString().substring(0, 8);
        if (job.rangeStartDate() != null && job.rangeEndDate() != null) {
            return "commerceos-"
                    + job.type().fileSlug()
                    + "-"
                    + job.rangeStartDate()
                    + "-to-"
                    + job.rangeEndDate()
                    + "-"
                    + shortId
                    + ".csv";
        }
        return "commerceos-" + job.type().fileSlug() + "-snapshot-" + shortId + ".csv";
    }

    public static String deriveAttemptScopedObjectKey(
            UUID tenantId, UUID jobId, int attemptCount, String safeFileName) {
        return EXPORT_KEY_PREFIX + tenantId + "/exports/" + jobId + "/attempt-" + attemptCount + "/" + safeFileName;
    }

    public static boolean isOwnedTenantExportObjectKey(UUID tenantId, UUID jobId, String objectKey) {
        if (tenantId == null || jobId == null || objectKey == null || objectKey.isBlank()) {
            return false;
        }
        String expectedPrefix = EXPORT_KEY_PREFIX + tenantId + "/exports/" + jobId + "/";
        return objectKey.startsWith(expectedPrefix) && !objectKey.contains("..");
    }

    public enum SingleJobOutcome {
        COMPLETED,
        RETRIED,
        FAILED,
        STALE_IGNORED
    }
}
