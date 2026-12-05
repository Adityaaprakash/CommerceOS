package com.commerceos.inventory.internal.persistence;

import com.commerceos.inventory.domain.StockLocation;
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
 * JDBC repository for tenant-scoped {@code stock_locations} protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class StockLocationJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public StockLocationJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insert(StockLocation loc) {
        tenantTxExecutor.bindCurrentTransactionToTenant(loc.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.stock_locations (
                            id, tenant_id, code, name, address_line1, address_line2, city,
                            state_code, postal_code, country_code, active, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :code, :name, :addressLine1, :addressLine2, :city,
                            :stateCode, :postalCode, :countryCode, :active, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", loc.id())
                .param("tenantId", loc.tenantId())
                .param("code", loc.code())
                .param("name", loc.name())
                .param("addressLine1", loc.addressLine1())
                .param("addressLine2", loc.addressLine2())
                .param("city", loc.city())
                .param("stateCode", loc.stateCode())
                .param("postalCode", loc.postalCode())
                .param("countryCode", loc.countryCode())
                .param("active", loc.active())
                .param("version", loc.version())
                .param("createdAt", toUtcOffset(loc.createdAt()))
                .param("updatedAt", toUtcOffset(loc.updatedAt()))
                .update();
    }

    public Optional<StockLocation> findById(UUID tenantId, UUID locationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, name, address_line1, address_line2, city,
                               state_code, postal_code, country_code, active, version, created_at, updated_at
                        FROM public.stock_locations
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", locationId)
                .query(this::mapLocation)
                .optional();
    }

    public Optional<StockLocation> findActive(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, name, address_line1, address_line2, city,
                               state_code, postal_code, country_code, active, version, created_at, updated_at
                        FROM public.stock_locations
                        WHERE tenant_id = :tenantId AND active = true
                        """)
                .param("tenantId", tenantId)
                .query(this::mapLocation)
                .optional();
    }

    public void lockOriginConfiguration(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", "stock-origin:" + tenantId)
                .query(Object.class)
                .optional();
    }

    public int updateOrigin(StockLocation loc, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(loc.tenantId());
        return jdbcClient
                .sql("""
                UPDATE public.stock_locations SET name=:name, address_line1=:line1, address_line2=:line2,
                    city=:city, state_code=:state, postal_code=:postal, country_code=:country,
                    version=version+1, updated_at=:updated WHERE tenant_id=:tenantId AND id=:id AND version=:version
                """)
                .param("name", loc.name())
                .param("line1", loc.addressLine1())
                .param("line2", loc.addressLine2())
                .param("city", loc.city())
                .param("state", loc.stateCode())
                .param("postal", loc.postalCode())
                .param("country", loc.countryCode())
                .param("updated", toUtcOffset(loc.updatedAt()))
                .param("tenantId", loc.tenantId())
                .param("id", loc.id())
                .param("version", expectedVersion)
                .update();
    }

    public Optional<StockLocation> lockById(UUID tenantId, UUID locationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, name, address_line1, address_line2, city,
                               state_code, postal_code, country_code, active, version, created_at, updated_at
                        FROM public.stock_locations
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", locationId)
                .query(this::mapLocation)
                .optional();
    }

    public Optional<StockLocation> lockActiveByIdForShare(UUID tenantId, UUID locationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, name, address_line1, address_line2, city,
                               state_code, postal_code, country_code, active, version, created_at, updated_at
                        FROM public.stock_locations
                        WHERE tenant_id = :tenantId AND id = :id AND active = true
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("id", locationId)
                .query(this::mapLocation)
                .optional();
    }

    public List<StockLocation> listByTenant(UUID tenantId, Boolean activeFilter) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, code, name, address_line1, address_line2, city,
                       state_code, postal_code, country_code, active, version, created_at, updated_at
                FROM public.stock_locations
                WHERE tenant_id = :tenantId
                """);
        if (activeFilter != null) {
            sql.append(" AND active = :active");
        }
        sql.append(" ORDER BY active DESC, created_at ASC, id ASC");
        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (activeFilter != null) {
            spec = spec.param("active", activeFilter);
        }
        return spec.query(this::mapLocation).list();
    }

    public int deactivateAllActive(UUID tenantId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.stock_locations
                        SET active = false,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId AND active = true
                        """)
                .param("tenantId", tenantId)
                .param("updatedAt", toUtcOffset(now))
                .update();
    }

    public int setActiveWithVersion(UUID tenantId, UUID locationId, boolean active, long expectedVersion, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.stock_locations
                        SET active = :active,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("id", locationId)
                .param("active", active)
                .param("expectedVersion", expectedVersion)
                .param("updatedAt", toUtcOffset(now))
                .update();
    }

    private StockLocation mapLocation(ResultSet rs, int rowNum) throws SQLException {
        return new StockLocation(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("code"),
                rs.getString("name"),
                rs.getString("address_line1"),
                rs.getString("address_line2"),
                rs.getString("city"),
                rs.getString("state_code"),
                rs.getString("postal_code"),
                rs.getString("country_code"),
                rs.getBoolean("active"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
