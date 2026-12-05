package com.commerceos.customers.internal.persistence;

import com.commerceos.customers.domain.CustomerInputPolicy;
import com.commerceos.customers.domain.CustomerLifecycleStatus;
import com.commerceos.customers.domain.CustomerPrivacyPolicy;
import com.commerceos.customers.domain.CustomerRecord;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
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
 * JDBC repository for tenant-scoped {@code customers} protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class CustomerJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CustomerJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public Optional<CustomerRecord> insertIfAbsentForShopper(CustomerRecord customer) {
        tenantTxExecutor.bindCurrentTransactionToTenant(customer.tenantId());
        return jdbcClient
                .sql("""
                        INSERT INTO public.customers (
                            id, tenant_id, shopper_identity_id, normalized_email, display_name,
                            phone, status, marketing_consent, anonymized_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :shopperIdentityId, :normalizedEmail, :displayName,
                            :phone, :status, :marketingConsent, :anonymizedAt, :version, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, shopper_identity_id) WHERE shopper_identity_id IS NOT NULL
                        DO NOTHING
                        RETURNING id, tenant_id, shopper_identity_id, normalized_email, display_name,
                                  phone, status, marketing_consent, anonymized_at, version, created_at, updated_at
                        """)
                .param("id", customer.id())
                .param("tenantId", customer.tenantId())
                .param("shopperIdentityId", customer.shopperIdentityId())
                .param("normalizedEmail", customer.normalizedEmail())
                .param("displayName", customer.displayName())
                .param("phone", customer.phone())
                .param("status", customer.status().name())
                .param("marketingConsent", customer.marketingConsent())
                .param("anonymizedAt", toUtcOffset(customer.anonymizedAt()))
                .param("version", customer.version())
                .param("createdAt", toUtcOffset(customer.createdAt()))
                .param("updatedAt", toUtcOffset(customer.updatedAt()))
                .query(this::mapRow)
                .optional();
    }

    public Optional<CustomerRecord> findByShopperIdentityId(UUID tenantId, UUID shopperIdentityId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, shopper_identity_id, normalized_email, display_name,
                               phone, status, marketing_consent, anonymized_at, version, created_at, updated_at
                        FROM public.customers
                        WHERE tenant_id = :tenantId AND shopper_identity_id = :shopperIdentityId
                        """)
                .param("tenantId", tenantId)
                .param("shopperIdentityId", shopperIdentityId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CustomerRecord> lockByShopperIdentityId(UUID tenantId, UUID shopperIdentityId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, shopper_identity_id, normalized_email, display_name,
                               phone, status, marketing_consent, anonymized_at, version, created_at, updated_at
                        FROM public.customers
                        WHERE tenant_id = :tenantId AND shopper_identity_id = :shopperIdentityId
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("shopperIdentityId", shopperIdentityId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CustomerRecord> findById(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, shopper_identity_id, normalized_email, display_name,
                               phone, status, marketing_consent, anonymized_at, version, created_at, updated_at
                        FROM public.customers
                        WHERE tenant_id = :tenantId AND id = :customerId
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CustomerRecord> lockById(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, shopper_identity_id, normalized_email, display_name,
                               phone, status, marketing_consent, anonymized_at, version, created_at, updated_at
                        FROM public.customers
                        WHERE tenant_id = :tenantId AND id = :customerId
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CustomerRecord> lockByIdForShare(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, shopper_identity_id, normalized_email, display_name,
                               phone, status, marketing_consent, anonymized_at, version, created_at, updated_at
                        FROM public.customers
                        WHERE tenant_id = :tenantId AND id = :customerId
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CustomerRecord> lockByShopperIdentityIdForShare(UUID tenantId, UUID shopperIdentityId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, shopper_identity_id, normalized_email, display_name,
                               phone, status, marketing_consent, anonymized_at, version, created_at, updated_at
                        FROM public.customers
                        WHERE tenant_id = :tenantId AND shopper_identity_id = :shopperIdentityId
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("shopperIdentityId", shopperIdentityId)
                .query(this::mapRow)
                .optional();
    }

    public int updateProfileWithVersion(
            UUID tenantId,
            UUID customerId,
            String displayName,
            String phone,
            boolean marketingConsent,
            long expectedVersion,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.customers
                        SET display_name = :displayName,
                            phone = :phone,
                            marketing_consent = :marketingConsent,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :customerId
                          AND version = :expectedVersion
                          AND status = 'ACTIVE'
                          AND anonymized_at IS NULL
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("displayName", displayName)
                .param("phone", phone)
                .param("marketingConsent", marketingConsent)
                .param("expectedVersion", expectedVersion)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int anonymizeCustomer(UUID tenantId, UUID customerId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.customers
                        SET display_name = :anonymizedName,
                            normalized_email = NULL,
                            phone = NULL,
                            marketing_consent = false,
                            status = 'ANONYMIZED',
                            anonymized_at = COALESCE(anonymized_at, :now),
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId AND id = :customerId
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("anonymizedName", CustomerPrivacyPolicy.ANONYMIZED_DISPLAY_NAME)
                .param("now", toUtcOffset(now))
                .update();
    }

    public List<CustomerRecord> searchDirectory(
            UUID tenantId, String normalizedQuery, DecodedCursor cursor, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String likePattern =
                normalizedQuery != null ? "%" + CustomerInputPolicy.escapeLikePattern(normalizedQuery) + "%" : null;
        String exactEmail = normalizedQuery != null && normalizedQuery.indexOf('@') > 0 ? normalizedQuery : null;
        String exactPhone = CustomerInputPolicy.normalizeExactSearchPhoneOrNull(normalizedQuery);
        String last4Phone = CustomerInputPolicy.normalizeSearchLast4PhoneOrNull(normalizedQuery);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, shopper_identity_id, normalized_email, display_name,
                               phone, status, marketing_consent, anonymized_at, version, created_at, updated_at
                        FROM public.customers
                        WHERE tenant_id = :tenantId
                          AND (
                                :hasQuery = false
                                OR (
                                    anonymized_at IS NULL
                                    AND (
                                        lower(display_name) LIKE :likePattern ESCAPE '\\'
                                        OR (
                                            :exactEmail <> ''
                                            AND normalized_email IS NOT NULL
                                            AND normalized_email = :exactEmail
                                        )
                                        OR (:exactPhone <> '' AND phone IS NOT NULL AND phone = :exactPhone)
                                        OR (:last4Phone <> '' AND phone IS NOT NULL AND right(phone, 4) = :last4Phone)
                                    )
                                )
                              )
                          AND (
                                CAST(:cursorTs AS timestamptz) IS NULL
                                OR (created_at, id) < (CAST(:cursorTs AS timestamptz), CAST(:cursorId AS uuid))
                              )
                        ORDER BY created_at DESC, id DESC
                        LIMIT :limitPlusOne
                        """)
                .param("tenantId", tenantId)
                .param("hasQuery", normalizedQuery != null)
                .param("likePattern", likePattern == null ? "" : likePattern)
                .param("exactEmail", exactEmail == null ? "" : exactEmail)
                .param("exactPhone", exactPhone == null ? "" : exactPhone)
                .param("last4Phone", last4Phone == null ? "" : last4Phone)
                .param("cursorTs", cursor == null ? null : toUtcOffset(cursor.timestamp()))
                .param("cursorId", cursor == null ? null : cursor.id())
                .param("limitPlusOne", limitPlusOne)
                .query(this::mapRow)
                .list();
    }

    private CustomerRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new CustomerRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("shopper_identity_id", UUID.class),
                rs.getString("normalized_email"),
                rs.getString("display_name"),
                rs.getString("phone"),
                CustomerLifecycleStatus.valueOf(rs.getString("status")),
                rs.getBoolean("marketing_consent"),
                toInstant(rs.getObject("anonymized_at", OffsetDateTime.class)),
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
