package com.commerceos.customers.internal.persistence;

import com.commerceos.customers.domain.CustomerAddressRecord;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC repository for customer-owned {@code customer_addresses} protected by {@code FORCE RLS}.
 */
@Repository
public class CustomerAddressJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CustomerAddressJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public List<CustomerAddressRecord> listByCustomer(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, customer_id, recipient_name, phone, line1, line2,
                               city, state_code, postal_code, country, default_flag, version, created_at, updated_at
                        FROM public.customer_addresses
                        WHERE tenant_id = :tenantId AND customer_id = :customerId
                        ORDER BY default_flag DESC, created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapRow)
                .list();
    }

    public Optional<CustomerAddressRecord> findByIdAndCustomer(UUID tenantId, UUID customerId, UUID addressId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, customer_id, recipient_name, phone, line1, line2,
                               city, state_code, postal_code, country, default_flag, version, created_at, updated_at
                        FROM public.customer_addresses
                        WHERE tenant_id = :tenantId AND customer_id = :customerId AND id = :addressId
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("addressId", addressId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CustomerAddressRecord> lockByIdAndCustomer(UUID tenantId, UUID customerId, UUID addressId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, customer_id, recipient_name, phone, line1, line2,
                               city, state_code, postal_code, country, default_flag, version, created_at, updated_at
                        FROM public.customer_addresses
                        WHERE tenant_id = :tenantId AND customer_id = :customerId AND id = :addressId
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("addressId", addressId)
                .query(this::mapRow)
                .optional();
    }

    public int countByCustomer(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT count(*)::int
                        FROM public.customer_addresses
                        WHERE tenant_id = :tenantId AND customer_id = :customerId
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(Integer.class)
                .single();
    }

    public Map<UUID, Integer> countByCustomerIds(UUID tenantId, List<UUID> customerIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (customerIds == null || customerIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Integer> counts = new HashMap<>();
        jdbcClient
                .sql("""
                        SELECT customer_id, count(*)::int AS cnt
                        FROM public.customer_addresses
                        WHERE tenant_id = :tenantId AND customer_id = ANY(:customerIds)
                        GROUP BY customer_id
                        """)
                .param("tenantId", tenantId)
                .param("customerIds", customerIds.toArray(UUID[]::new))
                .query(rs -> {
                    counts.put(rs.getObject("customer_id", UUID.class), rs.getInt("cnt"));
                });
        return counts;
    }

    public int clearDefaultForCustomer(UUID tenantId, UUID customerId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.customer_addresses
                        SET default_flag = false,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId AND customer_id = :customerId AND default_flag = true
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("now", toUtcOffset(now))
                .update();
    }

    public void insert(CustomerAddressRecord address) {
        tenantTxExecutor.bindCurrentTransactionToTenant(address.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.customer_addresses (
                            id, tenant_id, customer_id, recipient_name, phone, line1, line2,
                            city, state_code, postal_code, country, default_flag, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :customerId, :recipientName, :phone, :line1, :line2,
                            :city, :stateCode, :postalCode, :country, :defaultFlag, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", address.id())
                .param("tenantId", address.tenantId())
                .param("customerId", address.customerId())
                .param("recipientName", address.recipientName())
                .param("phone", address.phone())
                .param("line1", address.line1())
                .param("line2", address.line2())
                .param("city", address.city())
                .param("stateCode", address.stateCode())
                .param("postalCode", address.postalCode())
                .param("country", address.country())
                .param("defaultFlag", address.defaultFlag())
                .param("version", address.version())
                .param("createdAt", toUtcOffset(address.createdAt()))
                .param("updatedAt", toUtcOffset(address.updatedAt()))
                .update();
    }

    public int updateWithVersion(
            UUID tenantId,
            UUID customerId,
            UUID addressId,
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country,
            boolean defaultFlag,
            long expectedVersion,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.customer_addresses
                        SET recipient_name = :recipientName,
                            phone = :phone,
                            line1 = :line1,
                            line2 = :line2,
                            city = :city,
                            state_code = :stateCode,
                            postal_code = :postalCode,
                            country = :country,
                            default_flag = :defaultFlag,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND customer_id = :customerId
                          AND id = :addressId
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("addressId", addressId)
                .param("recipientName", recipientName)
                .param("phone", phone)
                .param("line1", line1)
                .param("line2", line2)
                .param("city", city)
                .param("stateCode", stateCode)
                .param("postalCode", postalCode)
                .param("country", country)
                .param("defaultFlag", defaultFlag)
                .param("expectedVersion", expectedVersion)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int deleteByIdAndCustomer(UUID tenantId, UUID customerId, UUID addressId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        DELETE FROM public.customer_addresses
                        WHERE tenant_id = :tenantId AND customer_id = :customerId AND id = :addressId
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("addressId", addressId)
                .update();
    }

    public int deleteAllForCustomer(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        DELETE FROM public.customer_addresses
                        WHERE tenant_id = :tenantId AND customer_id = :customerId
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .update();
    }

    public Optional<CustomerAddressRecord> lockEarliestRemainingAddress(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, customer_id, recipient_name, phone, line1, line2,
                               city, state_code, postal_code, country, default_flag, version, created_at, updated_at
                        FROM public.customer_addresses
                        WHERE tenant_id = :tenantId AND customer_id = :customerId
                        ORDER BY created_at ASC, id ASC
                        LIMIT 1
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapRow)
                .optional();
    }

    public int setDefaultFlag(UUID tenantId, UUID customerId, UUID addressId, boolean defaultFlag, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.customer_addresses
                        SET default_flag = :defaultFlag,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId AND customer_id = :customerId AND id = :addressId
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("addressId", addressId)
                .param("defaultFlag", defaultFlag)
                .param("now", toUtcOffset(now))
                .update();
    }

    private CustomerAddressRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new CustomerAddressRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getString("recipient_name"),
                rs.getString("phone"),
                rs.getString("line1"),
                rs.getString("line2"),
                rs.getString("city"),
                rs.getString("state_code"),
                rs.getString("postal_code"),
                rs.getString("country").trim(),
                rs.getBoolean("default_flag"),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
