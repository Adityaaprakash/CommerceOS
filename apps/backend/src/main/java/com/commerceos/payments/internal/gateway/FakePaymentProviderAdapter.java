package com.commerceos.payments.internal.gateway;

import com.commerceos.payments.application.MerchantPaymentConnectionService.PaymentConnectionHealthValidator;
import com.commerceos.payments.application.PaymentProviderPort;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Deterministic in-memory test double for {@link PaymentProviderPort}, strictly gated off unless
 * {@code commerceos.payments.fake-adapter-enabled=true} and explicitly blocked in {@code prod} by
 * {@code PaymentStartupValidator}.
 */
@Component
@Primary
@ConditionalOnProperty(name = "commerceos.payments.fake-adapter-enabled", havingValue = "true")
public class FakePaymentProviderAdapter implements PaymentProviderPort, PaymentConnectionHealthValidator {

    private final AtomicLong seq = new AtomicLong(1000L);
    private final AtomicInteger createOrderCalls = new AtomicInteger(0);
    private final AtomicInteger lookupCalls = new AtomicInteger(0);
    private final Map<String, List<ProviderOrderSummary>> ordersByReceipt = new ConcurrentHashMap<>();
    private final Map<String, ProviderPaymentSummary> paymentsById = new ConcurrentHashMap<>();

    private volatile Function<CreateProviderOrderCommand, CreateOrderOutcome> nextCreateBehavior;
    private volatile Function<String, FindOrdersOutcome> nextFindBehavior;
    private volatile Function<String, FetchPaymentOutcome> nextFetchPaymentBehavior;
    private volatile Function<String, FetchOrderPaymentsOutcome> nextFetchOrderPaymentsBehavior;
    private volatile boolean healthValid = true;
    private volatile Runnable beforeCreateReturnHook;

    public void reset() {
        createOrderCalls.set(0);
        lookupCalls.set(0);
        ordersByReceipt.clear();
        paymentsById.clear();
        nextCreateBehavior = null;
        nextFindBehavior = null;
        nextFetchPaymentBehavior = null;
        nextFetchOrderPaymentsBehavior = null;
        healthValid = true;
        beforeCreateReturnHook = null;
    }

    public int createOrderCallCount() {
        return createOrderCalls.get();
    }

    public int lookupCallCount() {
        return lookupCalls.get();
    }

    public void setHealthValid(boolean healthValid) {
        this.healthValid = healthValid;
    }

    public void scriptNextCreateOrder(Function<CreateProviderOrderCommand, CreateOrderOutcome> behavior) {
        this.nextCreateBehavior = behavior;
    }

    public void scriptNextFindOrders(Function<String, FindOrdersOutcome> behavior) {
        this.nextFindBehavior = behavior;
    }

    public void scriptNextFetchPayment(Function<String, FetchPaymentOutcome> behavior) {
        this.nextFetchPaymentBehavior = behavior;
    }

    public void scriptNextFetchOrderPayments(Function<String, FetchOrderPaymentsOutcome> behavior) {
        this.nextFetchOrderPaymentsBehavior = behavior;
    }

    public void setBeforeCreateReturnHook(Runnable hook) {
        this.beforeCreateReturnHook = hook;
    }

    public void seedProviderOrder(ProviderOrderSummary summary) {
        Objects.requireNonNull(summary, "summary must not be null");
        ordersByReceipt
                .computeIfAbsent(summary.receipt(), k -> new CopyOnWriteArrayList<>())
                .add(summary);
    }

    public void seedProviderPayment(ProviderPaymentSummary summary) {
        Objects.requireNonNull(summary, "summary must not be null");
        paymentsById.put(summary.providerPaymentId(), summary);
    }

    @Override
    public ValidationOutcome validate(
            PaymentProvider provider, PaymentMode mode, PaymentCredentialsPayload credentials) {
        if (!healthValid) {
            return new ValidationOutcome(false, "FAKE_INVALID", "Fake credential validation failed.");
        }
        return new ValidationOutcome(true, null, "Fake credentials valid.");
    }

    @Override
    public CreateOrderOutcome createOrder(CreateProviderOrderCommand command) {
        createOrderCalls.incrementAndGet();
        Function<CreateProviderOrderCommand, CreateOrderOutcome> custom = this.nextCreateBehavior;
        if (custom != null) {
            this.nextCreateBehavior = null;
            return custom.apply(command);
        }
        String providerOrderId = "order_fake_" + seq.incrementAndGet();
        ProviderOrderSummary created = new ProviderOrderSummary(
                providerOrderId, command.amountPaise(), command.currency(), command.receipt(), "created");
        seedProviderOrder(created);
        Runnable hook = this.beforeCreateReturnHook;
        if (hook != null) {
            hook.run();
        }
        return new CreateOrderOutcome.Created(
                created.providerOrderId(),
                created.amountPaise(),
                created.currency(),
                created.receipt(),
                created.status());
    }

    @Override
    public FindOrdersOutcome findOrdersByReceipt(
            PaymentMode mode, PaymentCredentialsPayload credentials, String receipt) {
        lookupCalls.incrementAndGet();
        Function<String, FindOrdersOutcome> custom = this.nextFindBehavior;
        if (custom != null) {
            this.nextFindBehavior = null;
            return custom.apply(receipt);
        }
        return new FindOrdersOutcome.Found(List.copyOf(ordersByReceipt.getOrDefault(receipt, List.of())));
    }

    @Override
    public FetchPaymentOutcome fetchPayment(
            PaymentMode mode, PaymentCredentialsPayload credentials, String providerPaymentId) {
        lookupCalls.incrementAndGet();
        Function<String, FetchPaymentOutcome> custom = this.nextFetchPaymentBehavior;
        if (custom != null) {
            this.nextFetchPaymentBehavior = null;
            return custom.apply(providerPaymentId);
        }
        ProviderPaymentSummary summary = paymentsById.get(providerPaymentId);
        return summary == null ? new FetchPaymentOutcome.NotFound() : new FetchPaymentOutcome.Found(summary);
    }

    @Override
    public FetchOrderPaymentsOutcome fetchPaymentsForOrder(
            PaymentMode mode, PaymentCredentialsPayload credentials, String providerOrderId) {
        lookupCalls.incrementAndGet();
        Function<String, FetchOrderPaymentsOutcome> custom = this.nextFetchOrderPaymentsBehavior;
        if (custom != null) {
            this.nextFetchOrderPaymentsBehavior = null;
            FetchOrderPaymentsOutcome res = custom.apply(providerOrderId);
            if (res != null) {
                return res;
            }
        }
        List<ProviderPaymentSummary> matching = paymentsById.values().stream()
                .filter(p -> providerOrderId.equals(p.providerOrderId()))
                .toList();
        return new FetchOrderPaymentsOutcome.Found(matching);
    }

    public CreateOrderOutcome timeoutAmbiguousOutcome() {
        return new CreateOrderOutcome.AmbiguousFailure(
                PaymentOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                "FAKE_TIMEOUT",
                "Simulated network timeout after dispatch.");
    }
}
