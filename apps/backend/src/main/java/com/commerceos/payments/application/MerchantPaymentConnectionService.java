package com.commerceos.payments.application;

import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.application.MerchantPaymentDtos.PaymentConnectionListResponse;
import com.commerceos.payments.application.MerchantPaymentDtos.PaymentConnectionTestResponse;
import com.commerceos.payments.application.MerchantPaymentDtos.PaymentConnectionView;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentConnectionStatus;
import com.commerceos.payments.domain.PaymentConnectionValidationStatus;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.persistence.PaymentAttemptJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService.EnvelopeCiphertext;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService.WebhookSecretsBundle;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * RBAC and step-up MFA-enforced service managing tenant-scoped merchant payment connections
 * ({@code TEST} / {@code LIVE}), envelope-encrypted credentials, and safe credential rotation.
 */
@Service
public class MerchantPaymentConnectionService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final PaymentConnectionJdbcRepository connectionRepository;
    private final PaymentAttemptJdbcRepository attemptRepository;
    private final RefundRecordJdbcRepository refundRepository;
    private final PaymentEnvelopeCryptoService cryptoService;
    private final PaymentProperties properties;
    private final AuditRecorder auditRecorder;
    private final ObjectProvider<PaymentConnectionHealthValidator> healthValidatorProvider;

    /**
     * Port hook implemented in Batch 6B.2 to validate merchant credentials against Razorpay
     * outside database transactions.
     */
    @FunctionalInterface
    public interface PaymentConnectionHealthValidator {
        ValidationOutcome validate(PaymentProvider provider, PaymentMode mode, PaymentCredentialsPayload credentials);

        record ValidationOutcome(boolean valid, String safeErrorCode, String safeSummary) {}
    }

    public MerchantPaymentConnectionService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            PaymentConnectionJdbcRepository connectionRepository,
            PaymentAttemptJdbcRepository attemptRepository,
            RefundRecordJdbcRepository refundRepository,
            PaymentEnvelopeCryptoService cryptoService,
            PaymentProperties properties,
            AuditRecorder auditRecorder,
            ObjectProvider<PaymentConnectionHealthValidator> healthValidatorProvider) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.attemptRepository = Objects.requireNonNull(attemptRepository, "attemptRepository must not be null");
        this.refundRepository = Objects.requireNonNull(refundRepository, "refundRepository must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.healthValidatorProvider =
                Objects.requireNonNull(healthValidatorProvider, "healthValidatorProvider must not be null");
    }

    public PaymentConnectionListResponse listConnections(AuthenticatedActor actor, UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);
        List<PaymentConnectionView> views = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> connectionRepository.listByTenant(tenantId).stream()
                        .map(PaymentConnectionView::fromDomain)
                        .toList());
        return new PaymentConnectionListResponse(views);
    }

    public PaymentConnectionView getConnection(AuthenticatedActor actor, UUID tenantId, UUID connectionId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);
        PaymentConnection conn = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> connectionRepository
                        .findById(tenantId, connectionId)
                        .orElseThrow(() -> CommerceOsException.notFound("Payment connection was not found.")));
        return PaymentConnectionView.fromDomain(conn);
    }

    public PaymentConnectionView configureOrRotateConnection(
            AuthenticatedActor actor, UUID tenantId, ConfigurePaymentConnectionRequest request, Long ifMatchVersion) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");

        PaymentConnection.validateInputCredentials(
                request.provider(),
                request.mode(),
                request.externalAccountId(),
                request.keyId(),
                request.keySecret(),
                request.webhookSecret());

        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INTEGRATIONS_MANAGE);

            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            String trimmedAccount = request.externalAccountId().trim();
            String trimmedKeyId = request.keyId().trim();
            String trimmedSecret = request.keySecret().trim();
            String trimmedWebhookSecret =
                    request.webhookSecret() == null || request.webhookSecret().isBlank()
                            ? null
                            : request.webhookSecret().trim();
            PaymentCredentialsPayload credPayload =
                    new PaymentCredentialsPayload(trimmedKeyId, trimmedSecret, trimmedWebhookSecret);

            Optional<PaymentConnection> existingOpt = connectionRepository.lockActiveByTenantProviderAndModeForUpdate(
                    tenantId, request.provider(), request.mode());
            if (existingOpt.isEmpty()) {
                if (ifMatchVersion != null) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED,
                            "Payment connection version precondition failed; no active connection exists.");
                }
                UUID connId = UUID.randomUUID();
                String connRef = generateConnectionRef();
                long initialCredVersion = 1L;
                EnvelopeCiphertext credEnv = cryptoService.encryptCredentials(
                        tenantId, connId, initialCredVersion, request.mode(), credPayload);
                EnvelopeCiphertext webhookEnv = cryptoService.encryptWebhookSecret(
                        tenantId, connId, initialCredVersion, request.mode(), trimmedWebhookSecret);

                PaymentConnection created = new PaymentConnection(
                        connId,
                        tenantId,
                        connRef,
                        request.provider(),
                        request.mode(),
                        trimmedAccount,
                        PaymentConnection.maskKeyId(trimmedKeyId),
                        credEnv.ciphertext(),
                        webhookEnv != null ? webhookEnv.ciphertext() : null,
                        credEnv.encryptionKeyId(),
                        initialCredVersion,
                        PaymentConnectionStatus.ACTIVE,
                        PaymentConnectionValidationStatus.UNVERIFIED,
                        null,
                        null,
                        1L,
                        dbNow,
                        dbNow);
                connectionRepository.insert(created);
                recordAudit(tenantId, workspace.merchantUserId(), "PAYMENT_CONNECTION_CREATED", created, dbNow);
                return PaymentConnectionView.fromDomain(created);
            }

            PaymentConnection current = existingOpt.get();
            if (ifMatchVersion == null || current.version() != ifMatchVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED,
                        "Payment connection ETag/version mismatch; reload and retry.");
            }
            if (!current.externalAccountId().equals(trimmedAccount)
                    && (attemptRepository.hasUnresolvedAttemptsForConnection(tenantId, current.id())
                            || refundRepository.hasUnresolvedRefundsForConnection(tenantId, current.id()))) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Cannot replace externalAccountId while unresolved payment attempts or refunds exist.");
            }

            long nextCredVersion = current.credentialVersion() + 1L;
            long nextVersion = current.version() + 1L;
            EnvelopeCiphertext credEnv = cryptoService.encryptCredentials(
                    tenantId, current.id(), nextCredVersion, current.mode(), credPayload);
            WebhookRotationState whState = resolveWebhookRotationState(current, trimmedWebhookSecret, dbNow);

            PaymentConnection rotated = new PaymentConnection(
                    current.id(),
                    tenantId,
                    current.connectionRef(),
                    current.provider(),
                    current.mode(),
                    trimmedAccount,
                    PaymentConnection.maskKeyId(trimmedKeyId),
                    credEnv.ciphertext(),
                    whState.activeEncrypted(),
                    whState.activeVersion(),
                    whState.prevEncrypted(),
                    whState.prevVersion(),
                    whState.prevExpiresAt(),
                    credEnv.encryptionKeyId(),
                    nextCredVersion,
                    current.status(),
                    PaymentConnectionValidationStatus.UNVERIFIED,
                    null,
                    null,
                    nextVersion,
                    current.createdAt(),
                    dbNow);
            if (connectionRepository.updateRotatedCredentials(rotated, current.version()) != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent payment connection modification detected.");
            }
            recordAudit(tenantId, workspace.merchantUserId(), "PAYMENT_CONNECTION_CREDENTIALS_ROTATED", rotated, dbNow);
            return PaymentConnectionView.fromDomain(rotated);
        });
    }

    private WebhookRotationState resolveWebhookRotationState(
            PaymentConnection current, String incomingSecret, Instant dbNow) {
        if (incomingSecret == null) {
            return retainExistingPreviousIfActive(current, dbNow);
        }
        if (current.encryptedWebhookSecret() != null) {
            WebhookSecretsBundle existing = cryptoService.decryptWebhookSecrets(
                    current.tenantId(),
                    current.id(),
                    current.mode(),
                    current.encryptedWebhookSecret(),
                    current.webhookSecretVersion(),
                    null,
                    null);
            if (existing.active() != null
                    && MessageDigest.isEqual(
                            existing.active().secret().getBytes(StandardCharsets.UTF_8),
                            incomingSecret.getBytes(StandardCharsets.UTF_8))) {
                return retainExistingPreviousIfActive(current, dbNow);
            }
            long nextWebhookVer = current.webhookSecretVersion() + 1L;
            EnvelopeCiphertext newWhEnv = cryptoService.encryptWebhookSecret(
                    current.tenantId(), current.id(), nextWebhookVer, current.mode(), incomingSecret);
            return new WebhookRotationState(
                    newWhEnv.ciphertext(),
                    nextWebhookVer,
                    current.encryptedWebhookSecret(),
                    current.webhookSecretVersion(),
                    dbNow.plus(properties.webhook().previousSecretGraceWindow()));
        }
        long nextWebhookVer = current.webhookSecretVersion() + 1L;
        EnvelopeCiphertext newWhEnv = cryptoService.encryptWebhookSecret(
                current.tenantId(), current.id(), nextWebhookVer, current.mode(), incomingSecret);
        return new WebhookRotationState(newWhEnv.ciphertext(), nextWebhookVer, null, null, null);
    }

    private static WebhookRotationState retainExistingPreviousIfActive(PaymentConnection current, Instant dbNow) {
        boolean prevValid = current.previousEncryptedWebhookSecret() != null
                && current.previousWebhookSecretExpiresAt() != null
                && current.previousWebhookSecretExpiresAt().isAfter(dbNow);
        return new WebhookRotationState(
                current.encryptedWebhookSecret(),
                current.webhookSecretVersion(),
                prevValid ? current.previousEncryptedWebhookSecret() : null,
                prevValid ? current.previousWebhookSecretVersion() : null,
                prevValid ? current.previousWebhookSecretExpiresAt() : null);
    }

    private record WebhookRotationState(
            String activeEncrypted,
            long activeVersion,
            String prevEncrypted,
            Long prevVersion,
            Instant prevExpiresAt) {}

    public PaymentConnectionTestResponse testActiveConnection(
            AuthenticatedActor actor, UUID tenantId, PaymentMode mode) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(mode, "mode must not be null");

        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);

        PaymentConnectionHealthValidator validator = healthValidatorProvider.getIfAvailable();
        if (validator == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.PROVIDER_UNAVAILABLE, "Payment gateway validator is unavailable.");
        }

        // Phase 1 TX: load connection and decrypt credentials cleanly without keeping TX open across HTTP I/O.
        record LoadedConnection(PaymentConnection connection, PaymentCredentialsPayload credentials) {}
        LoadedConnection loaded = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            PaymentConnection conn = connectionRepository
                    .findActiveByTenantProviderAndMode(tenantId, PaymentProvider.RAZORPAY, mode)
                    .orElseThrow(() -> CommerceOsException.of(
                            ApiErrorCode.PAYMENT_CONNECTION_UNAVAILABLE,
                            "No active " + mode + " payment connection is configured."));
            PaymentCredentialsPayload creds = cryptoService.decryptCredentials(
                    tenantId,
                    conn.id(),
                    conn.credentialVersion(),
                    conn.webhookSecretVersion(),
                    conn.mode(),
                    conn.encryptedCredentials(),
                    conn.encryptedWebhookSecret());
            return new LoadedConnection(conn, creds);
        });

        // External HTTP validation executed strictly outside database transactions.
        PaymentConnectionHealthValidator.ValidationOutcome outcome = validator.validate(
                loaded.connection().provider(), loaded.connection().mode(), loaded.credentials());

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INTEGRATIONS_MANAGE);
            PaymentConnection locked = connectionRepository
                    .lockByIdForUpdate(tenantId, loaded.connection().id())
                    .orElseThrow(() -> CommerceOsException.notFound("Payment connection was not found."));
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            if (locked.credentialVersion() != loaded.connection().credentialVersion()) {
                throw CommerceOsException.conflict("Payment credentials rotated during validation; retry check.");
            }
            PaymentConnectionValidationStatus newValidationStatus = outcome.valid()
                    ? PaymentConnectionValidationStatus.VERIFIED
                    : PaymentConnectionValidationStatus.INVALID;
            String safeErr = outcome.valid() ? null : SafeMetadataSanitizer.sanitizeSummary(outcome.safeSummary(), 255);
            connectionRepository.updateValidationResult(
                    tenantId, locked.id(), locked.version(), newValidationStatus, dbNow, safeErr, dbNow);
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    outcome.valid() ? "PAYMENT_CONNECTION_VERIFIED" : "PAYMENT_CONNECTION_VALIDATION_FAILED",
                    locked,
                    dbNow);
            return new PaymentConnectionTestResponse(
                    locked.id(),
                    locked.connectionRef(),
                    locked.mode(),
                    newValidationStatus,
                    dbNow,
                    outcome.valid() ? "Credentials verified." : safeErr,
                    locked.version() + 1L);
        });
    }

    public PaymentConnectionView disableConnection(
            AuthenticatedActor actor, UUID tenantId, UUID connectionId, Long ifMatchVersion) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INTEGRATIONS_MANAGE);
            PaymentConnection current = connectionRepository
                    .lockByIdForUpdate(tenantId, connectionId)
                    .orElseThrow(() -> CommerceOsException.notFound("Payment connection was not found."));
            if (ifMatchVersion == null || current.version() != ifMatchVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED,
                        "Payment connection ETag/version mismatch; reload and retry.");
            }
            if (attemptRepository.hasUnresolvedAttemptsForConnection(tenantId, current.id())
                    || refundRepository.hasUnresolvedRefundsForConnection(tenantId, current.id())) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Cannot disable connection while unresolved payment attempts or refunds exist.");
            }
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            if (current.status() != PaymentConnectionStatus.DISABLED) {
                if (connectionRepository.updateStatus(
                                tenantId, current.id(), current.version(), PaymentConnectionStatus.DISABLED, dbNow)
                        != 1) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED, "Concurrent payment connection update detected.");
                }
            }
            PaymentConnection updated =
                    connectionRepository.findById(tenantId, current.id()).orElseThrow();
            recordAudit(tenantId, workspace.merchantUserId(), "PAYMENT_CONNECTION_DISABLED", updated, dbNow);
            return PaymentConnectionView.fromDomain(updated);
        });
    }

    private void recordAudit(UUID tenantId, UUID merchantUserId, String action, PaymentConnection conn, Instant now) {
        Map<String, Object> safeMeta = new LinkedHashMap<>();
        safeMeta.put("connectionId", conn.id().toString());
        safeMeta.put("connectionRef", conn.connectionRef());
        safeMeta.put("provider", conn.provider().name());
        safeMeta.put("mode", conn.mode().name());
        safeMeta.put("keyIdMasked", conn.keyIdMasked());
        safeMeta.put("credentialVersion", conn.credentialVersion());
        safeMeta.put("encryptionKeyId", conn.encryptionKeyId());
        safeMeta.put("status", conn.status().name());
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                merchantUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "payment_connection:" + conn.id(),
                AuditResult.SUCCESS,
                safeMeta,
                now,
                MDC.get("correlationId")));
    }

    private static String generateConnectionRef() {
        byte[] bytes = new byte[12];
        SECURE_RANDOM.nextBytes(bytes);
        return "pconn_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
