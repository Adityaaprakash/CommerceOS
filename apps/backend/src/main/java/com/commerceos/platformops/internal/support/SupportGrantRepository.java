package com.commerceos.platformops.internal.support;

import com.commerceos.platformops.application.SupportGrantModels.SupportGrantRecord;
import com.commerceos.platformops.application.SupportGrantModels.SupportGrantStatus;
import com.commerceos.platformops.application.SupportScope;
import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.support.AbstractSqlTypeValue;
import org.springframework.stereotype.Repository;

/**
 * JDBC repository for global dual-control {@code public.support_grants} records.
 */
@Repository
public class SupportGrantRepository {

    private static final String SELECT_COLUMNS = """
            SELECT id, operator_id, target_tenant_id, ticket_ref, reason, scopes, status,
                   requested_by, approved_by, approved_at, expires_at, revoked_by, revoked_at,
                   revocation_reason, created_at, updated_at
            FROM public.support_grants
            """;

    private final JdbcClient jdbcClient;

    public SupportGrantRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public void insertSupportGrant(
            UUID id,
            UUID operatorId,
            UUID targetTenantId,
            String ticketRef,
            String reason,
            Set<SupportScope> scopes,
            UUID requestedBy,
            Instant expiresAt,
            Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.support_grants (
                            id, operator_id, target_tenant_id, ticket_ref, reason, scopes, status,
                            requested_by, approved_by, approved_at, expires_at, revoked_by, revoked_at,
                            revocation_reason, created_at, updated_at
                        ) VALUES (
                            :id, :operatorId, :targetTenantId, :ticketRef, :reason, :scopes, 'PENDING_APPROVAL',
                            :requestedBy, NULL, NULL, :expiresAt, NULL, NULL,
                            NULL, :now, :now
                        )
                        """)
                .param("id", id)
                .param("operatorId", operatorId)
                .param("targetTenantId", targetTenantId)
                .param("ticketRef", ticketRef)
                .param("reason", reason)
                .param("scopes", textArrayValue(SupportScope.toCanonicalSortedNames(scopes)))
                .param("requestedBy", requestedBy)
                .param("expiresAt", toUtcOffset(expiresAt))
                .param("now", utcNow)
                .update();
    }

    public Optional<SupportGrantRecord> findById(UUID grantId) {
        return jdbcClient
                .sql(SELECT_COLUMNS + " WHERE id = :grantId")
                .param("grantId", grantId)
                .query(SupportGrantRepository::mapGrant)
                .optional();
    }

    public Optional<SupportGrantRecord> lockById(UUID grantId) {
        return jdbcClient
                .sql(SELECT_COLUMNS + " WHERE id = :grantId FOR UPDATE")
                .param("grantId", grantId)
                .query(SupportGrantRepository::mapGrant)
                .optional();
    }

    public List<SupportGrantRecord> listByTargetTenant(UUID targetTenantId, int limit) {
        return jdbcClient
                .sql(SELECT_COLUMNS + " WHERE target_tenant_id = :targetTenantId ORDER BY created_at DESC LIMIT :limit")
                .param("targetTenantId", targetTenantId)
                .param("limit", limit)
                .query(SupportGrantRepository::mapGrant)
                .list();
    }

    public List<SupportGrantRecord> listRecent(int limit) {
        return jdbcClient
                .sql(SELECT_COLUMNS + " ORDER BY created_at DESC LIMIT :limit")
                .param("limit", limit)
                .query(SupportGrantRepository::mapGrant)
                .list();
    }

    public int approveGrant(UUID grantId, UUID approvedBy, Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        return jdbcClient
                .sql("""
                        UPDATE public.support_grants
                        SET status = 'APPROVED',
                            approved_by = :approvedBy,
                            approved_at = :now,
                            updated_at = :now
                        WHERE id = :grantId
                          AND status = 'PENDING_APPROVAL'
                          AND approved_by IS NULL
                        """)
                .param("grantId", grantId)
                .param("approvedBy", approvedBy)
                .param("now", utcNow)
                .update();
    }

    public int revokeGrant(UUID grantId, UUID revokedBy, String revocationReason, Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        return jdbcClient
                .sql("""
                        UPDATE public.support_grants
                        SET status = 'REVOKED',
                            revoked_by = :revokedBy,
                            revoked_at = :now,
                            revocation_reason = :reason,
                            updated_at = :now
                        WHERE id = :grantId
                          AND status <> 'REVOKED'
                        """)
                .param("grantId", grantId)
                .param("revokedBy", revokedBy)
                .param("reason", revocationReason)
                .param("now", utcNow)
                .update();
    }

    private static SupportGrantRecord mapGrant(ResultSet rs, int rowNum) throws SQLException {
        return new SupportGrantRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("operator_id", UUID.class),
                rs.getObject("target_tenant_id", UUID.class),
                rs.getString("ticket_ref"),
                rs.getString("reason"),
                parseScopes(readTextArray(rs, "scopes")),
                SupportGrantStatus.valueOf(rs.getString("status")),
                rs.getObject("requested_by", UUID.class),
                rs.getObject("approved_by", UUID.class),
                toInstant(rs.getObject("approved_at", OffsetDateTime.class)),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getObject("revoked_by", UUID.class),
                toInstant(rs.getObject("revoked_at", OffsetDateTime.class)),
                rs.getString("revocation_reason"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static Set<SupportScope> parseScopes(List<String> raw) {
        EnumSet<SupportScope> set = EnumSet.noneOf(SupportScope.class);
        for (String name : raw) {
            set.add(SupportScope.valueOf(name));
        }
        return Collections.unmodifiableSet(set);
    }

    private static List<String> readTextArray(ResultSet rs, String colName) throws SQLException {
        Array pgArr = rs.getArray(colName);
        if (pgArr == null) {
            return List.of();
        }
        try {
            Object raw = pgArr.getArray();
            if (raw instanceof String[] strArr) {
                return Arrays.asList(strArr);
            }
            if (raw instanceof Object[] objArr) {
                return Arrays.stream(objArr).map(Object::toString).toList();
            }
            return List.of();
        } finally {
            pgArr.free();
        }
    }

    private static AbstractSqlTypeValue textArrayValue(List<String> values) {
        String[] arr = values == null ? new String[0] : values.toArray(String[]::new);
        return new AbstractSqlTypeValue() {
            @Override
            protected Object createTypeValue(Connection con, int sqlType, String typeName) throws SQLException {
                return con.createArrayOf("text", arr);
            }
        };
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
