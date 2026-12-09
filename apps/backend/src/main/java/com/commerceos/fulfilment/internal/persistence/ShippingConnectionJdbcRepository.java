package com.commerceos.fulfilment.internal.persistence;

import com.commerceos.fulfilment.domain.ShippingConnection;
import com.commerceos.fulfilment.domain.ShippingConnectionStatus;
import com.commerceos.fulfilment.domain.ShippingConnectionValidationStatus;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Parameterized JDBC repository for tenant-scoped {@code public.shipping_connections} protected
 * by PostgreSQL {@code FORCE ROW LEVEL SECURITY}.
 */
@Repository
public class ShippingConnectionJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, connection_ref, provider, mode, external_account_id,
            pickup_location_name, email_masked, encrypted_credentials, encrypted_webhook_secret,
            webhook_secret_version, previous_encrypted_webhook_secret,
            previous_webhook_secret_version, previous_webhook_secret_expires_at,
            encryption_key_id, credential_version, status, validation_status,
            last_validated_at, last_validation_error, version, created_at, updated_at
            """;

    public record ConnectionRoutingLookup(
            UUID tenantId,
            String tenantStatus,
            UUID connectionId,
            String connectionRef,
            ShippingProvider provider,
            ShippingMode mode,
            ShippingConnectionStatus connectionStatus) {}

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ShippingConnectionJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public Instant dbClockNow(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT clock_timestamp()")
                .query((rs, rowNum) -> rs.getObject(1, OffsetDateTime.class).toInstant())
                .single();
    }

    public void insert(ShippingConnection c) {
        Objects.requireNonNull(c, "connection must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(c.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.shipping_connections (
                            id, tenant_id, connection_ref, provider, mode, external_account_id,
                            pickup_location_name, email_masked, encrypted_credentials,
                            encrypted_webhook_secret, webhook_secret_version,
                            previous_encrypted_webhook_secret, previous_webhook_secret_version,
                            previous_webhook_secret_expires_at, encryption_key_id,
                            credential_version, status, validation_status, last_validated_at,
                            last_validation_error, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :connectionRef, :provider, :mode, :externalAccountId,
                            :pickupLocationName, :emailMasked, :encryptedCredentials,
                            :encryptedWebhookSecret, :webhookSecretVersion,
                            :previousEncryptedWebhookSecret, :previousWebhookSecretVersion,
                            :previousWebhookSecretExpiresAt, :encryptionKeyId,
                            :credentialVersion, :status, :validationStatus, :lastValidatedAt,
                            :lastValidationError, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", c.id())
                .param("tenantId", c.tenantId())
                .param("connectionRef", c.connectionRef())
                .param("provider", c.provider().name())
                .param("mode", c.mode().name())
                .param("externalAccountId", c.externalAccountId())
                .param("pickupLocationName", c.pickupLocationName())
                .param("emailMasked", c.emailMasked())
                .param("encryptedCredentials", c.encryptedCredentials())
                .param("encryptedWebhookSecret", c.encryptedWebhookSecret())
                .param("webhookSecretVersion", c.webhookSecretVersion())
                .param("previousEncryptedWebhookSecret", c.previousEncryptedWebhookSecret())
                .param("previousWebhookSecretVersion", c.previousWebhookSecretVersion())
                .param("previousWebhookSecretExpiresAt", toUtcOffset(c.previousWebhookSecretExpiresAt()))
                .param("encryptionKeyId", c.encryptionKeyId())
                .param("credentialVersion", c.credentialVersion())
                .param("status", c.status().name())
                .param("validationStatus", c.validationStatus().name())
                .param("lastValidatedAt", toUtcOffset(c.lastValidatedAt()))
                .param("lastValidationError", c.lastValidationError())
                .param("version", c.version())
                .param("createdAt", toUtcOffset(c.createdAt()))
                .param("updatedAt", toUtcOffset(c.updatedAt()))
                .update();
    }

    public int updateRotatedCredentials(ShippingConnection updated, long expectedVersion) {
        Objects.requireNonNull(updated, "updated must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.shipping_connections
                        SET external_account_id = :externalAccountId,
                            pickup_location_name = :pickupLocationName,
                            email_masked = :emailMasked,
                            encrypted_credentials = :encryptedCredentials,
                            encrypted_webhook_secret = :encryptedWebhookSecret,
                            webhook_secret_version = :webhookSecretVersion,
                            previous_encrypted_webhook_secret = :previousEncryptedWebhookSecret,
                            previous_webhook_secret_version = :previousWebhookSecretVersion,
                            previous_webhook_secret_expires_at = :previousWebhookSecretExpiresAt,
                            encryption_key_id = :encryptionKeyId,
                            credential_version = :credentialVersion,
                            status = :status,
                            validation_status = :validationStatus,
                            last_validated_at = :lastValidatedAt,
                            last_validation_error = :lastValidationError,
                            version = :newVersion,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("externalAccountId", updated.externalAccountId())
                .param("pickupLocationName", updated.pickupLocationName())
                .param("emailMasked", updated.emailMasked())
                .param("encryptedCredentials", updated.encryptedCredentials())
                .param("encryptedWebhookSecret", updated.encryptedWebhookSecret())
                .param("webhookSecretVersion", updated.webhookSecretVersion())
                .param("previousEncryptedWebhookSecret", updated.previousEncryptedWebhookSecret())
                .param("previousWebhookSecretVersion", updated.previousWebhookSecretVersion())
                .param("previousWebhookSecretExpiresAt", toUtcOffset(updated.previousWebhookSecretExpiresAt()))
                .param("encryptionKeyId", updated.encryptionKeyId())
                .param("credentialVersion", updated.credentialVersion())
                .param("status", updated.status().name())
                .param("validationStatus", updated.validationStatus().name())
                .param("lastValidatedAt", toUtcOffset(updated.lastValidatedAt()))
                .param("lastValidationError", updated.lastValidationError())
                .param("newVersion", updated.version())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public int updateValidationResult(
            UUID tenantId,
            UUID connectionId,
            long expectedVersion,
            ShippingConnectionValidationStatus status,
            Instant validatedAt,
            String errorSummary,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipping_connections
                        SET validation_status = :status,
                            last_validated_at = :validatedAt,
                            last_validation_error = :errorSummary,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("status", status.name())
                .param("validatedAt", toUtcOffset(validatedAt))
                .param("errorSummary", errorSummary)
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", connectionId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public int updateStatus(
            UUID tenantId, UUID connectionId, long expectedVersion, ShippingConnectionStatus status, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipping_connections
                        SET status = :status,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("status", status.name())
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", connectionId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public Optional<ShippingConnection> findById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.shipping_connections WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", id)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<ShippingConnection> lockByIdForUpdate(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.shipping_connections WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", id)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<ShippingConnection> findActiveByTenantProviderAndMode(
            UUID tenantId, ShippingProvider provider, ShippingMode mode) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT "
                        + COLUMNS
                        + " FROM public.shipping_connections "
                        + "WHERE tenant_id = :tenantId AND provider = :provider AND mode = :mode AND status = 'ACTIVE'")
                .param("tenantId", tenantId)
                .param("provider", provider.name())
                .param("mode", mode.name())
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<ShippingConnection> lockActiveByTenantProviderAndModeForUpdate(
            UUID tenantId, ShippingProvider provider, ShippingMode mode) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(
                        "SELECT "
                                + COLUMNS
                                + " FROM public.shipping_connections "
                                + "WHERE tenant_id = :tenantId AND provider = :provider AND mode = :mode AND status = 'ACTIVE' FOR UPDATE")
                .param("tenantId", tenantId)
                .param("provider", provider.name())
                .param("mode", mode.name())
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public List<ShippingConnection> listByTenant(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(
                        "SELECT " + COLUMNS
                                + " FROM public.shipping_connections WHERE tenant_id = :tenantId ORDER BY mode ASC, created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    /**
     * Resolves unauthenticated shipping webhook connectionRef strictly via the least-privilege
     * {@code rls_lookup_owner SECURITY DEFINER} PostgreSQL function returning routing metadata only.
     */
    public Optional<ConnectionRoutingLookup> resolveRoutingByConnectionRef(String connectionRef) {
        if (connectionRef == null || connectionRef.isBlank()) {
            return Optional.empty();
        }
        return jdbcClient
                .sql("""
                        SELECT tenant_id, tenant_status, connection_id, connection_ref,
                               provider, mode, connection_status
                        FROM public.resolve_shipping_connection_by_ref(:connectionRef)
                        """)
                .param("connectionRef", connectionRef.trim())
                .query((rs, rowNum) -> new ConnectionRoutingLookup(
                        rs.getObject("tenant_id", UUID.class),
                        rs.getString("tenant_status"),
                        rs.getObject("connection_id", UUID.class),
                        rs.getString("connection_ref"),
                        ShippingProvider.valueOf(rs.getString("provider")),
                        ShippingMode.valueOf(rs.getString("mode")),
                        ShippingConnectionStatus.valueOf(rs.getString("connection_status"))))
                .optional();
    }

    private static ShippingConnection mapRow(ResultSet rs) throws SQLException {
        return new ShippingConnection(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("connection_ref"),
                ShippingProvider.valueOf(rs.getString("provider")),
                ShippingMode.valueOf(rs.getString("mode")),
                rs.getString("external_account_id"),
                rs.getString("pickup_location_name"),
                rs.getString("email_masked"),
                rs.getString("encrypted_credentials"),
                rs.getString("encrypted_webhook_secret"),
                rs.getLong("webhook_secret_version"),
                rs.getString("previous_encrypted_webhook_secret"),
                rs.getObject("previous_webhook_secret_version", Long.class),
                toInstant(rs.getObject("previous_webhook_secret_expires_at", OffsetDateTime.class)),
                rs.getString("encryption_key_id"),
                rs.getLong("credential_version"),
                ShippingConnectionStatus.valueOf(rs.getString("status")),
                ShippingConnectionValidationStatus.valueOf(rs.getString("validation_status")),
                toInstant(rs.getObject("last_validated_at", OffsetDateTime.class)),
                rs.getString("last_validation_error"),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
