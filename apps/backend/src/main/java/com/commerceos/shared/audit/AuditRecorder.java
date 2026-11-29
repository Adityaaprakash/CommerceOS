package com.commerceos.shared.audit;

/**
 * Cross-module audit SPI implemented in platformops against append-only PostgreSQL audit logs.
 *
 * <p>Callers must supply strictly restricted metadata maps (changed field names, safe identifiers,
 * and redacted scalar summaries). Full PostgreSQL {@code FORCE ROW LEVEL SECURITY} tenant isolation
 * is deferred until Phase 2B when the {@code tenants} schema and transaction context exist.
 */
public interface AuditRecorder {

    void recordTenant(TenantAuditEntry entry);

    void recordPlatform(PlatformAuditEntry entry);
}
