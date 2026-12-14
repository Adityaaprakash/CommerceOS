package com.commerceos.orders.application;

import com.commerceos.orders.internal.persistence.ReturnRequestJdbcRepository;
import com.commerceos.orders.internal.persistence.ReturnRequestJdbcRepository.ReturnEvidenceRecord;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.storage.MalwareScannerPort;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Private, server-keyed quarantine upload and scan gate for return evidence. */
@Service
public class ReturnEvidenceService {
    private static final long MAX_BYTES = 10L * 1024L * 1024L;
    private static final Set<String> ALLOWED_TYPES = Set.of("image/jpeg", "image/png", "application/pdf");
    private static final String PENDING_SCAN = "PENDING_SCAN";
    private static final String APPROVED = "APPROVED";
    private static final String REJECTED = "REJECTED";

    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final ReturnRequestJdbcRepository returnRepository;
    private final StoragePort storagePort;
    private final MalwareScannerPort malwareScanner;
    private final MerchantAuthorizationGuard merchantAuthorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final Clock clock;

    public ReturnEvidenceService(
            OrderPaymentAccessPort orderPaymentAccessPort,
            ReturnRequestJdbcRepository returnRepository,
            StoragePort storagePort,
            MalwareScannerPort malwareScanner,
            MerchantAuthorizationGuard merchantAuthorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock) {
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.returnRepository = Objects.requireNonNull(returnRepository, "returnRepository must not be null");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort must not be null");
        this.malwareScanner = Objects.requireNonNull(malwareScanner, "malwareScanner must not be null");
        this.merchantAuthorizationGuard =
                Objects.requireNonNull(merchantAuthorizationGuard, "merchantAuthorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public Upload initiate(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID requestId,
            List<String> guestTokens,
            String contentType,
            long sizeBytes) {
        authorizeShopperRequest(actor, tenantId, requestId, guestTokens);
        return initiateAuthorized(actor, tenantId, requestId, contentType, sizeBytes);
    }

    public Upload initiateMerchant(
            AuthenticatedActor actor, UUID tenantId, UUID requestId, String contentType, long sizeBytes) {
        authorizeMerchant(actor, tenantId);
        requireReturnRequest(tenantId, requestId);
        return initiateAuthorized(actor, tenantId, requestId, contentType, sizeBytes);
    }

    private Upload initiateAuthorized(
            AuthenticatedActor actor, UUID tenantId, UUID requestId, String contentType, long sizeBytes) {
        validateUpload(contentType, sizeBytes);
        UUID evidenceId = UUID.randomUUID();
        UUID uploadId = UUID.randomUUID();
        String finalKey = "return-evidence/approved/" + tenantId + "/" + requestId + "/" + evidenceId;
        String quarantineKey =
                "return-evidence/quarantine/" + tenantId + "/" + requestId + "/" + evidenceId + "/" + uploadId;
        Instant now = clock.instant();
        StoragePort.PresignedUploadAuthorization authorization = storagePort.createPresignedPostUpload(
                new StoredObjectRef(StorageBucketPurpose.QUARANTINE, quarantineKey),
                contentType,
                sizeBytes,
                Duration.ofMinutes(10),
                Map.of("tenant-id", tenantId.toString(), "return-evidence-id", evidenceId.toString()));
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                tenantId,
                () -> returnRepository.insertEvidence(
                        new ReturnEvidenceRecord(
                                evidenceId,
                                tenantId,
                                requestId,
                                finalKey,
                                quarantineKey,
                                uploadId,
                                contentType,
                                sizeBytes,
                                "0".repeat(64),
                                contentType,
                                PENDING_SCAN,
                                actorId(actor, requestId)),
                        now));
        return new Upload(evidenceId, authorization);
    }

    public void complete(AuthenticatedActor actor, UUID tenantId, UUID evidenceId, List<String> guestTokens) {
        ReturnEvidenceRecord evidence = authorizeShopperEvidence(actor, tenantId, evidenceId, guestTokens);
        completeAuthorized(tenantId, evidence);
    }

    public void completeMerchant(AuthenticatedActor actor, UUID tenantId, UUID evidenceId) {
        authorizeMerchant(actor, tenantId);
        completeAuthorized(tenantId, requireEvidence(tenantId, evidenceId));
    }

    private void completeAuthorized(UUID tenantId, ReturnEvidenceRecord evidence) {
        if (!PENDING_SCAN.equals(evidence.status())) {
            return;
        }
        StoredObjectRef quarantine = new StoredObjectRef(StorageBucketPurpose.QUARANTINE, evidence.quarantineKey());
        StoragePort.StorageObjectMetadata metadata = storagePort
                .headObject(quarantine)
                .orElseThrow(() -> CommerceOsException.notFound("Return evidence upload was not found."));
        if (metadata.contentLength() != evidence.expectedSizeBytes()
                || !evidence.expectedContentType().equals(metadata.contentType())) {
            reject(tenantId, evidence, metadata.contentType(), metadata.contentLength());
            throw CommerceOsException.conflict("Return evidence upload does not match its authorized metadata.");
        }
        byte[] bytes = storagePort.readBoundedBytes(quarantine, MAX_BYTES);
        MalwareScannerPort.ScanVerdict verdict = malwareScanner.scan(new ByteArrayInputStream(bytes), MAX_BYTES);
        if (verdict.status() != MalwareScannerPort.ScanStatus.CLEAN) {
            reject(tenantId, evidence, metadata.contentType(), bytes.length);
            throw CommerceOsException.conflict("Return evidence was not approved by the malware scanner.");
        }
        if (!hasExpectedSignature(evidence.expectedContentType(), bytes)) {
            reject(tenantId, evidence, metadata.contentType(), bytes.length);
            throw CommerceOsException.conflict("Return evidence bytes do not match the authorized content type.");
        }
        storagePort.putTrustedBytes(
                new StoredObjectRef(StorageBucketPurpose.MEDIA, evidence.objectKey()),
                evidence.expectedContentType(),
                bytes);
        String hash = sha256(bytes);
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                tenantId,
                () -> returnRepository.updateEvidenceVerdict(
                        tenantId, evidence.id(), APPROVED, hash, evidence.expectedContentType(), bytes.length));
        storagePort.deleteObject(quarantine);
    }

    public StoragePort.PresignedUrl download(
            AuthenticatedActor actor, UUID tenantId, UUID evidenceId, List<String> guestTokens) {
        ReturnEvidenceRecord evidence = authorizeShopperEvidence(actor, tenantId, evidenceId, guestTokens);
        return createApprovedDownload(evidence);
    }

    public StoragePort.PresignedUrl downloadMerchant(AuthenticatedActor actor, UUID tenantId, UUID evidenceId) {
        authorizeMerchant(actor, tenantId);
        return createApprovedDownload(requireEvidence(tenantId, evidenceId));
    }

    private StoragePort.PresignedUrl createApprovedDownload(ReturnEvidenceRecord evidence) {
        if (!APPROVED.equals(evidence.status())) {
            throw CommerceOsException.conflict("Only approved return evidence can be downloaded.");
        }
        return storagePort.createPresignedDownload(
                new StoredObjectRef(StorageBucketPurpose.MEDIA, evidence.objectKey()), Duration.ofMinutes(5));
    }

    private ReturnEvidenceRecord authorizeShopperEvidence(
            AuthenticatedActor actor, UUID tenantId, UUID evidenceId, List<String> guestTokens) {
        ReturnEvidenceRecord evidence = requireEvidence(tenantId, evidenceId);
        authorizeShopperRequest(actor, tenantId, evidence.returnRequestId(), guestTokens);
        return evidence;
    }

    private void authorizeShopperRequest(
            AuthenticatedActor actor, UUID tenantId, UUID requestId, List<String> guestTokens) {
        tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            UUID orderId = returnRepository
                    .findById(tenantId, requestId)
                    .orElseThrow(() -> CommerceOsException.notFound("Return request was not found."))
                    .orderId();
            orderPaymentAccessPort.authorizeAndInspectForPayment(
                    actor, tenantId, orderId, guestTokens, Duration.ZERO, false);
            return null;
        });
    }

    private ReturnEvidenceRecord requireEvidence(UUID tenantId, UUID evidenceId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> returnRepository
                        .findEvidence(tenantId, evidenceId)
                        .orElseThrow(() -> CommerceOsException.notFound("Return evidence was not found.")));
    }

    private com.commerceos.orders.domain.ReturnRequest requireReturnRequest(UUID tenantId, UUID requestId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> returnRepository
                        .findById(tenantId, requestId)
                        .orElseThrow(() -> CommerceOsException.notFound("Return request was not found.")));
    }

    private void authorizeMerchant(AuthenticatedActor actor, UUID tenantId) {
        merchantAuthorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
    }

    private void reject(UUID tenantId, ReturnEvidenceRecord evidence, String contentType, long sizeBytes) {
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                tenantId,
                () -> returnRepository.updateEvidenceVerdict(
                        tenantId, evidence.id(), REJECTED, "0".repeat(64), contentType, sizeBytes));
        storagePort.deleteObject(new StoredObjectRef(StorageBucketPurpose.QUARANTINE, evidence.quarantineKey()));
    }

    private static void validateUpload(String contentType, long sizeBytes) {
        if (!ALLOWED_TYPES.contains(contentType) || sizeBytes <= 0 || sizeBytes > MAX_BYTES) {
            throw CommerceOsException.conflict("Unsupported return evidence upload.");
        }
    }

    private static String actorId(AuthenticatedActor actor, UUID requestId) {
        return actor == null ? "guest:" + requestId : actor.userId().toString();
    }

    private static boolean hasExpectedSignature(String contentType, byte[] bytes) {
        return switch (contentType) {
            case "image/jpeg" -> isJpeg(bytes);
            case "image/png" -> isPng(bytes);
            case "application/pdf" -> isPdf(bytes);
            default -> false;
        };
    }

    private static boolean isJpeg(byte[] bytes) {
        return bytes.length >= 3 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8 && bytes[2] == (byte) 0xff;
    }

    private static boolean isPng(byte[] bytes) {
        return bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4e && bytes[3] == 0x47;
    }

    private static boolean isPdf(byte[] bytes) {
        return bytes.length >= 5
                && bytes[0] == 0x25
                && bytes[1] == 0x50
                && bytes[2] == 0x44
                && bytes[3] == 0x46
                && bytes[4] == 0x2d;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    public record Upload(UUID evidenceId, StoragePort.PresignedUploadAuthorization authorization) {}
}
