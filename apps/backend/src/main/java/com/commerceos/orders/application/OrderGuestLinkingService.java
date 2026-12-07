package com.commerceos.orders.application;

import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.GuestOrderLinkDecision;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Store-scoped verified guest-order linking coordinator ensuring historical guest orders link
 * exclusively to a verified customer account with matching normalized email within the same
 * store while refusing cross-store merging, unverified accounts, and erased historical orders.
 */
@Service
public class OrderGuestLinkingService {

    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CustomerReadFacade customerReadFacade;
    private final OrderJdbcRepository orderRepository;
    private final AuditRecorder auditRecorder;
    private final ObjectMapper objectMapper;

    public OrderGuestLinkingService(
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            CustomerReadFacade customerReadFacade,
            OrderJdbcRepository orderRepository,
            AuditRecorder auditRecorder,
            ObjectMapper objectMapper) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public record GuestOrderLinkResult(UUID orderId, UUID customerId, boolean newlyLinked) {}

    public GuestOrderLinkResult linkVerifiedGuestOrder(UUID tenantId, UUID shopperIdentityId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shopperIdentityId, "shopperIdentityId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            tenantDirectory
                    .lockTenantForAuthorization(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Storefront tenant was not found."));
            var activeCustomer = customerReadFacade
                    .findActiveCustomerLockedForShareByShopperId(tenantId, shopperIdentityId)
                    .orElseThrow(() -> CommerceOsException.notFound("Customer account was not found."));
            Order order = orderRepository
                    .lockByIdForUpdate(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));

            if (activeCustomer.customerId().equals(order.customerId()) && !order.historicalCustomerExcluded()) {
                return new GuestOrderLinkResult(order.id(), activeCustomer.customerId(), false);
            }

            String guestOrderEmail = extractContactEmail(order.contactSnapshotJson());
            GuestOrderLinkDecision decision = customerReadFacade.evaluateGuestOrderLinking(
                    tenantId,
                    shopperIdentityId,
                    guestOrderEmail,
                    order.customerId(),
                    order.historicalCustomerExcluded());

            if (!decision.eligible() || decision.customerId() == null) {
                throw CommerceOsException.conflict("Order cannot be linked to this customer account.");
            }

            Instant dbNow = orderRepository.dbClockNow(tenantId);
            int updated = orderRepository.linkVerifiedCustomer(tenantId, order.id(), decision.customerId(), dbNow);
            if (updated != 1) {
                throw CommerceOsException.conflict("Order linking state changed concurrently.");
            }

            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    shopperIdentityId.toString(),
                    ActorType.SHOPPER,
                    null,
                    "orders.guest_linked",
                    "order:" + order.id(),
                    AuditResult.SUCCESS,
                    Map.of(
                            "orderId", order.id().toString(),
                            "customerId", decision.customerId().toString()),
                    dbNow,
                    MDC.get("correlationId")));
            return new GuestOrderLinkResult(order.id(), decision.customerId(), true);
        });
    }

    private String extractContactEmail(String contactJson) {
        try {
            JsonNode emailNode = objectMapper.readTree(contactJson).get("email");
            return (emailNode == null || emailNode.isNull()) ? null : emailNode.asString();
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
