package com.commerceos.shared.tenancy;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Thread-local holder for the active verified {@link TenantContext}.
 * Prevents silent switching across different tenants inside an active PostgreSQL transaction
 * using Spring's transaction-suspended synchronization registry.
 */
public final class TenantContextHolder {

    private static final ThreadLocal<Deque<TenantContext>> STACK = ThreadLocal.withInitial(ArrayDeque::new);

    private TenantContextHolder() {}

    public static Scope open(TenantContext context) {
        Objects.requireNonNull(context, "context must not be null");
        assertCompatibleWithActiveTransaction(context.tenantId());
        Deque<TenantContext> deque = STACK.get();
        deque.push(context);
        return () -> {
            Deque<TenantContext> currentDeque = STACK.get();
            if (!currentDeque.isEmpty()) {
                currentDeque.pop();
            }
            if (currentDeque.isEmpty()) {
                STACK.remove();
            }
        };
    }

    public static Optional<TenantContext> current() {
        Deque<TenantContext> deque = STACK.get();
        return Optional.ofNullable(deque.peek());
    }

    public static Optional<UUID> currentTenantId() {
        return current().map(TenantContext::tenantId);
    }

    public static TenantContext requireCurrent() {
        return current()
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Tenant context is not bound."));
    }

    public static UUID requireCurrentTenantId() {
        return requireCurrent().tenantId();
    }

    public static void clear() {
        STACK.remove();
    }

    public static Optional<UUID> activeTransactionTenantId() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            return Optional.empty();
        }
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            if (sync instanceof TenantTransactionBinding binding) {
                return Optional.of(binding.tenantId());
            }
        }
        return Optional.empty();
    }

    public static void assertCompatibleWithActiveTransaction(UUID requestedTenantId) {
        activeTransactionTenantId().ifPresent(activeTxTenantId -> {
            if (!activeTxTenantId.equals(requestedTenantId)) {
                throw CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED,
                        "Conflicting tenant context inside an already-bound PostgreSQL transaction.");
            }
        });
    }

    public interface TenantTransactionBinding extends TransactionSynchronization {
        UUID tenantId();
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
