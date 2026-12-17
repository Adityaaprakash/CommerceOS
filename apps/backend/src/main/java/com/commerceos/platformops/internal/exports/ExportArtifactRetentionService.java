package com.commerceos.platformops.internal.exports;

import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Bounded retention cleanup service for expired private merchant CSV export artifacts.
 *
 * <p>Executes in three strictly separated phases: (1) short DB TX marking expired {@code READY}
 * jobs as {@code EXPIRED} / {@code CLEANUP_PENDING} while keeping {@code object_key}, (2)
 * off-transaction S3 deletion restricted to validated tenant export object keys under {@link
 * StorageBucketPurpose#EXPORTS}, and (3) short DB TX transitioning confirmed deletions to {@code
 * CLEANED} while preserving immutable job and audit records. Failed deletions remain {@code
 * CLEANUP_PENDING} for safe idempotent retry.
 */
@Service
public class ExportArtifactRetentionService {

    private static final Logger LOG = LoggerFactory.getLogger(ExportArtifactRetentionService.class);

    private final ExportJobJdbcRepository repository;
    private final StoragePort storagePort;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final ExportMetrics metrics;
    private final Clock clock;

    public ExportArtifactRetentionService(
            ExportJobJdbcRepository repository,
            StoragePort storagePort,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            ExportMetrics metrics,
            Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public int cleanupExpiredArtifactsForTenant(UUID tenantId, Instant now, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        int bounded = Math.max(1, Math.min(batchSize, 500));

        List<ExportJobRecord> claimed = tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> repository.claimExpiredArtifactsForCleanup(tenantId, now, bounded));
        if (claimed.isEmpty()) {
            return 0;
        }

        int cleanedCount = 0;
        for (ExportJobRecord job : claimed) {
            if (cleanupSingleClaimedJob(tenantId, job)) {
                cleanedCount++;
            }
        }
        metrics.recordArtifactsCleaned(cleanedCount);
        return cleanedCount;
    }

    private boolean cleanupSingleClaimedJob(UUID tenantId, ExportJobRecord job) {
        String objectKey = job.objectKey();
        if (objectKey == null || objectKey.isBlank()) {
            return true;
        }
        if (!ExportJobProcessor.isOwnedTenantExportObjectKey(tenantId, job.id(), objectKey)) {
            LOG.warn("Refusing export artifact deletion for non-owned object key boundary on exportId={}", job.id());
            return false;
        }
        try {
            storagePort.deleteObject(new StoredObjectRef(StorageBucketPurpose.EXPORTS, objectKey));
        } catch (RuntimeException ex) {
            // Preserve CLEANUP_PENDING so subsequent bounded retention cycles retry idempotently.
            LOG.warn(
                    "Deferred export artifact cleanup due to storage error on exportId={}: {}",
                    job.id(),
                    ex.getClass().getSimpleName());
            return false;
        }

        Instant cleanedAt = clock.instant();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            boolean marked = repository.markArtifactCleaned(tenantId, job.id(), objectKey, cleanedAt);
            if (marked) {
                Map<String, Object> auditMeta = new LinkedHashMap<>();
                auditMeta.put("exportType", job.type().name());
                if (job.expiresAt() != null) {
                    auditMeta.put("expiredAt", job.expiresAt().toString());
                }
                auditMeta.put("cleanedAt", cleanedAt.toString());
                auditRecorder.recordTenant(new TenantAuditEntry(
                        tenantId,
                        "retention-worker",
                        ActorType.SYSTEM,
                        null,
                        "exports.artifact_cleaned",
                        "export_job:" + job.id(),
                        AuditResult.SUCCESS,
                        auditMeta,
                        cleanedAt,
                        null));
            }
            return marked;
        });
    }
}
