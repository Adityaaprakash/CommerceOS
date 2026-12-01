package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.MeasurementUnit;
import com.commerceos.catalog.domain.SizeGuide;
import com.commerceos.catalog.domain.SizeGuideMeasurements;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.nio.charset.StandardCharsets;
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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * JDBC repository for tenant-scoped {@code size_guides} protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class SizeGuideJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public SizeGuideJdbcRepository(
            JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor, JsonMapper jsonMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public Optional<SizeGuide> findById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, title, unit_default, measurements,
                               fit_notes, active, version, created_at, updated_at
                        FROM public.size_guides
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .query(this::mapSizeGuide)
                .optional();
    }

    public Optional<SizeGuide> findByCode(UUID tenantId, String code) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, title, unit_default, measurements,
                               fit_notes, active, version, created_at, updated_at
                        FROM public.size_guides
                        WHERE tenant_id = :tenantId AND code = :code
                        """)
                .param("tenantId", tenantId)
                .param("code", code)
                .query(this::mapSizeGuide)
                .optional();
    }

    public Optional<SizeGuide> lockById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, title, unit_default, measurements,
                               fit_notes, active, version, created_at, updated_at
                        FROM public.size_guides
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .query(this::mapSizeGuide)
                .optional();
    }

    public Optional<SizeGuide> lockForShareById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, title, unit_default, measurements,
                               fit_notes, active, version, created_at, updated_at
                        FROM public.size_guides
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .query(this::mapSizeGuide)
                .optional();
    }

    public List<SizeGuide> listKeyset(
            UUID tenantId, Boolean activeFilter, Instant cursorCreatedAt, UUID cursorId, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, code, title, unit_default, measurements,
                       fit_notes, active, version, created_at, updated_at
                FROM public.size_guides
                WHERE tenant_id = :tenantId
                """);
        if (activeFilter != null) {
            sql.append(" AND active = :active");
        }
        if (cursorCreatedAt != null && cursorId != null) {
            sql.append(" AND (created_at < :cursorCreatedAt OR (created_at = :cursorCreatedAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (activeFilter != null) {
            spec = spec.param("active", activeFilter);
        }
        if (cursorCreatedAt != null && cursorId != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursorCreatedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne).query(this::mapSizeGuide).list();
    }

    public void insert(SizeGuide guide) {
        tenantTxExecutor.bindCurrentTransactionToTenant(guide.tenantId());
        String measurementsJson = serializeMeasurements(guide.measurements());
        jdbcClient
                .sql("""
                        INSERT INTO public.size_guides (
                            id, tenant_id, code, title, unit_default, measurements,
                            fit_notes, active, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :code, :title, :unitDefault, CAST(:measurements AS jsonb),
                            :fitNotes, :active, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", guide.id())
                .param("tenantId", guide.tenantId())
                .param("code", guide.code())
                .param("title", guide.title())
                .param("unitDefault", guide.unitDefault().name())
                .param("measurements", measurementsJson)
                .param("fitNotes", guide.fitNotes())
                .param("active", guide.active())
                .param("version", guide.version())
                .param("createdAt", toUtcOffset(guide.createdAt()))
                .param("updatedAt", toUtcOffset(guide.updatedAt()))
                .update();
    }

    public int updateWithVersion(SizeGuide updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        String measurementsJson = serializeMeasurements(updated.measurements());
        return jdbcClient
                .sql("""
                        UPDATE public.size_guides
                        SET code = :code,
                            title = :title,
                            unit_default = :unitDefault,
                            measurements = CAST(:measurements AS jsonb),
                            fit_notes = :fitNotes,
                            active = :active,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("code", updated.code())
                .param("title", updated.title())
                .param("unitDefault", updated.unitDefault().name())
                .param("measurements", measurementsJson)
                .param("fitNotes", updated.fitNotes())
                .param("active", updated.active())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("expectedVersion", expectedVersion)
                .update();
    }

    private String serializeMeasurements(SizeGuideMeasurements measurements) {
        try {
            String json = jsonMapper.writeValueAsString(measurements);
            if (json.getBytes(StandardCharsets.UTF_8).length > SizeGuideMeasurements.MAX_JSON_BYTES) {
                throw com.commerceos.shared.error.CommerceOsException.validationFailed(
                        "Measurements payload exceeds maximum size.",
                        List.of(new FieldViolation(
                                "/measurements",
                                "Measurements JSON must not exceed " + SizeGuideMeasurements.MAX_JSON_BYTES + " bytes.",
                                "PAYLOAD_TOO_LARGE")));
            }
            return json;
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize size guide measurements", ex);
        }
    }

    private SizeGuide mapSizeGuide(ResultSet rs, int rowNum) throws SQLException {
        String rawJson = rs.getString("measurements");
        SizeGuideMeasurements measurements;
        try {
            measurements = jsonMapper.readValue(rawJson, SizeGuideMeasurements.class);
        } catch (JacksonException ex) {
            throw new SQLException("Corrupted size guide measurements JSON in database", ex);
        }
        return new SizeGuide(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("code"),
                rs.getString("title"),
                MeasurementUnit.valueOf(rs.getString("unit_default")),
                measurements,
                rs.getString("fit_notes"),
                rs.getBoolean("active"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
