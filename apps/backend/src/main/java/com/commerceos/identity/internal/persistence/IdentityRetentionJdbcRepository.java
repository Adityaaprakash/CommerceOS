package com.commerceos.identity.internal.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Parameterized JDBC gateway calling narrow {@code rls_lookup_owner SECURITY DEFINER} routines
 * to purge eligible expired sessions and verification tokens without granting {@code app_runtime}
 * broad {@code DELETE} privileges.
 */
@Repository
public class IdentityRetentionJdbcRepository {

    private final JdbcClient jdbcClient;

    public IdentityRetentionJdbcRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public int purgeExpiredMerchantSessions(Instant now, Instant cutoff, int batchSize) {
        return purgeGlobal(
                "SELECT public.purge_expired_merchant_sessions(CAST(:now AS timestamptz), CAST(:cutoff AS timestamptz), :batchSize)",
                now,
                cutoff,
                batchSize);
    }

    public int purgeExpiredPlatformSessions(Instant now, Instant cutoff, int batchSize) {
        return purgeGlobal(
                "SELECT public.purge_expired_platform_sessions(CAST(:now AS timestamptz), CAST(:cutoff AS timestamptz), :batchSize)",
                now,
                cutoff,
                batchSize);
    }

    public int purgeExpiredMerchantVerificationTokens(Instant cutoff, int batchSize) {
        Integer count = jdbcClient
                .sql(
                        "SELECT public.purge_expired_merchant_verification_tokens(CAST(:cutoff AS timestamptz), :batchSize)")
                .param("cutoff", utc(cutoff))
                .param("batchSize", batchSize)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    public int purgeExpiredShopperSessions(UUID tenantId, Instant now, Instant cutoff, int batchSize) {
        Integer count = jdbcClient
                .sql(
                        "SELECT public.purge_expired_shopper_sessions(:tenantId, CAST(:now AS timestamptz), CAST(:cutoff AS timestamptz), :batchSize)")
                .param("tenantId", tenantId)
                .param("now", utc(now))
                .param("cutoff", utc(cutoff))
                .param("batchSize", batchSize)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    public int purgeExpiredShopperVerificationTokens(UUID tenantId, Instant cutoff, int batchSize) {
        Integer count = jdbcClient
                .sql(
                        "SELECT public.purge_expired_shopper_verification_tokens(:tenantId, CAST(:cutoff AS timestamptz), :batchSize)")
                .param("tenantId", tenantId)
                .param("cutoff", utc(cutoff))
                .param("batchSize", batchSize)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private int purgeGlobal(String sql, Instant now, Instant cutoff, int batchSize) {
        Integer count = jdbcClient
                .sql(sql)
                .param("now", utc(now))
                .param("cutoff", utc(cutoff))
                .param("batchSize", batchSize)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(Objects.requireNonNull(instant), ZoneOffset.UTC);
    }
}
