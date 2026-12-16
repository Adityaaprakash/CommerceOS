package com.commerceos.platformops.internal.analytics;

import com.commerceos.orders.application.OrderAnalyticsReadService;
import com.commerceos.orders.application.OrderAnalyticsReadService.CancellationSnapshot;
import com.commerceos.orders.application.OrderAnalyticsReadService.OrderSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService;
import com.commerceos.payments.application.PaymentAnalyticsReadService.CodSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.PaymentTxSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.RefundSnapshot;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bounded, keyset-paginated, idempotent historical backfill service hydrating normalized
 * {@code public.commerce_events} directly from authoritative committed order, payment, COD,
 * cancellation, and refund records without depending on raw or PII-redacted outbox payloads.
 */
@Service
public class CommerceAnalyticsBackfillService {

    private static final int MAX_BATCH_SIZE = 500;

    private final CommerceEventJdbcRepository eventRepository;
    private final OrderAnalyticsReadService orderReadService;
    private final PaymentAnalyticsReadService paymentReadService;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CommerceEventNormalizationPolicy policy;
    private final Clock clock;

    public CommerceAnalyticsBackfillService(
            CommerceEventJdbcRepository eventRepository,
            OrderAnalyticsReadService orderReadService,
            PaymentAnalyticsReadService paymentReadService,
            TenantTransactionExecutor tenantTxExecutor,
            JsonMapper jsonMapper,
            Clock clock) {
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository must not be null");
        this.orderReadService = Objects.requireNonNull(orderReadService, "orderReadService must not be null");
        this.paymentReadService = Objects.requireNonNull(paymentReadService, "paymentReadService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.policy = new CommerceEventNormalizationPolicy(jsonMapper);
    }

    public int backfillTenant(UUID tenantId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        int bounded = Math.max(1, Math.min(batchSize, MAX_BATCH_SIZE));
        Instant now = clock.instant();
        int total = 0;
        total += backfillOrders(tenantId, bounded, now);
        total += backfillPayments(tenantId, bounded, now);
        total += backfillCod(tenantId, bounded, now);
        total += backfillCancellations(tenantId, bounded, now);
        total += backfillRefunds(tenantId, bounded, now);
        return total;
    }

    private int backfillOrders(UUID tenantId, int batchSize, Instant ingestedAt) {
        int inserted = 0;
        Instant cursorTs = null;
        UUID cursorId = null;
        while (true) {
            List<OrderSnapshot> batch = orderReadService.listOrdersForBackfill(tenantId, cursorTs, cursorId, batchSize);
            if (batch.isEmpty()) {
                break;
            }
            inserted += persistInTx(tenantId, () -> {
                int count = 0;
                for (OrderSnapshot order : batch) {
                    List<CommerceEventRecord> normalized = policy.normalizeOrderLifecycle(
                            order,
                            null,
                            null,
                            "orders.confirmed.v1",
                            CommerceEventNormalizationPolicy.SOURCE_BACKFILL,
                            ingestedAt);
                    for (CommerceEventRecord rec : normalized) {
                        if (eventRepository.insertIdempotent(rec)) {
                            count++;
                        }
                    }
                }
                return count;
            });
            OrderSnapshot last = batch.getLast();
            cursorTs = last.createdAt();
            cursorId = last.id();
            if (batch.size() < batchSize) {
                break;
            }
        }
        return inserted;
    }

    private int backfillPayments(UUID tenantId, int batchSize, Instant ingestedAt) {
        int inserted = 0;
        Instant cursorTs = null;
        UUID cursorId = null;
        while (true) {
            List<PaymentTxSnapshot> batch =
                    paymentReadService.listPaymentTransactionsForBackfill(tenantId, cursorTs, cursorId, batchSize);
            if (batch.isEmpty()) {
                break;
            }
            inserted += persistInTx(tenantId, () -> {
                Map<UUID, OrderSnapshot> cache = new HashMap<>();
                int count = 0;
                for (PaymentTxSnapshot tx : batch) {
                    OrderSnapshot order = resolveOrder(tenantId, tx.orderId(), cache);
                    if (order != null) {
                        for (CommerceEventRecord rec : policy.normalizePaymentCapture(
                                tx,
                                order,
                                null,
                                null,
                                "payments.captured.v1",
                                CommerceEventNormalizationPolicy.SOURCE_BACKFILL,
                                ingestedAt)) {
                            if (eventRepository.insertIdempotent(rec)) {
                                count++;
                            }
                        }
                    }
                }
                return count;
            });
            PaymentTxSnapshot last = batch.getLast();
            cursorTs = last.createdAt();
            cursorId = last.id();
            if (batch.size() < batchSize) {
                break;
            }
        }
        return inserted;
    }

    private int backfillCod(UUID tenantId, int batchSize, Instant ingestedAt) {
        int inserted = 0;
        Instant cursorTs = null;
        UUID cursorId = null;
        while (true) {
            List<CodSnapshot> batch =
                    paymentReadService.listCollectedCodForBackfill(tenantId, cursorTs, cursorId, batchSize);
            if (batch.isEmpty()) {
                break;
            }
            inserted += persistInTx(tenantId, () -> {
                Map<UUID, OrderSnapshot> cache = new HashMap<>();
                int count = 0;
                for (CodSnapshot cod : batch) {
                    OrderSnapshot order = resolveOrder(tenantId, cod.orderId(), cache);
                    if (order != null) {
                        var rec = policy.normalizeCodCollection(
                                cod,
                                order,
                                null,
                                null,
                                "payments.cod.collected.v1",
                                CommerceEventNormalizationPolicy.SOURCE_BACKFILL,
                                ingestedAt);
                        if (rec.isPresent() && eventRepository.insertIdempotent(rec.get())) {
                            count++;
                        }
                    }
                }
                return count;
            });
            CodSnapshot last = batch.getLast();
            cursorTs = last.updatedAt();
            cursorId = last.id();
            if (batch.size() < batchSize) {
                break;
            }
        }
        return inserted;
    }

    private int backfillCancellations(UUID tenantId, int batchSize, Instant ingestedAt) {
        int inserted = 0;
        Instant cursorTs = null;
        UUID cursorId = null;
        while (true) {
            List<CancellationSnapshot> batch =
                    orderReadService.listAppliedCancellationsForBackfill(tenantId, cursorTs, cursorId, batchSize);
            if (batch.isEmpty()) {
                break;
            }
            inserted += persistInTx(tenantId, () -> {
                Map<UUID, OrderSnapshot> cache = new HashMap<>();
                int count = 0;
                for (CancellationSnapshot cancel : batch) {
                    OrderSnapshot order = resolveOrder(tenantId, cancel.orderId(), cache);
                    if (order != null) {
                        for (CommerceEventRecord rec : policy.normalizeCancellation(
                                cancel,
                                order,
                                null,
                                null,
                                "orders.cancellation_applied.v1",
                                CommerceEventNormalizationPolicy.SOURCE_BACKFILL,
                                ingestedAt)) {
                            if (eventRepository.insertIdempotent(rec)) {
                                count++;
                            }
                        }
                    }
                }
                return count;
            });
            CancellationSnapshot last = batch.getLast();
            cursorTs = last.updatedAt();
            cursorId = last.id();
            if (batch.size() < batchSize) {
                break;
            }
        }
        return inserted;
    }

    private int backfillRefunds(UUID tenantId, int batchSize, Instant ingestedAt) {
        int inserted = 0;
        Instant cursorTs = null;
        UUID cursorId = null;
        while (true) {
            List<RefundSnapshot> batch =
                    paymentReadService.listSucceededRefundsForBackfill(tenantId, cursorTs, cursorId, batchSize);
            if (batch.isEmpty()) {
                break;
            }
            inserted += persistInTx(tenantId, () -> {
                Map<UUID, OrderSnapshot> cache = new HashMap<>();
                int count = 0;
                for (RefundSnapshot refund : batch) {
                    OrderSnapshot order = resolveOrder(tenantId, refund.orderId(), cache);
                    if (order != null) {
                        var rec = policy.normalizeRefund(
                                refund,
                                order,
                                null,
                                null,
                                "payments.refund_succeeded.v1",
                                CommerceEventNormalizationPolicy.SOURCE_BACKFILL,
                                ingestedAt);
                        if (rec.isPresent() && eventRepository.insertIdempotent(rec.get())) {
                            count++;
                        }
                    }
                }
                return count;
            });
            RefundSnapshot last = batch.getLast();
            cursorTs = last.createdAt();
            cursorId = last.id();
            if (batch.size() < batchSize) {
                break;
            }
        }
        return inserted;
    }

    private OrderSnapshot resolveOrder(UUID tenantId, UUID orderId, Map<UUID, OrderSnapshot> cache) {
        if (orderId == null) {
            return null;
        }
        OrderSnapshot cached = cache.get(orderId);
        if (cached != null) {
            return cached;
        }
        OrderSnapshot resolved =
                orderReadService.findOrderSnapshot(tenantId, orderId).orElse(null);
        if (resolved != null) {
            cache.put(orderId, resolved);
        }
        return resolved;
    }

    private int persistInTx(UUID tenantId, java.util.function.Supplier<Integer> work) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, work);
    }
}
