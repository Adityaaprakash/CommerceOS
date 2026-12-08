package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderIdempotencyPort;
import com.commerceos.orders.application.OrderIdempotencyPort.IdempotencyBeginOutcome;
import com.commerceos.payments.application.CodCollectionPort.CodCollectionDetail;
import com.commerceos.payments.application.CodCollectionPort.CodCollectionPage;
import com.commerceos.payments.application.CodCollectionPort.ReconcileCodCollectionCommand;
import com.commerceos.payments.application.CodCollectionPort.RecordCodCollectedCommand;
import com.commerceos.payments.application.MerchantCodDtos.MerchantCodCollectionPageResponse;
import com.commerceos.payments.application.MerchantCodDtos.MerchantCodCollectionView;
import com.commerceos.payments.application.MerchantCodDtos.ReconcileCodCollectionRequest;
import com.commerceos.payments.application.MerchantCodDtos.RecordCodCollectionRequest;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.persistence.CodCollectionJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * RBAC, step-up MFA, CSRF, and durable-idempotency-enforced merchant facade over
 * {@link CodCollectionPort} for COD collection recording, settlement reconciliation, and bounded
 * ledger queries.
 */
@Service
public class MerchantCodCollectionService {

    public static final String OPERATION_COD_COLLECT = "payments.cod.collect";
    public static final String OPERATION_COD_RECONCILE = "payments.cod.reconcile";

    private static final String CURSOR_SCOPE = "cod_collections";
    private static final int DEFAULT_PAGE_LIMIT = 50;
    private static final int MAX_PAGE_LIMIT = 100;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    private static final Duration IDEMPOTENCY_TTL = Duration.ofDays(7);
    private static final long MAX_FUTURE_SKEW_SECONDS = 300L;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final OrderIdempotencyPort idempotencyPort;
    private final CodCollectionPort codCollectionPort;
    private final CodCollectionJdbcRepository codRepository;
    private final KeysetCursorCodec cursorCodec;

    public MerchantCodCollectionService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            OrderIdempotencyPort idempotencyPort,
            CodCollectionPort codCollectionPort,
            CodCollectionJdbcRepository codRepository,
            PaymentProperties properties,
            Environment environment) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.idempotencyPort = Objects.requireNonNull(idempotencyPort, "idempotencyPort must not be null");
        this.codCollectionPort = Objects.requireNonNull(codCollectionPort, "codCollectionPort must not be null");
        this.codRepository = Objects.requireNonNull(codRepository, "codRepository must not be null");
        Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(environment, "environment must not be null");
        boolean prodActive = Arrays.asList(environment.getActiveProfiles()).contains("prod");
        this.cursorCodec = buildCursorCodec(properties, prodActive);
    }

    public MerchantCodCollectionView recordCollected(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            String rawIdempotencyKey,
            RecordCodCollectionRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(request, "request must not be null");

        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);

        String cleanKey = validateIdempotencyKey(rawIdempotencyKey);
        String cleanEvidence = validateSafeText(request.collectionEvidence(), "/collectionEvidence", 255);
        String cleanCurrency = validateCurrency(request.currency());

        String actorScope = "merchant:" + workspace.merchantUserId();
        String keyHash = sha256Hex(cleanKey);
        String requestHash = sha256Hex("cod-collect-v1|"
                + tenantId
                + "|"
                + orderId
                + "|"
                + request.collectedAmountPaise()
                + "|"
                + cleanCurrency
                + "|"
                + request.collectionSource().name()
                + "|"
                + cleanEvidence
                + "|"
                + (request.collectedAt() == null ? "" : request.collectedAt()));

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_VIEW);

            Instant dbNow = codRepository.dbClockNow(tenantId);
            validateNotFuture(request.collectedAt(), "/collectedAt", dbNow);

            idempotencyPort.acquireOperationLock(tenantId, actorScope, OPERATION_COD_COLLECT, keyHash);
            IdempotencyBeginOutcome begin = idempotencyPort.beginOrReplay(
                    tenantId, actorScope, OPERATION_COD_COLLECT, keyHash, requestHash, dbNow, IDEMPOTENCY_TTL);
            if (begin.replayed()) {
                return replayView(tenantId, orderId, begin.existingResourceId());
            }

            CodCollectionDetail result = codCollectionPort.recordCollected(new RecordCodCollectedCommand(
                    tenantId,
                    orderId,
                    request.collectedAmountPaise(),
                    request.collectionSource(),
                    cleanEvidence,
                    request.collectedAt(),
                    ActorType.MERCHANT_USER,
                    "merchant:" + workspace.merchantUserId(),
                    MDC.get("traceId")));
            idempotencyPort.markCompleted(tenantId, begin.recordId(), result.id(), dbNow);
            return MerchantCodCollectionView.from(result, result.idempotentReplay());
        });
    }

    public MerchantCodCollectionView reconcile(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            String rawIdempotencyKey,
            ReconcileCodCollectionRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(request, "request must not be null");

        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.FINANCE_EXPORT);

        String cleanKey = validateIdempotencyKey(rawIdempotencyKey);
        String cleanRemittance = validateSafeText(request.remittanceRef(), "/remittanceRef", 128);
        String cleanCurrency = validateCurrency(request.currency());

        String actorScope = "merchant:" + workspace.merchantUserId();
        String keyHash = sha256Hex(cleanKey);
        String requestHash = sha256Hex("cod-reconcile-v1|"
                + tenantId
                + "|"
                + orderId
                + "|"
                + request.reconciledAmountPaise()
                + "|"
                + cleanCurrency
                + "|"
                + cleanRemittance
                + "|"
                + (request.reconciledAt() == null ? "" : request.reconciledAt()));

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.FINANCE_EXPORT);

            Instant dbNow = codRepository.dbClockNow(tenantId);
            validateNotFuture(request.reconciledAt(), "/reconciledAt", dbNow);

            idempotencyPort.acquireOperationLock(tenantId, actorScope, OPERATION_COD_RECONCILE, keyHash);
            IdempotencyBeginOutcome begin = idempotencyPort.beginOrReplay(
                    tenantId, actorScope, OPERATION_COD_RECONCILE, keyHash, requestHash, dbNow, IDEMPOTENCY_TTL);
            if (begin.replayed()) {
                return replayView(tenantId, orderId, begin.existingResourceId());
            }

            CodCollectionDetail result = codCollectionPort.reconcile(new ReconcileCodCollectionCommand(
                    tenantId,
                    orderId,
                    request.reconciledAmountPaise(),
                    cleanCurrency,
                    cleanRemittance,
                    request.reconciledAt(),
                    ActorType.MERCHANT_USER,
                    "merchant:" + workspace.merchantUserId(),
                    MDC.get("traceId")));
            idempotencyPort.markCompleted(tenantId, begin.recordId(), result.id(), dbNow);
            return MerchantCodCollectionView.from(result, result.idempotentReplay());
        });
    }

    public MerchantCodCollectionView getOrderCodCollection(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);

        CodCollectionDetail detail = codCollectionPort
                .findDetailByOrderId(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("COD collection obligation was not found."));
        return MerchantCodCollectionView.from(detail, false);
    }

    public MerchantCodCollectionPageResponse listTenantCodCollections(
            AuthenticatedActor actor,
            UUID tenantId,
            CodCollectionStatus status,
            String rawCursor,
            Integer requestedLimit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);

        int limit = validateRequestedLimit(requestedLimit);
        String filterFingerprint = status == null ? "ALL" : status.name();
        DecodedCursor decoded = rawCursor == null || rawCursor.isBlank()
                ? null
                : cursorCodec.decodeAndVerify(rawCursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        CodCollectionPage page = codCollectionPort.listByTenant(
                tenantId,
                status,
                decoded == null ? null : decoded.timestamp(),
                decoded == null ? null : decoded.id(),
                limit);
        List<MerchantCodCollectionView> items = page.items().stream()
                .map(item -> MerchantCodCollectionView.from(item, false))
                .toList();
        String nextCursor = page.hasMore()
                ? cursorCodec.encode(
                        tenantId, CURSOR_SCOPE, filterFingerprint, page.nextCursorCreatedAt(), page.nextCursorId())
                : null;
        return new MerchantCodCollectionPageResponse(items, nextCursor, page.hasMore());
    }

    private MerchantCodCollectionView replayView(UUID tenantId, UUID orderId, UUID collectionId) {
        CodCollectionDetail existing = codCollectionPort
                .findDetailById(tenantId, collectionId)
                .filter(detail -> detail.orderId().equals(orderId))
                .orElseThrow(() -> CommerceOsException.notFound("COD collection obligation was not found."));
        return MerchantCodCollectionView.from(existing, true);
    }

    private static int validateRequestedLimit(Integer requestedLimit) {
        if (requestedLimit == null) {
            return DEFAULT_PAGE_LIMIT;
        }
        if (requestedLimit < 1 || requestedLimit > MAX_PAGE_LIMIT) {
            throw CommerceOsException.validationFailed(
                    "Pagination limit must be between 1 and " + MAX_PAGE_LIMIT + ".",
                    List.of(new FieldViolation("/limit", "Must be between 1 and " + MAX_PAGE_LIMIT, "OUT_OF_RANGE")));
        }
        return requestedLimit;
    }

    private static String validateIdempotencyKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header is required.",
                    List.of(new FieldViolation("/Idempotency-Key", "Idempotency-Key header is required.", "REQUIRED")));
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH || containsControlChars(trimmed)) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header is invalid.",
                    List.of(new FieldViolation(
                            "/Idempotency-Key",
                            "Idempotency-Key must be at most 128 safe characters.",
                            "INVALID_FORMAT")));
        }
        return trimmed;
    }

    private static String validateSafeText(String raw, String pointer, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "Required financial reference field is blank.",
                    List.of(new FieldViolation(pointer, "Value is required.", "REQUIRED")));
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen || containsControlChars(trimmed)) {
            throw CommerceOsException.validationFailed(
                    "Financial reference contains invalid characters or exceeds bounds.",
                    List.of(new FieldViolation(
                            pointer, "Must be at most " + maxLen + " printable characters.", "INVALID_FORMAT")));
        }
        return trimmed;
    }

    private static String validateCurrency(String rawCurrency) {
        if (rawCurrency == null || !"INR".equals(rawCurrency.trim().toUpperCase(Locale.ROOT))) {
            throw CommerceOsException.validationFailed(
                    "Unsupported COD currency.",
                    List.of(new FieldViolation("/currency", "Only INR is supported.", "UNSUPPORTED_CURRENCY")));
        }
        return "INR";
    }

    private static void validateNotFuture(Instant ts, String pointer, Instant dbNow) {
        if (ts != null && ts.isAfter(dbNow.plusSeconds(MAX_FUTURE_SKEW_SECONDS))) {
            throw CommerceOsException.validationFailed(
                    "Timestamp cannot be in the future.",
                    List.of(new FieldViolation(pointer, "Timestamp exceeds current server time.", "FUTURE_TIMESTAMP")));
        }
    }

    private static boolean containsControlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static KeysetCursorCodec buildCursorCodec(PaymentProperties properties, boolean prodActive) {
        if (properties.masterEncryptionKey() != null
                && !properties.masterEncryptionKey().isBlank()) {
            try {
                byte[] derived = MessageDigest.getInstance("SHA-256")
                        .digest(("payments-cod-cursor-v1|"
                                        + properties.masterEncryptionKey().trim())
                                .getBytes(StandardCharsets.UTF_8));
                return new KeysetCursorCodec(derived);
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        return KeysetCursorCodec.fromConfiguredOrEphemeral(
                null, "commerceos.payments.master-encryption-key", prodActive);
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
