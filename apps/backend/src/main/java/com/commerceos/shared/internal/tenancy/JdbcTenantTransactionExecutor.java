package com.commerceos.shared.internal.tenancy;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantContextHolder.TenantTransactionBinding;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Spring/JDBC implementation of {@link TenantTransactionExecutor} enforcing fail-closed
 * transaction-local PostgreSQL tenant binding ({@code set_config('app.tenant_id', :tenantId, true)}).
 */
@Service
public class JdbcTenantTransactionExecutor implements TenantTransactionExecutor {

    private final JdbcClient jdbcClient;
    private final TransactionTemplate requiredTx;
    private final TransactionTemplate readOnlyTx;
    private final TransactionTemplate repeatableReadTx;
    private final TransactionTemplate writeRepeatableReadTx;
    private final TransactionTemplate requiresNewTx;

    public JdbcTenantTransactionExecutor(JdbcClient jdbcClient, PlatformTransactionManager transactionManager) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");

        this.requiredTx = new TransactionTemplate(transactionManager);
        this.requiredTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        this.readOnlyTx = new TransactionTemplate(transactionManager);
        this.readOnlyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.readOnlyTx.setReadOnly(true);

        this.repeatableReadTx = new TransactionTemplate(transactionManager);
        this.repeatableReadTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.repeatableReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.repeatableReadTx.setReadOnly(true);

        this.writeRepeatableReadTx = new TransactionTemplate(transactionManager);
        this.writeRepeatableReadTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.writeRepeatableReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public <T> T executeInTenantTransaction(UUID tenantId, Supplier<T> action) {
        return executeWithTemplate(requiredTx, tenantId, action);
    }

    @Override
    public void executeInTenantTransactionWithoutResult(UUID tenantId, Runnable action) {
        Objects.requireNonNull(action, "action must not be null");
        executeInTenantTransaction(tenantId, () -> {
            action.run();
            return null;
        });
    }

    @Override
    public <T> T executeInTenantReadOnlyTransaction(UUID tenantId, Supplier<T> action) {
        return executeWithTemplate(readOnlyTx, tenantId, action);
    }

    @Override
    public <T> T executeInTenantRepeatableReadTransaction(UUID tenantId, Supplier<T> action) {
        // Join active outer transaction when nested (e.g. Phase 6A checkout write lock TX);
        // start a dedicated REPEATABLE READ snapshot when invoked standalone.
        TransactionTemplate template =
                TransactionSynchronizationManager.isActualTransactionActive() ? readOnlyTx : repeatableReadTx;
        return executeWithTemplate(template, tenantId, action);
    }

    @Override
    public <T> T executeInTenantWriteRepeatableReadTransaction(UUID tenantId, Supplier<T> action) {
        return executeWithTemplate(writeRepeatableReadTx, tenantId, () -> {
            String isolation = jdbcClient
                    .sql("SHOW transaction_isolation")
                    .query(String.class)
                    .single();
            String readOnly = jdbcClient
                    .sql("SHOW transaction_read_only")
                    .query(String.class)
                    .single();
            if ((!"repeatable read".equals(isolation) && !"serializable".equals(isolation))
                    || !"off".equals(readOnly)) {
                throw new IllegalTransactionStateException(
                        "Checkout requires a write-capable repeatable-read transaction.");
            }
            return action.get();
        });
    }

    private <T> T executeWithTemplate(TransactionTemplate txTemplate, UUID tenantId, Supplier<T> action) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(action, "action must not be null");
        assertHolderCompatible(tenantId);
        TenantContextHolder.assertCompatibleWithActiveTransaction(tenantId);
        return txTemplate.execute(status -> {
            bindCurrentTransactionToTenant(tenantId);
            TenantContextHolder.Scope scope = TenantContextHolder.open(contextFor(tenantId));
            try {
                return action.get();
            } finally {
                scope.close();
            }
        });
    }

    @Override
    public <T> T executeInNewTenantTransaction(UUID tenantId, Supplier<T> action) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(action, "action must not be null");
        return requiresNewTx.execute(status -> {
            TenantContext scopedContext = contextFor(tenantId);
            TenantContextHolder.Scope scope = TenantContextHolder.open(scopedContext);
            try {
                bindCurrentTransactionToTenant(tenantId);
                return action.get();
            } finally {
                scope.close();
            }
        });
    }

    @Override
    public void executeInNewTenantTransactionWithoutResult(UUID tenantId, Runnable action) {
        Objects.requireNonNull(action, "action must not be null");
        executeInNewTenantTransaction(tenantId, () -> {
            action.run();
            return null;
        });
    }

    @Override
    public void bindCurrentTransactionToTenant(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException(
                    "Tenant-scoped persistence requires an active PostgreSQL transaction with synchronization.");
        }
        assertHolderCompatible(tenantId);

        Optional<UUID> existing = TenantContextHolder.activeTransactionTenantId();
        if (existing.isPresent()) {
            if (!existing.get().equals(tenantId)) {
                throw CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED,
                        "Conflicting tenant binding inside active PostgreSQL transaction.");
            }
            return;
        }

        jdbcClient
                .sql("SELECT set_config('app.tenant_id', :tenantId, true)")
                .param("tenantId", tenantId.toString())
                .query(String.class)
                .single();

        TransactionSynchronizationManager.registerSynchronization((TenantTransactionBinding) () -> tenantId);
    }

    private static void assertHolderCompatible(UUID requestedTenantId) {
        TenantContextHolder.currentTenantId().ifPresent(holderTenantId -> {
            if (!holderTenantId.equals(requestedTenantId)) {
                throw CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED,
                        "Requested tenantId conflicts with bound TenantContextHolder.");
            }
        });
    }

    private static TenantContext contextFor(UUID tenantId) {
        return TenantContextHolder.current()
                .filter(ctx -> ctx.tenantId().equals(tenantId))
                .orElseGet(() -> TenantContext.ofId(tenantId));
    }
}
