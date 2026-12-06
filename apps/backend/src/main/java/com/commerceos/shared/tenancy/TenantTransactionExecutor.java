package com.commerceos.shared.tenancy;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Programmatic tenant-bound PostgreSQL transaction executor binding
 * {@code set_config('app.tenant_id', :tenantId, true)} for {@code REQUIRED} and {@code REQUIRES_NEW} paths.
 */
public interface TenantTransactionExecutor {

    <T> T executeInTenantTransaction(UUID tenantId, Supplier<T> action);

    void executeInTenantTransactionWithoutResult(UUID tenantId, Runnable action);

    <T> T executeInTenantReadOnlyTransaction(UUID tenantId, Supplier<T> action);

    /**
     * Executes inside a single PostgreSQL {@code REPEATABLE READ} read-only transaction when no
     * outer transaction is active, or joins an active compatible outer transaction when nested.
     */
    <T> T executeInTenantRepeatableReadTransaction(UUID tenantId, Supplier<T> action);

    /** Write-capable repeatable-read transaction; rejects an outer transaction with weaker isolation. */
    <T> T executeInTenantWriteRepeatableReadTransaction(UUID tenantId, Supplier<T> action);

    <T> T executeInNewTenantTransaction(UUID tenantId, Supplier<T> action);

    void executeInNewTenantTransactionWithoutResult(UUID tenantId, Runnable action);

    /**
     * Binds an already-active Spring transaction to {@code tenantId} via
     * {@code set_config('app.tenant_id', :tenantId, true)} and fails closed if no transaction
     * is active or if the active transaction is already bound to a different tenant.
     */
    void bindCurrentTransactionToTenant(UUID tenantId);
}
