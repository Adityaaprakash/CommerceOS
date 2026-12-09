package com.commerceos.fulfilment.internal.persistence;

import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.domain.ShippingTrackingEvent;
import com.commerceos.fulfilment.domain.ShippingTrackingEvent.TrackingEventSource;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Append-only JDBC repository for {@code public.shipping_tracking_events}. */
@Repository
public class ShippingTrackingEventJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, shipment_id, source, provider_status_code, provider_raw_status,
            mapped_state, activity_summary, event_dedup_key, occurred_at, created_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ShippingTrackingEventJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public boolean insertIfAbsent(ShippingTrackingEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(event.tenantId());
        int rows = jdbcClient
                .sql("""
                        INSERT INTO public.shipping_tracking_events (
                            id, tenant_id, shipment_id, source, provider_status_code,
                            provider_raw_status, mapped_state, activity_summary,
                            event_dedup_key, occurred_at, created_at
                        ) VALUES (
                            :id, :tenantId, :shipmentId, :source, :statusCode,
                            :rawStatus, :mappedState, :summary,
                            :dedupKey, :occurredAt, :createdAt
                        )
                        ON CONFLICT (tenant_id, shipment_id, source, event_dedup_key)
                            WHERE event_dedup_key IS NOT NULL
                        DO NOTHING
                        """)
                .param("id", event.id())
                .param("tenantId", event.tenantId())
                .param("shipmentId", event.shipmentId())
                .param("source", event.source().name())
                .param("statusCode", event.providerStatusCode())
                .param("rawStatus", event.providerRawStatus())
                .param("mappedState", event.mappedState().name())
                .param("summary", event.activitySummary())
                .param("dedupKey", event.eventDedupKey())
                .param("occurredAt", utc(event.occurredAt()))
                .param("createdAt", utc(event.createdAt()))
                .update();
        return rows > 0;
    }

    public List<ShippingTrackingEvent> findByShipmentId(UUID tenantId, UUID shipmentId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.shipping_tracking_events"
                        + " WHERE tenant_id = :tenantId AND shipment_id = :shipmentId"
                        + " ORDER BY occurred_at DESC, id DESC")
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .query(this::mapRow)
                .list();
    }

    private ShippingTrackingEvent mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ShippingTrackingEvent(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("shipment_id", UUID.class),
                TrackingEventSource.valueOf(rs.getString("source")),
                rs.getObject("provider_status_code", Integer.class),
                rs.getString("provider_raw_status"),
                ShipmentState.valueOf(rs.getString("mapped_state")),
                rs.getString("activity_summary"),
                rs.getString("event_dedup_key"),
                toInstant(rs.getObject("occurred_at", OffsetDateTime.class)),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
