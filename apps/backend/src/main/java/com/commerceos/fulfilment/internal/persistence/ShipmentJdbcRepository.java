package com.commerceos.fulfilment.internal.persistence;

import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShipmentItem;
import com.commerceos.fulfilment.domain.ShipmentState;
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
 * Parameterized JDBC repository for {@code public.shipments} and {@code public.shipment_items}
 * protected by PostgreSQL {@code FORCE ROW LEVEL SECURITY}.
 */
@Repository
public class ShipmentJdbcRepository {

    private static final String SHIPMENT_COLUMNS = """
            id, tenant_id, order_id, origin_location_id, carrier, tracking_number, tracking_url,
            state, operation_key, address_snapshot::text AS address_snapshot_json, charge_paise,
            created_by, packed_by, packed_at, dispatched_by, shipped_at, delivered_by,
            delivered_at, version, created_at, updated_at,
            shipping_connection_id, provider, provider_order_id, provider_shipment_id,
            courier_company_id, pickup_token_number, pickup_scheduled_at, provider_status_code,
            provider_raw_status, manual_fallback, manual_fallback_reason, last_provider_sync_at
            """;

    private static final String SHIPMENT_ITEM_COLUMNS = """
            id, tenant_id, shipment_id, order_id, order_item_id, quantity, created_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ShipmentJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insertShipment(Shipment s) {
        tenantTxExecutor.bindCurrentTransactionToTenant(s.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.shipments (
                            id, tenant_id, order_id, origin_location_id, carrier, tracking_number,
                            tracking_url, state, operation_key, address_snapshot, charge_paise,
                            created_by, packed_by, packed_at, dispatched_by, shipped_at,
                            delivered_by, delivered_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :orderId, :originLocationId, :carrier, :trackingNumber,
                            :trackingUrl, :state, :operationKey, cast(:addressSnap as jsonb), :chargePaise,
                            :createdBy, :packedBy, :packedAt, :dispatchedBy, :shippedAt,
                            :deliveredBy, :deliveredAt, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", s.id())
                .param("tenantId", s.tenantId())
                .param("orderId", s.orderId())
                .param("originLocationId", s.originLocationId())
                .param("carrier", s.carrier())
                .param("trackingNumber", s.trackingNumber())
                .param("trackingUrl", s.trackingUrl())
                .param("state", s.state().name())
                .param("operationKey", s.operationKey())
                .param("addressSnap", s.addressSnapshotJson())
                .param("chargePaise", s.chargePaise())
                .param("createdBy", s.createdBy())
                .param("packedBy", s.packedBy())
                .param("packedAt", utc(s.packedAt()))
                .param("dispatchedBy", s.dispatchedBy())
                .param("shippedAt", utc(s.shippedAt()))
                .param("deliveredBy", s.deliveredBy())
                .param("deliveredAt", utc(s.deliveredAt()))
                .param("version", s.version())
                .param("createdAt", utc(s.createdAt()))
                .param("updatedAt", utc(s.updatedAt()))
                .update();
    }

    public void insertShipmentItems(List<ShipmentItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        tenantTxExecutor.bindCurrentTransactionToTenant(items.getFirst().tenantId());
        for (ShipmentItem item : items) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.shipment_items (
                                id, tenant_id, shipment_id, order_id, order_item_id, quantity, created_at
                            ) VALUES (
                                :id, :tenantId, :shipmentId, :orderId, :orderItemId, :quantity, :createdAt
                            )
                            """)
                    .param("id", item.id())
                    .param("tenantId", item.tenantId())
                    .param("shipmentId", item.shipmentId())
                    .param("orderId", item.orderId())
                    .param("orderItemId", item.orderItemId())
                    .param("quantity", item.quantity())
                    .param("createdAt", utc(item.createdAt()))
                    .update();
        }
    }

    public Optional<Shipment> findById(UUID tenantId, UUID shipmentId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + SHIPMENT_COLUMNS + " FROM public.shipments WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", shipmentId)
                .query(this::mapShipment)
                .optional();
    }

    public Optional<Shipment> lockByIdForUpdate(UUID tenantId, UUID shipmentId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + SHIPMENT_COLUMNS
                        + " FROM public.shipments WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", shipmentId)
                .query(this::mapShipment)
                .optional();
    }

    public List<Shipment> findByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + SHIPMENT_COLUMNS
                        + " FROM public.shipments WHERE tenant_id = :tenantId AND order_id = :orderId"
                        + " ORDER BY created_at ASC, id ASC")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapShipment)
                .list();
    }

    public List<Shipment> lockByOrderIdForUpdate(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + SHIPMENT_COLUMNS
                        + " FROM public.shipments WHERE tenant_id = :tenantId AND order_id = :orderId"
                        + " ORDER BY id ASC FOR UPDATE")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapShipment)
                .list();
    }

    public List<ShipmentItem> findItemsByShipmentId(UUID tenantId, UUID shipmentId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + SHIPMENT_ITEM_COLUMNS
                        + " FROM public.shipment_items WHERE tenant_id = :tenantId AND shipment_id = :shipmentId"
                        + " ORDER BY order_item_id ASC, id ASC")
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .query(this::mapShipmentItem)
                .list();
    }

    public List<ShipmentItem> findItemsByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + SHIPMENT_ITEM_COLUMNS
                        + " FROM public.shipment_items WHERE tenant_id = :tenantId AND order_id = :orderId"
                        + " ORDER BY created_at ASC, id ASC")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapShipmentItem)
                .list();
    }

    public int markPacked(
            UUID tenantId, UUID shipmentId, long expectedVersion, String actorId, Instant packedAt, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipments
                        SET state = 'PACKED',
                            packed_by = :actorId,
                            packed_at = :packedAt,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :shipmentId
                          AND state = 'DRAFT'
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("expectedVersion", expectedVersion)
                .param("actorId", actorId)
                .param("packedAt", utc(packedAt))
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int markDispatched(
            UUID tenantId,
            UUID shipmentId,
            long expectedVersion,
            String carrier,
            String trackingNumber,
            String trackingUrl,
            String actorId,
            Instant shippedAt,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipments
                        SET state = 'SHIPPED',
                            carrier = :carrier,
                            tracking_number = :trackingNumber,
                            tracking_url = :trackingUrl,
                            dispatched_by = :actorId,
                            shipped_at = :shippedAt,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :shipmentId
                          AND state = 'PACKED'
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("expectedVersion", expectedVersion)
                .param("carrier", carrier)
                .param("trackingNumber", trackingNumber)
                .param("trackingUrl", trackingUrl)
                .param("actorId", actorId)
                .param("shippedAt", utc(shippedAt))
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int markDelivered(
            UUID tenantId,
            UUID shipmentId,
            ShipmentState expectedState,
            long expectedVersion,
            String actorId,
            Instant deliveredAt,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipments
                        SET state = 'DELIVERED',
                            delivered_by = :actorId,
                            delivered_at = :deliveredAt,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :shipmentId
                          AND state = :expectedState
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("expectedState", expectedState.name())
                .param("expectedVersion", expectedVersion)
                .param("actorId", actorId)
                .param("deliveredAt", utc(deliveredAt))
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int recordProviderShipmentCreated(
            UUID tenantId,
            UUID shipmentId,
            long expectedVersion,
            UUID shippingConnectionId,
            ShippingProvider provider,
            String providerOrderId,
            String providerShipmentId,
            String providerRawStatus,
            Instant syncAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipments
                        SET shipping_connection_id = :connectionId,
                            provider = :provider,
                            provider_order_id = :providerOrderId,
                            provider_shipment_id = :providerShipmentId,
                            provider_raw_status = :providerRawStatus,
                            last_provider_sync_at = :syncAt,
                            version = version + 1,
                            updated_at = :syncAt
                        WHERE tenant_id = :tenantId
                          AND id = :shipmentId
                          AND version = :expectedVersion
                          AND provider_shipment_id IS NULL
                        """)
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("expectedVersion", expectedVersion)
                .param("connectionId", shippingConnectionId)
                .param("provider", provider.name())
                .param("providerOrderId", providerOrderId)
                .param("providerShipmentId", providerShipmentId)
                .param("providerRawStatus", providerRawStatus)
                .param("syncAt", utc(syncAt))
                .update();
    }

    public int recordProviderAwbAssigned(
            UUID tenantId,
            UUID shipmentId,
            long expectedVersion,
            String carrier,
            String trackingNumber,
            String trackingUrl,
            String courierCompanyId,
            String providerRawStatus,
            Instant syncAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipments
                        SET carrier = COALESCE(:carrier, carrier),
                            tracking_number = :trackingNumber,
                            tracking_url = COALESCE(:trackingUrl, tracking_url),
                            courier_company_id = COALESCE(:courierCompanyId, courier_company_id),
                            provider_raw_status = COALESCE(:providerRawStatus, provider_raw_status),
                            last_provider_sync_at = :syncAt,
                            version = version + 1,
                            updated_at = :syncAt
                        WHERE tenant_id = :tenantId
                          AND id = :shipmentId
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("expectedVersion", expectedVersion)
                .param("carrier", carrier)
                .param("trackingNumber", trackingNumber)
                .param("trackingUrl", trackingUrl)
                .param("courierCompanyId", courierCompanyId)
                .param("providerRawStatus", providerRawStatus)
                .param("syncAt", utc(syncAt))
                .update();
    }

    public int recordProviderPickupScheduled(
            UUID tenantId,
            UUID shipmentId,
            long expectedVersion,
            String pickupTokenNumber,
            Instant pickupScheduledAt,
            String providerRawStatus,
            Instant syncAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipments
                        SET pickup_token_number = :pickupTokenNumber,
                            pickup_scheduled_at = :pickupScheduledAt,
                            provider_raw_status = COALESCE(:providerRawStatus, provider_raw_status),
                            last_provider_sync_at = :syncAt,
                            version = version + 1,
                            updated_at = :syncAt
                        WHERE tenant_id = :tenantId
                          AND id = :shipmentId
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("expectedVersion", expectedVersion)
                .param("pickupTokenNumber", pickupTokenNumber)
                .param("pickupScheduledAt", utc(pickupScheduledAt))
                .param("providerRawStatus", providerRawStatus)
                .param("syncAt", utc(syncAt))
                .update();
    }

    public Optional<Shipment> findByProviderReference(
            UUID tenantId, UUID connectionId, String providerShipmentId, String awbCode) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (providerShipmentId != null && !providerShipmentId.isBlank()) {
            Optional<Shipment> byShipId = jdbcClient
                    .sql("SELECT " + SHIPMENT_COLUMNS
                            + " FROM public.shipments"
                            + " WHERE tenant_id = :tenantId AND provider = 'SHIPROCKET'"
                            + " AND shipping_connection_id = :connId"
                            + " AND provider_shipment_id = :providerShipmentId"
                            + " LIMIT 1")
                    .param("tenantId", tenantId)
                    .param("connId", connectionId)
                    .param("providerShipmentId", providerShipmentId.trim())
                    .query(this::mapShipment)
                    .optional();
            if (byShipId.isPresent()) {
                return byShipId;
            }
        }
        if (awbCode != null && !awbCode.isBlank()) {
            return jdbcClient
                    .sql("SELECT " + SHIPMENT_COLUMNS
                            + " FROM public.shipments"
                            + " WHERE tenant_id = :tenantId AND provider = 'SHIPROCKET'"
                            + " AND shipping_connection_id = :connId"
                            + " AND tracking_number = :awb"
                            + " LIMIT 1")
                    .param("tenantId", tenantId)
                    .param("connId", connectionId)
                    .param("awb", awbCode.trim())
                    .query(this::mapShipment)
                    .optional();
        }
        return Optional.empty();
    }

    public List<Shipment> findTrackableShiprocketShipments(UUID tenantId, Instant syncBeforeCutoff, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + SHIPMENT_COLUMNS
                        + " FROM public.shipments"
                        + " WHERE tenant_id = :tenantId"
                        + " AND provider = 'SHIPROCKET'"
                        + " AND state IN ('SHIPPED', 'DELIVERY_EXCEPTION', 'RTO')"
                        + " AND manual_fallback = false"
                        + " AND shipping_connection_id IS NOT NULL"
                        + " AND (last_provider_sync_at IS NULL OR last_provider_sync_at <= :cutoff)"
                        + " ORDER BY last_provider_sync_at ASC NULLS FIRST, id ASC"
                        + " LIMIT :limit")
                .param("tenantId", tenantId)
                .param("cutoff", utc(syncBeforeCutoff))
                .param("limit", limit)
                .query(this::mapShipment)
                .list();
    }

    public int applyProviderStateTransition(
            UUID tenantId,
            UUID shipmentId,
            ShipmentState expectedState,
            long expectedVersion,
            ShipmentState targetState,
            Integer statusCode,
            String rawStatus,
            String trackingUrl,
            String deliveredActor,
            Instant deliveredAt,
            Instant syncAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        boolean delivering = targetState == ShipmentState.DELIVERED;
        return jdbcClient
                .sql("""
                        UPDATE public.shipments
                        SET state = :targetState,
                            delivered_by = CASE WHEN :delivering THEN :deliveredActor ELSE delivered_by END,
                            delivered_at = CASE WHEN :delivering THEN :deliveredAt ELSE delivered_at END,
                            provider_status_code = COALESCE(:statusCode, provider_status_code),
                            provider_raw_status = COALESCE(:rawStatus, provider_raw_status),
                            tracking_url = COALESCE(:trackingUrl, tracking_url),
                            last_provider_sync_at = :syncAt,
                            version = version + 1,
                            updated_at = :syncAt
                        WHERE tenant_id = :tenantId
                          AND id = :shipmentId
                          AND state = :expectedState
                          AND version = :expectedVersion
                        """)
                .param("targetState", targetState.name())
                .param("delivering", delivering)
                .param("deliveredActor", deliveredActor)
                .param("deliveredAt", utc(deliveredAt))
                .param("statusCode", statusCode)
                .param("rawStatus", rawStatus)
                .param("trackingUrl", trackingUrl)
                .param("syncAt", utc(syncAt))
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("expectedState", expectedState.name())
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public int updateProviderTrackingMetadata(
            UUID tenantId,
            UUID shipmentId,
            long expectedVersion,
            Integer statusCode,
            String rawStatus,
            Instant syncAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipments
                        SET provider_status_code = COALESCE(:statusCode, provider_status_code),
                            provider_raw_status = COALESCE(:rawStatus, provider_raw_status),
                            last_provider_sync_at = :syncAt,
                            version = version + 1,
                            updated_at = :syncAt
                        WHERE tenant_id = :tenantId
                          AND id = :shipmentId
                          AND version = :expectedVersion
                        """)
                .param("statusCode", statusCode)
                .param("rawStatus", rawStatus)
                .param("syncAt", utc(syncAt))
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public int markManualFallback(
            UUID tenantId,
            UUID shipmentId,
            long expectedVersion,
            String reason,
            String carrier,
            String trackingNumber,
            String trackingUrl,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipments
                        SET manual_fallback = true,
                            manual_fallback_reason = :reason,
                            carrier = COALESCE(:carrier, carrier),
                            tracking_number = COALESCE(:trackingNumber, tracking_number),
                            tracking_url = COALESCE(:trackingUrl, tracking_url),
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :shipmentId
                          AND version = :expectedVersion
                          AND state IN ('DRAFT', 'PACKED')
                        """)
                .param("reason", reason)
                .param("carrier", carrier)
                .param("trackingNumber", trackingNumber)
                .param("trackingUrl", trackingUrl)
                .param("updatedAt", utc(updatedAt))
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    private Shipment mapShipment(ResultSet rs, int rowNum) throws SQLException {
        String providerRaw = rs.getString("provider");
        return new Shipment(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("origin_location_id", UUID.class),
                rs.getString("carrier"),
                rs.getString("tracking_number"),
                rs.getString("tracking_url"),
                ShipmentState.valueOf(rs.getString("state")),
                rs.getString("operation_key"),
                rs.getString("address_snapshot_json"),
                rs.getLong("charge_paise"),
                rs.getString("created_by"),
                rs.getString("packed_by"),
                toInstant(rs.getObject("packed_at", OffsetDateTime.class)),
                rs.getString("dispatched_by"),
                toInstant(rs.getObject("shipped_at", OffsetDateTime.class)),
                rs.getString("delivered_by"),
                toInstant(rs.getObject("delivered_at", OffsetDateTime.class)),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)),
                rs.getObject("shipping_connection_id", UUID.class),
                providerRaw == null ? null : ShippingProvider.valueOf(providerRaw),
                rs.getString("provider_order_id"),
                rs.getString("provider_shipment_id"),
                rs.getString("courier_company_id"),
                rs.getString("pickup_token_number"),
                toInstant(rs.getObject("pickup_scheduled_at", OffsetDateTime.class)),
                rs.getObject("provider_status_code", Integer.class),
                rs.getString("provider_raw_status"),
                rs.getBoolean("manual_fallback"),
                rs.getString("manual_fallback_reason"),
                toInstant(rs.getObject("last_provider_sync_at", OffsetDateTime.class)));
    }

    private ShipmentItem mapShipmentItem(ResultSet rs, int rowNum) throws SQLException {
        return new ShipmentItem(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("shipment_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("order_item_id", UUID.class),
                rs.getInt("quantity"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
