package com.commerceos.checkout.internal.persistence;

import com.commerceos.checkout.domain.ShippingRatePolicy.Method;
import com.commerceos.checkout.domain.ShippingZone;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class ShippingZoneJdbcRepository {
    private final JdbcClient jdbc;
    private final TenantTransactionExecutor tenantTx;
    private final JsonMapper objectMapper;

    public ShippingZoneJdbcRepository(JdbcClient jdbc, TenantTransactionExecutor tenantTx, JsonMapper objectMapper) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
        this.tenantTx = Objects.requireNonNull(tenantTx, "tenantTx must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public void insert(ShippingZone zone) {
        tenantTx.bindCurrentTransactionToTenant(zone.tenantId());
        jdbc.sql(
                        "INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, cod_rules, active, version, created_at, updated_at) "
                                + "VALUES (:id,:tenantId,:name,cast(:postalRules as jsonb),:method,cast(:rateRules as jsonb),cast(:codRules as jsonb),:active,:version,:createdAt,:updatedAt)")
                .param("id", zone.id())
                .param("tenantId", zone.tenantId())
                .param("name", zone.name())
                .param("postalRules", zone.postalRules().toString())
                .param("method", zone.method().name())
                .param("rateRules", zone.rateRules().toString())
                .param("codRules", zone.codRules().toString())
                .param("active", zone.active())
                .param("version", zone.version())
                .param("createdAt", utc(zone.createdAt()))
                .param("updatedAt", utc(zone.updatedAt()))
                .update();
    }

    public Optional<ShippingZone> findById(UUID tenantId, UUID id) {
        return queryOne(tenantId, id, "");
    }

    public boolean hasActiveZones(UUID tenantId) {
        tenantTx.bindCurrentTransactionToTenant(tenantId);
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM public.shipping_zones WHERE tenant_id=:tenantId AND active)")
                .param("tenantId", tenantId)
                .query(Boolean.class)
                .single();
    }

    public List<ShippingZone> findActiveByPin(UUID tenantId, String pin) {
        tenantTx.bindCurrentTransactionToTenant(tenantId);
        return jdbc.sql(
                        "SELECT * FROM public.shipping_zones WHERE tenant_id=:tenantId AND active AND jsonb_exists(postal_rules->'pins', :pin) ORDER BY id LIMIT 2")
                .param("tenantId", tenantId)
                .param("pin", pin)
                .query(this::map)
                .list();
    }

    public void lockZoneConfiguration(UUID tenantId) {
        tenantTx.bindCurrentTransactionToTenant(tenantId);
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", "shipping-zone:" + tenantId)
                .query(Object.class)
                .optional();
    }

    /** Caller holds the tenant-specific shipping configuration advisory lock. */
    public boolean hasActivePinOverlap(UUID tenantId, UUID exceptId, String pinsJson) {
        tenantTx.bindCurrentTransactionToTenant(tenantId);
        return jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM public.shipping_zones z WHERE z.tenant_id=:tenantId AND z.id<>:id AND z.active AND jsonb_exists_any(z.postal_rules->'pins', ARRAY(SELECT jsonb_array_elements_text(cast(:pins as jsonb)))))")
                .param("tenantId", tenantId)
                .param("id", exceptId)
                .param("pins", pinsJson)
                .query(Boolean.class)
                .single();
    }

    public Optional<ShippingZone> lockById(UUID tenantId, UUID id) {
        return queryOne(tenantId, id, " FOR UPDATE");
    }

    private Optional<ShippingZone> queryOne(UUID tenantId, UUID id, String suffix) {
        tenantTx.bindCurrentTransactionToTenant(tenantId);
        return jdbc.sql("SELECT * FROM public.shipping_zones WHERE tenant_id=:tenantId AND id=:id" + suffix)
                .param("tenantId", tenantId)
                .param("id", id)
                .query(this::map)
                .optional();
    }

    public List<ShippingZone> list(UUID tenantId, Instant cursorAt, UUID cursorId, int limit) {
        tenantTx.bindCurrentTransactionToTenant(tenantId);
        String sql = "SELECT * FROM public.shipping_zones WHERE tenant_id=:tenantId"
                + (cursorAt == null ? "" : " AND (created_at < :cursorAt OR (created_at=:cursorAt AND id < :cursorId))")
                + " ORDER BY created_at DESC,id DESC LIMIT :limit";
        JdbcClient.StatementSpec q = jdbc.sql(sql).param("tenantId", tenantId).param("limit", limit);
        if (cursorAt != null) {
            q = q.param("cursorAt", utc(cursorAt)).param("cursorId", cursorId);
        }
        return q.query(this::map).list();
    }

    public int update(ShippingZone zone, long expectedVersion) {
        tenantTx.bindCurrentTransactionToTenant(zone.tenantId());
        return jdbc.sql(
                        "UPDATE public.shipping_zones SET name=:name,postal_rules=cast(:postalRules as jsonb),method=:method,rate_rules=cast(:rateRules as jsonb),cod_rules=cast(:codRules as jsonb),active=:active,version=version+1,updated_at=:updatedAt WHERE tenant_id=:tenantId AND id=:id AND version=:version")
                .param("name", zone.name())
                .param("postalRules", zone.postalRules().toString())
                .param("method", zone.method().name())
                .param("rateRules", zone.rateRules().toString())
                .param("codRules", zone.codRules().toString())
                .param("active", zone.active())
                .param("updatedAt", utc(zone.updatedAt()))
                .param("tenantId", zone.tenantId())
                .param("id", zone.id())
                .param("version", expectedVersion)
                .update();
    }

    private ShippingZone map(ResultSet rs, int n) throws SQLException {
        return new ShippingZone(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("name"),
                json(rs.getString("postal_rules")),
                Method.valueOf(rs.getString("method")),
                json(rs.getString("rate_rules")),
                json(rs.getString("cod_rules")),
                rs.getBoolean("active"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private JsonNode json(String value) {
        try {
            return objectMapper.readTree(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Invalid persisted shipping rule JSON", ex);
        }
    }

    private static OffsetDateTime utc(Instant value) {
        return OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
    }
}
