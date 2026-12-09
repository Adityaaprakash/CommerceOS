package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.application.MerchantShippingDtos.ConfigureShippingConnectionRequest;
import com.commerceos.fulfilment.application.MerchantShippingDtos.ShippingConnectionListResponse;
import com.commerceos.fulfilment.application.MerchantShippingDtos.ShippingConnectionTestResponse;
import com.commerceos.fulfilment.application.MerchantShippingDtos.ShippingConnectionView;
import com.commerceos.fulfilment.application.ShippingProviderPort.ValidationOutcome;
import com.commerceos.fulfilment.domain.ShippingConnection;
import com.commerceos.fulfilment.domain.ShippingConnectionStatus;
import com.commerceos.fulfilment.domain.ShippingConnectionValidationStatus;
import com.commerceos.fulfilment.domain.ShippingCredentialsPayload;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.internal.config.ShippingProperties;
import com.commerceos.fulfilment.internal.persistence.ShippingConnectionJdbcRepository;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService.EnvelopeCiphertext;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService.WebhookSecretsBundle;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * RBAC and step-up MFA-enforced service managing tenant-scoped merchant shipping connections
 * ({@code TEST} / {@code LIVE}), envelope-encrypted credentials, and safe credential/webhook rotation.
 */
@Service
public class MerchantShippingConnectionService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ShippingConnectionJdbcRepository connectionRepository;
    private final ShippingEnvelopeCryptoService cryptoService;
    private final ShippingProperties properties;
    private final AuditRecorder auditRecorder;
    private final List<ShippingProviderPort> providerPorts;
    private final ObjectProvider<ShippingOperationBlocker> operationBlockerProvider;

    /**
     * Hook implemented in Batch 7B.2 to block connection disable or account change when unresolved
     * external provider operations remain active.
     */
    @FunctionalInterface
    public interface ShippingOperationBlocker {
        boolean hasUnresolvedOperationsForConnection(UUID tenantId, UUID connectionId);
    }

    public MerchantShippingConnectionService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            ShippingConnectionJdbcRepository connectionRepository,
            ShippingEnvelopeCryptoService cryptoService,
            ShippingProperties properties,
            AuditRecorder auditRecorder,
            List<ShippingProviderPort> providerPorts,
            ObjectProvider<ShippingOperationBlocker> operationBlockerProvider) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.providerPorts = providerPorts == null ? List.of() : List.copyOf(providerPorts);
        this.operationBlockerProvider =
                Objects.requireNonNull(operationBlockerProvider, "operationBlockerProvider must not be null");
    }

    public ShippingConnectionListResponse listConnections(AuthenticatedActor actor, UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);
        List<ShippingConnectionView> views = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> connectionRepository.listByTenant(tenantId).stream()
                        .map(ShippingConnectionView::fromDomain)
                        .toList());
        return new ShippingConnectionListResponse(views);
    }

    public ShippingConnectionView getConnection(AuthenticatedActor actor, UUID tenantId, UUID connectionId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);
        ShippingConnection conn = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> connectionRepository
                        .findById(tenantId, connectionId)
                        .orElseThrow(() -> CommerceOsException.notFound("Shipping connection was not found.")));
        return ShippingConnectionView.fromDomain(conn);
    }

    public ShippingConnectionView configureOrRotateConnection(
            AuthenticatedActor actor, UUID tenantId, ConfigureShippingConnectionRequest request, Long ifMatchVersion) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");

        ShippingConnection.validateInputCredentials(
                request.provider(),
                request.mode(),
                request.externalAccountId(),
                request.pickupLocationName(),
                request.apiEmail(),
                request.apiPassword(),
                request.webhookSecret());

        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INTEGRATIONS_MANAGE);

            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            Optional<ShippingConnection> existingOpt = connectionRepository.lockActiveByTenantProviderAndModeForUpdate(
                    tenantId, request.provider(), request.mode());
            if (existingOpt.isEmpty()) {
                return createNewConnection(tenantId, workspace.merchantUserId(), request, ifMatchVersion, dbNow);
            }
            return rotateExistingConnection(
                    tenantId, workspace.merchantUserId(), existingOpt.get(), request, ifMatchVersion, dbNow);
        });
    }

    private ShippingConnectionView createNewConnection(
            UUID tenantId,
            UUID merchantUserId,
            ConfigureShippingConnectionRequest request,
            Long ifMatchVersion,
            Instant dbNow) {
        if (ifMatchVersion != null) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Shipping connection version precondition failed; no active connection exists.");
        }
        String trimmedAccount = request.externalAccountId().trim();
        String trimmedPickup = request.pickupLocationName().trim();
        String normalizedEmail = request.apiEmail().trim().toLowerCase(Locale.ROOT);
        String trimmedWebhook = trimOrNull(request.webhookSecret());
        ShippingCredentialsPayload creds =
                new ShippingCredentialsPayload(normalizedEmail, request.apiPassword(), trimmedWebhook);

        UUID connId = UUID.randomUUID();
        String connRef = generateConnectionRef();
        EnvelopeCiphertext credEnv = cryptoService.encryptCredentials(tenantId, connId, 1L, request.mode(), creds);
        EnvelopeCiphertext webhookEnv =
                cryptoService.encryptWebhookSecret(tenantId, connId, 1L, request.mode(), trimmedWebhook);

        ShippingConnection created = new ShippingConnection(
                connId,
                tenantId,
                connRef,
                request.provider(),
                request.mode(),
                trimmedAccount,
                trimmedPickup,
                ShippingConnection.maskEmail(normalizedEmail),
                credEnv.ciphertext(),
                webhookEnv != null ? webhookEnv.ciphertext() : null,
                credEnv.encryptionKeyId(),
                1L,
                ShippingConnectionStatus.ACTIVE,
                ShippingConnectionValidationStatus.UNVERIFIED,
                null,
                null,
                1L,
                dbNow,
                dbNow);
        connectionRepository.insert(created);
        recordAudit(tenantId, merchantUserId, "SHIPPING_CONNECTION_CREATED", created, dbNow);
        return ShippingConnectionView.fromDomain(created);
    }

    private ShippingConnectionView rotateExistingConnection(
            UUID tenantId,
            UUID merchantUserId,
            ShippingConnection current,
            ConfigureShippingConnectionRequest request,
            Long ifMatchVersion,
            Instant dbNow) {
        if (ifMatchVersion == null || current.version() != ifMatchVersion) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "Shipping connection ETag/version mismatch; reload and retry.");
        }
        String trimmedAccount = request.externalAccountId().trim();
        if (!current.externalAccountId().equals(trimmedAccount) && hasUnresolvedOperations(tenantId, current.id())) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Cannot replace externalAccountId while unresolved external shipping operations exist.");
        }

        String trimmedPickup = request.pickupLocationName().trim();
        String normalizedEmail = request.apiEmail().trim().toLowerCase(Locale.ROOT);
        String trimmedWebhook = trimOrNull(request.webhookSecret());
        ShippingCredentialsPayload creds =
                new ShippingCredentialsPayload(normalizedEmail, request.apiPassword(), trimmedWebhook);

        long nextCredVersion = current.credentialVersion() + 1L;
        EnvelopeCiphertext credEnv =
                cryptoService.encryptCredentials(tenantId, current.id(), nextCredVersion, current.mode(), creds);
        WebhookRotationState whState = resolveWebhookRotationState(current, trimmedWebhook, dbNow);

        ShippingConnection rotated = new ShippingConnection(
                current.id(),
                tenantId,
                current.connectionRef(),
                current.provider(),
                current.mode(),
                trimmedAccount,
                trimmedPickup,
                ShippingConnection.maskEmail(normalizedEmail),
                credEnv.ciphertext(),
                whState.activeEncrypted(),
                whState.activeVersion(),
                whState.prevEncrypted(),
                whState.prevVersion(),
                whState.prevExpiresAt(),
                credEnv.encryptionKeyId(),
                nextCredVersion,
                current.status(),
                ShippingConnectionValidationStatus.UNVERIFIED,
                null,
                null,
                current.version() + 1L,
                current.createdAt(),
                dbNow);
        if (connectionRepository.updateRotatedCredentials(rotated, current.version()) != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "Concurrent shipping connection modification detected.");
        }
        recordAudit(tenantId, merchantUserId, "SHIPPING_CONNECTION_CREDENTIALS_ROTATED", rotated, dbNow);
        return ShippingConnectionView.fromDomain(rotated);
    }

    public ShippingConnectionTestResponse testActiveConnection(
            AuthenticatedActor actor, UUID tenantId, ShippingMode mode) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(mode, "mode must not be null");

        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);

        ShippingProviderPort port = resolveProviderPort(ShippingProvider.SHIPROCKET);

        record LoadedConnection(ShippingConnection connection, ShippingCredentialsPayload credentials) {}
        LoadedConnection loaded = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            ShippingConnection conn = connectionRepository
                    .findActiveByTenantProviderAndMode(tenantId, ShippingProvider.SHIPROCKET, mode)
                    .orElseThrow(() -> CommerceOsException.of(
                            ApiErrorCode.SHIPPING_CONNECTION_UNAVAILABLE,
                            "No active " + mode + " shipping connection is configured."));
            ShippingCredentialsPayload creds = cryptoService.decryptCredentials(
                    tenantId,
                    conn.id(),
                    conn.credentialVersion(),
                    conn.webhookSecretVersion(),
                    conn.mode(),
                    conn.encryptedCredentials(),
                    conn.encryptedWebhookSecret());
            return new LoadedConnection(conn, creds);
        });

        ValidationOutcome outcome = port.validateCredentials(
                tenantId,
                loaded.connection().id(),
                loaded.connection().credentialVersion(),
                loaded.connection().mode(),
                loaded.credentials());

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INTEGRATIONS_MANAGE);
            ShippingConnection locked = connectionRepository
                    .lockByIdForUpdate(tenantId, loaded.connection().id())
                    .orElseThrow(() -> CommerceOsException.notFound("Shipping connection was not found."));
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            if (locked.credentialVersion() != loaded.connection().credentialVersion()) {
                throw CommerceOsException.conflict("Shipping credentials rotated during validation; retry check.");
            }
            ShippingConnectionValidationStatus newStatus = outcome.valid()
                    ? ShippingConnectionValidationStatus.VERIFIED
                    : ShippingConnectionValidationStatus.INVALID;
            String safeErr = outcome.valid() ? null : SafeMetadataSanitizer.sanitizeSummary(outcome.safeSummary(), 255);
            connectionRepository.updateValidationResult(
                    tenantId, locked.id(), locked.version(), newStatus, dbNow, safeErr, dbNow);
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    outcome.valid() ? "SHIPPING_CONNECTION_VERIFIED" : "SHIPPING_CONNECTION_VALIDATION_FAILED",
                    locked,
                    dbNow);
            return new ShippingConnectionTestResponse(
                    locked.id(),
                    locked.connectionRef(),
                    locked.mode(),
                    newStatus,
                    dbNow,
                    outcome.valid() ? "Shipping credentials verified." : safeErr,
                    locked.version() + 1L);
        });
    }

    public ShippingConnectionView disableConnection(
            AuthenticatedActor actor, UUID tenantId, UUID connectionId, Long ifMatchVersion) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INTEGRATIONS_MANAGE);
            ShippingConnection current = connectionRepository
                    .lockByIdForUpdate(tenantId, connectionId)
                    .orElseThrow(() -> CommerceOsException.notFound("Shipping connection was not found."));
            if (ifMatchVersion == null || current.version() != ifMatchVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED,
                        "Shipping connection ETag/version mismatch; reload and retry.");
            }
            if (hasUnresolvedOperations(tenantId, current.id())) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Cannot disable connection while unresolved external shipping operations exist.");
            }
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            if (current.status() != ShippingConnectionStatus.DISABLED) {
                if (connectionRepository.updateStatus(
                                tenantId, current.id(), current.version(), ShippingConnectionStatus.DISABLED, dbNow)
                        != 1) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED, "Concurrent shipping connection update detected.");
                }
            }
            ShippingConnection updated =
                    connectionRepository.findById(tenantId, current.id()).orElseThrow();
            recordAudit(tenantId, workspace.merchantUserId(), "SHIPPING_CONNECTION_DISABLED", updated, dbNow);
            return ShippingConnectionView.fromDomain(updated);
        });
    }

    private WebhookRotationState resolveWebhookRotationState(
            ShippingConnection current, String incomingSecret, Instant dbNow) {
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

    private static WebhookRotationState retainExistingPreviousIfActive(ShippingConnection current, Instant dbNow) {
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

    private ShippingProviderPort resolveProviderPort(ShippingProvider provider) {
        return providerPorts.stream()
                .filter(p -> p.provider() == provider)
                .findFirst()
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.SHIPPING_PROVIDER_UNAVAILABLE, "Shipping provider adapter is unavailable."));
    }

    private boolean hasUnresolvedOperations(UUID tenantId, UUID connectionId) {
        ShippingOperationBlocker blocker = operationBlockerProvider.getIfAvailable();
        return blocker != null && blocker.hasUnresolvedOperationsForConnection(tenantId, connectionId);
    }

    private void recordAudit(UUID tenantId, UUID merchantUserId, String action, ShippingConnection conn, Instant now) {
        Map<String, Object> safeMeta = new LinkedHashMap<>();
        safeMeta.put("connectionId", conn.id().toString());
        safeMeta.put("connectionRef", conn.connectionRef());
        safeMeta.put("provider", conn.provider().name());
        safeMeta.put("mode", conn.mode().name());
        safeMeta.put("pickupLocationName", conn.pickupLocationName());
        safeMeta.put("credentialVersion", conn.credentialVersion());
        safeMeta.put("encryptionKeyId", conn.encryptionKeyId());
        safeMeta.put("status", conn.status().name());
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                merchantUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "shipping_connection:" + conn.id(),
                AuditResult.SUCCESS,
                safeMeta,
                now,
                MDC.get("correlationId")));
    }

    private static String trimOrNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String generateConnectionRef() {
        byte[] bytes = new byte[12];
        SECURE_RANDOM.nextBytes(bytes);
        return "sconn_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private record WebhookRotationState(
            String activeEncrypted,
            long activeVersion,
            String prevEncrypted,
            Long prevVersion,
            Instant prevExpiresAt) {}
}
